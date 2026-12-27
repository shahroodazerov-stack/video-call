package com.aether.core.sync.backup

import android.database.Cursor
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.crypto.backup.BackupSnapshotSource
import com.aether.core.crypto.backup.MediaManifestEntry
import com.aether.core.crypto.backup.SnapshotStream
import com.aether.core.database.AetherDatabase
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import kotlinx.coroutines.withContext

/**
 * [BackupSnapshotSource] over the SQLCipher database: one stream per table (`table/<name>`), each a self-describing
 * row dump — `"AETHER-ROWS-1"`, table name, column names, then per row a tag + value per column (null, integer,
 * real, text, blob) and a 0 terminator. Rows are spooled through a temp file in [spoolDir] (app-private cache), so
 * memory stays flat for large histories; the BackupEngine chunks, compresses and encrypts the stream, and the file
 * is deleted when the stream closes. Transient tables (outbox, FTS shadow tables, Room metadata) are skipped:
 * a restore rebuilds them.
 *
 * Media is not part of the backup: the attachment rows keep each upload's key and digest, so restored chats can
 * re-download it while the server still has it.
 */
class DatabaseSnapshotSource(
    private val database: AetherDatabase,
    private val spoolDir: File,
    private val dispatchers: AetherDispatchers,
) : BackupSnapshotSource {
    override suspend fun streams(): List<SnapshotStream> = withContext(dispatchers.io) {
        tables().map { table -> SnapshotStream("table/$table") { withContext(dispatchers.io) { dump(table) } } }
    }

    /**
     * Empty: the `attachments` rows already carry every media id, key and digest, and restore reads them from there.
     * Listing them again grew the manifest past the server's 5 MiB object limit for large histories, after which no
     * backup could be written.
     */
    override suspend fun mediaManifest(): List<MediaManifestEntry> = emptyList()

    internal fun tables(): List<String> = database.openHelper.readableDatabase
        .query("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name")
        .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        .filterNot { name -> SKIPPED.any { name == it || name.startsWith("${it}_") } || name.startsWith("sqlite_") }

    private fun dump(table: String): InputStream {
        spoolDir.mkdirs()
        val spool = File.createTempFile("snapshot-", ".rows", spoolDir)
        try {
            DataOutputStream(BufferedOutputStream(spool.outputStream())).use { out ->
                database.openHelper.readableDatabase.query("SELECT * FROM \"$table\"").use { c -> writeRows(table, c, out) }
            }
        } catch (e: java.io.IOException) {
            spool.delete()
            throw e
        }
        return object : FileInputStream(spool) {
            override fun close() {
                super.close()
                spool.delete()
            }
        }
    }

    private fun writeRows(table: String, c: Cursor, out: DataOutputStream) {
        out.writeUTF(MAGIC)
        out.writeUTF(table)
        out.writeInt(c.columnCount)
        c.columnNames.forEach(out::writeUTF)
        while (c.moveToNext()) {
            out.writeByte(ROW)
            for (i in 0 until c.columnCount) {
                when (c.getType(i)) {
                    Cursor.FIELD_TYPE_NULL -> out.writeByte(T_NULL)
                    Cursor.FIELD_TYPE_INTEGER -> {
                        out.writeByte(T_INT)
                        out.writeLong(c.getLong(i))
                    }
                    Cursor.FIELD_TYPE_FLOAT -> {
                        out.writeByte(T_REAL)
                        out.writeDouble(c.getDouble(i))
                    }
                    Cursor.FIELD_TYPE_BLOB -> {
                        val blob = c.getBlob(i)
                        out.writeByte(T_BLOB)
                        out.writeInt(blob.size)
                        out.write(blob)
                    }
                    else -> {
                        val text = c.getString(i).toByteArray(Charsets.UTF_8)
                        out.writeByte(T_TEXT)
                        out.writeInt(text.size)
                        out.write(text)
                    }
                }
            }
        }
        out.writeByte(END)
    }

    companion object {
        const val MAGIC = "AETHER-ROWS-1"
        const val END = 0
        const val ROW = 1
        const val T_NULL = 0
        const val T_INT = 1
        const val T_REAL = 2
        const val T_TEXT = 3
        const val T_BLOB = 4

        /** Derived or transient tables (and their FTS shadow tables). */
        private val SKIPPED = listOf(
            "outbox",
            "room_master_table",
            "android_metadata",
            "messages_fts",
            "messages_fts5",
            "handled_envelopes",
        )
    }
}
