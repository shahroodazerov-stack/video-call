package com.aether.core.sync.backup

import com.aether.core.crypto.backup.BackupBlobStore
import com.aether.core.crypto.backup.BackupQuotaExceededException
import com.aether.core.network.http.ApiException
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.http.TrafficCategory
import java.io.FileNotFoundException
import java.io.IOException
import java.net.URLEncoder
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * [BackupBlobStore] over the gateway's `/v1/backup/objects` and `/v1/backup/list` endpoints: an opaque
 * per-account object namespace holding the BackupEngine's encrypted chunks, sealed manifests and `latest` pointer
 * (the server only ever sees ciphertext). Retired generations are deleted object by object.
 */
class HttpBackupBlobStore(private val http: AuthenticatedHttp) : BackupBlobStore {
    @Serializable
    private data class Listing(val names: List<String> = emptyList())

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun exists(name: String): Boolean =
        http.executeOrNull(HttpRequest("HEAD", objectUrl(name), category = TrafficCategory.BACKUP)) != null

    override suspend fun put(name: String, data: ByteArray) {
        try {
            http.execute(
                HttpRequest(
                    method = "PUT",
                    url = objectUrl(name),
                    body = data,
                    contentType = OCTET_STREAM,
                    category = TrafficCategory.BACKUP,
                ),
            )
        } catch (e: ApiException) {
            val quotaFull = e.status == PAYLOAD_TOO_LARGE && e.errorCode == QUOTA_EXCEEDED
            throw if (quotaFull) BackupQuotaExceededException("backup quota is full", e) else e
        }
    }

    override suspend fun get(name: String): ByteArray {
        val request = HttpRequest("GET", objectUrl(name), category = TrafficCategory.BACKUP, maxResponseBytes = MAX_OBJECT)
        return http.executeOrNull(request)?.body ?: throw FileNotFoundException("backup object not found")
    }

    override suspend fun list(prefix: String): List<String> {
        val url = http.url("$LIST_PATH?prefix=${URLEncoder.encode(prefix, Charsets.UTF_8.name())}")
        val body = http.execute(HttpRequest.get(url, category = TrafficCategory.BACKUP)).body
        return try {
            json.decodeFromString(Listing.serializer(), body.decodeToString()).names
        } catch (e: SerializationException) {
            throw IOException("malformed backup listing", e)
        }
    }

    override suspend fun delete(name: String) {
        http.execute(HttpRequest("DELETE", objectUrl(name), category = TrafficCategory.BACKUP))
    }

    private fun objectUrl(name: String): String {
        require(NAME.matches(name)) { "invalid backup object name" }
        return http.url("$OBJECTS_PATH/$name")
    }

    companion object {
        const val OBJECTS_PATH = "/v1/backup/objects"
        const val LIST_PATH = "/v1/backup/list"
        private const val OCTET_STREAM = "application/octet-stream"
        private const val PAYLOAD_TOO_LARGE = 413
        private const val QUOTA_EXCEEDED = "quota_exceeded"
        private const val MAX_OBJECT = 5 shl 20
        private val NAME = Regex("^[a-z0-9]+(/[A-Za-z0-9._-]+)*$")
    }
}
