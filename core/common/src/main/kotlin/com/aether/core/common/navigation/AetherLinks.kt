package com.aether.core.common.navigation

import com.aether.core.common.id.Ulid
import java.net.URI
import java.net.URLDecoder

/**
 * Phase 179 — the public link grammar of Aether, mapped onto [AetherDestination]s. Two forms are accepted:
 *
 * - the custom scheme `aether://` (notifications, reminders, QR codes, launcher shortcuts):
 *   `aether://chat/{chatId}[?focusMessageId={id}]`, `aether://contact?u={userId}[&n=…]`, `aether://user/{userId}`,
 *   `aether://join/{inviteCode}`, `aether://channel/{channelId}.{ownerId}`, `aether://new-chat`, `aether://camera`, `aether://saved`;
 * - verified HTTPS App Links on the deployment's own host (invites, profiles and calls only, because chat ids are
 *   minted per device): `https://{host}/u/{userId}`, `https://{host}/join/{inviteCode}` and
 *   `https://{host}/call/{token}#{key}` ([CallLink]).
 *
 * Everything is validated (ULIDs, invite-code grammar, length caps, exact host match); anything else is rejected
 * rather than guessed, so a crafted link can never reach a destination with attacker-chosen free text.
 */
object AetherLinks {
    const val SCHEME = "aether"
    const val HOST_CHAT = "chat"
    const val HOST_CONTACT = "contact"
    const val HOST_USER = "user"
    const val HOST_JOIN = "join"
    const val HOST_CHANNEL = "channel"
    const val HOST_NEW_CHAT = "new-chat"
    const val HOST_CAMERA = "camera"
    const val HOST_SAVED = "saved"
    const val PATH_PROFILE = "u"
    const val PATH_JOIN = "join"
    const val PATH_CALL = "call"
    private const val MAX_LENGTH = 512
    private val INVITE_TOKEN = Regex("[A-Za-z0-9_-]{16,64}")

    /** What a link resolves to: a typed destination, or Saved Messages (resolved against the database by `:app`). */
    sealed interface Target {
        data class Destination(val destination: AetherDestination) : Target

        data object SavedMessages : Target
    }

    /** Parses [link]; [appLinkHost] is the verified App Links host (null disables HTTPS links). */
    fun parse(link: String, appLinkHost: String?): Target? {
        if (link.length > MAX_LENGTH) return null
        val uri = runCatching { URI(link.trim()) }.getOrNull() ?: return null
        return when (uri.scheme?.lowercase()) {
            SCHEME -> custom(uri)
            "https" -> appLink(uri, appLinkHost)
            else -> null
        }
    }

    fun chat(chatId: String, focusMessageId: String? = null): String =
        "$SCHEME://$HOST_CHAT/$chatId" + (focusMessageId?.let { "?focusMessageId=$it" } ?: "")

    fun profile(appLinkHost: String, userId: String): String = "https://$appLinkHost/$PATH_PROFILE/$userId"

    fun invite(appLinkHost: String, inviteCode: String): String = "https://$appLinkHost/$PATH_JOIN/$inviteCode"

    fun call(appLinkHost: String, link: CallLink): String = "https://$appLinkHost/$PATH_CALL/${link.encoded()}"

    private fun custom(uri: URI): Target? {
        val segments = segments(uri)
        val query = query(uri)
        return when (uri.host?.lowercase()) {
            HOST_CHAT -> {
                val chat = segments.singleOrNull()?.let(::ulid) ?: return null
                val focus = query["focusMessageId"]?.let { ulid(it) ?: return null }
                AetherDestination.Chat(chat, focusMessageId = focus).asTarget()
            }
            HOST_CONTACT -> query["u"]?.let(::ulid)?.takeIf { segments.isEmpty() }?.let { AetherDestination.ContactInfo(it).asTarget() }
            HOST_USER -> segments.singleOrNull()?.let(::ulid)?.let { AetherDestination.ContactInfo(it).asTarget() }
            HOST_JOIN -> segments.singleOrNull()?.takeIf(::isInviteCode)?.let { AetherDestination.JoinGroup(it).asTarget() }
            HOST_CHANNEL -> segments.singleOrNull()?.takeIf(::isChannelCode)?.let { AetherDestination.Channel(it).asTarget() }
            HOST_NEW_CHAT -> AetherDestination.NewChat.takeIf { segments.isEmpty() }?.asTarget()
            HOST_CAMERA -> AetherDestination.Camera().takeIf { segments.isEmpty() }?.asTarget()
            HOST_SAVED -> Target.SavedMessages.takeIf { segments.isEmpty() }
            else -> null
        }
    }

    private fun appLink(uri: URI, appLinkHost: String?): Target? {
        if (appLinkHost.isNullOrBlank() || !uri.host.equals(appLinkHost, ignoreCase = true)) return null
        if (uri.port != -1 && uri.port != HTTPS_PORT) return null
        val segments = segments(uri)
        if (segments.size != 2) return null
        val (kind, value) = segments
        return when (kind) {
            PATH_PROFILE -> ulid(value)?.let { AetherDestination.ContactInfo(it).asTarget() }
            PATH_CALL -> CallLink.of(value, uri.rawFragment.orEmpty())?.let { AetherDestination.JoinCallLink(it.token, it.key).asTarget() }
            PATH_JOIN -> value.takeIf(::isInviteCode)?.let { AetherDestination.JoinGroup(it).asTarget() }
            else -> null
        }
    }

    /** `<group ULID>.<admin ULID>.<secret>`, the code of a group invite (phase 112 `GroupInvite`). */
    private fun isInviteCode(code: String): Boolean {
        val parts = code.split('.')
        return parts.size == 3 && ulid(parts[0]) != null && ulid(parts[1]) != null && INVITE_TOKEN.matches(parts[2])
    }

    /** `<channel ULID>.<owner ULID>`, the code of a public channel subscribe link. */
    private fun isChannelCode(code: String): Boolean {
        val parts = code.split('.')
        return parts.size == 2 && parts.all { ulid(it) != null }
    }

    private fun AetherDestination.asTarget(): Target = Target.Destination(this)

    private fun ulid(text: String): String? = Ulid.parseOrNull(text)?.toString()

    private fun segments(uri: URI): List<String> = uri.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }
        .map { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault("") }

    private fun query(uri: URI): Map<String, String> = uri.rawQuery.orEmpty().split('&').mapNotNull { part ->
        val key = part.substringBefore('=', "")
        val value = runCatching { URLDecoder.decode(part.substringAfter('=', ""), "UTF-8") }.getOrNull()
        if (key.isEmpty() || value == null) null else key to value
    }.toMap()

    private const val HTTPS_PORT = 443
}
