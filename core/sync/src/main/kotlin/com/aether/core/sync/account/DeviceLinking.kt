package com.aether.core.sync.account

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.common.wipe
import com.aether.core.crypto.device.DeviceLabel
import com.aether.core.crypto.device.DeviceListCertificate
import com.aether.core.crypto.device.DevicePlatformKind
import com.aether.core.crypto.device.LinkRequest
import com.aether.core.crypto.device.LinkedDevice as CertifiedDevice
import com.aether.core.crypto.device.ProvisionMessage
import com.aether.core.crypto.device.ProvisioningCrypto
import com.aether.core.crypto.device.ProvisioningSession
import com.aether.core.crypto.identity.IdentityStore
import com.aether.core.database.dao.DeviceDao
import com.aether.core.database.entity.DeviceEntity
import com.aether.core.database.model.DevicePlatform
import com.aether.core.sync.outbox.DeviceAddress
import java.io.IOException
import java.security.SecureRandom
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Gateway endpoints device linking uses (implemented by [HttpAccountApi]). */
interface LinkGateway {
    suspend fun mintLinkCode(): ByteArray

    suspend fun putProvisioning(provisioningId: ByteArray, envelope: ByteArray)

    suspend fun takeProvisioning(provisioningId: ByteArray): ByteArray?

    suspend fun listDevices(selfDeviceId: Int): List<LinkedDevice>

    suspend fun removeDevice(deviceId: Int)
}

/** Registers this device as a companion from an opened provisioning message ([AccountManager.registerCompanion]). */
fun interface CompanionRegistrar {
    suspend fun register(provision: ProvisionMessage, label: DeviceLabel): AccountState.Registered
}

/** Tells the user a device they did not link from here joined the account. */
fun interface NewDeviceAlerts {
    fun deviceLinked(deviceId: Int, label: String?)
}

/** A companion approved on the primary: [verificationCode] to show, [transferId] for the history transfer. */
class ApprovedCompanion(val verificationCode: String, private val provisioningId: ByteArray) {
    val transferId: ByteArray get() = provisioningId.copyOf()

    override fun toString() = "ApprovedCompanion(code=[REDACTED])"
}

/** A companion waiting for the primary: [qrContent] goes into the QR code it shows. */
class CompanionLink internal constructor(internal val session: ProvisioningSession) {
    val qrContent: String get() = session.qrContent
}

/** The primary's provisioning message, opened; [verificationCode] must match the code on the primary's screen. */
class PendingProvision internal constructor(
    internal val message: ProvisionMessage,
    val verificationCode: String,
    private val provisioningId: ByteArray,
) {
    /** The history transfer that follows this link (Phase 165) is addressed by the linking session's id. */
    val transferId: ByteArray get() = provisioningId.copyOf()

    override fun toString() = "PendingProvision(code=[REDACTED])"
}

/**
 * Phase 164 — QR companion linking and the Linked Devices list.
 *
 * - Primary: [approveCompanion] parses the companion's QR code, mints a single-use link code, seals a
 *   [ProvisionMessage] (account identity, link code, signed device list) to the companion's ephemeral key and parks it
 *   at the gateway; it returns the 6-digit code both screens show.
 * - Companion: [startCompanionLink] → show QR → [awaitProvision] → user compares codes → [completeCompanionLink].
 * - [refresh] mirrors the account's devices into Room (labels decrypted locally, gateway last-seen times) and raises a
 *   [NewDeviceAlerts] alert for every device that appeared without being approved on this device.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceLinkManager(
    private val accounts: AccountStore,
    private val gateway: LinkGateway,
    private val identityStore: IdentityStore,
    private val registrar: CompanionRegistrar,
    private val devices: DeviceDao,
    private val alerts: NewDeviceAlerts,
    private val selfLabel: DeviceLabel,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
    private val random: SecureRandom,
    /** Makes a session with another device of this account; false while it has not published its prekeys. */
    private val connect: suspend (DeviceAddress) -> Boolean = { true },
) {
    /** This account's devices when the last companion was approved: whichever joins next is that companion. */
    @Volatile
    private var beforeApproval: Set<Int>? = null

    /** Companions approved here whose first appearance in the list must not raise an alert. */
    private val approvedHere = AtomicInteger(0)

    /** This account's devices, current device first (Room SSOT). */
    val selfDevices: Flow<List<DeviceEntity>> = accounts.state.flatMapLatest { state ->
        if (state is AccountState.Registered) devices.observeForUser(state.userId.toString()) else flowOf(emptyList())
    }

    /** True while this device is the account's primary (only the primary links and logs out companions). */
    val isPrimary: Flow<Boolean> = accounts.state.map { (it as? AccountState.Registered)?.isPrimary == true }

    /** Primary side. @throws com.aether.core.crypto.MalformedDataException when [qr] is not a companion link code. */
    suspend fun approveCompanion(qr: String): ApprovedCompanion = withContext(dispatchers.default) {
        val record = accounts.current() ?: throw NotRegisteredException()
        check(record.isPrimary) { "only the primary device links companions" }
        val request = LinkRequest.parse(qr)
        val identity = identityStore.getIdentityKeyPair()
        val now = clock.nowMillis()
        val known = withContext(dispatchers.io) { gateway.listDevices(record.deviceId) }
        val certificate = DeviceListCertificate.issue(
            identity,
            record.userId.toString(),
            version = now,
            nowMillis = now,
            devices = known.map { CertifiedDevice(it.deviceId, it.registrationId, millisOf(it.createdAtIso) ?: now) },
        )
        val code = withContext(dispatchers.io) { gateway.mintLinkCode() }
        // The device id is assigned by the gateway when the companion redeems the code; profile data follows with the
        // history transfer, so the message carries no profile key.
        val message = ProvisionMessage(identity, record.userId.toString(), 0, ByteArray(0), code, certificate)
        val (envelope, verification) = try {
            ProvisioningCrypto.seal(request, message, random)
        } finally {
            code.wipe()
        }
        withContext(dispatchers.io) { gateway.putProvisioning(request.provisioningId, envelope) }
        beforeApproval = known.map { it.deviceId }.toSet()
        approvedHere.incrementAndGet()
        SafeLogger.i(TAG) { "companion approved; waiting for it to redeem the link code" }
        ApprovedCompanion(verification, request.provisioningId)
    }

    /**
     * Primary side, after [approveCompanion]: waits until the companion joined and can be written to. From then on it
     * gets a copy of everything sent here; what came before is for the history transfer. False after [timeoutMillis].
     */
    suspend fun awaitCompanion(pollMillis: Long = POLL_MILLIS, timeoutMillis: Long = LINK_TIMEOUT_MILLIS): Boolean =
        withTimeoutOrNull(timeoutMillis) {
            while (!companionJoined()) delay(pollMillis)
            true
        } ?: false

    private suspend fun companionJoined(): Boolean = withContext(dispatchers.io) {
        val record = accounts.current() ?: throw NotRegisteredException()
        val before = beforeApproval ?: return@withContext false
        try {
            val joined = gateway.listDevices(record.deviceId).map { it.deviceId }.filter { it !in before }
            val ready = joined.isNotEmpty() && joined.all { connect(DeviceAddress(record.userId.toString(), it)) }
            if (ready) refresh()
            ready
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "could not look for the companion; trying again" }
            false
        }
    }

    fun startCompanionLink(): CompanionLink = CompanionLink(ProvisioningSession.create(random))

    /** Companion side: polls until the primary parks the envelope; null after [timeoutMillis]. */
    suspend fun awaitProvision(
        link: CompanionLink,
        pollMillis: Long = POLL_MILLIS,
        timeoutMillis: Long = LINK_TIMEOUT_MILLIS,
    ): PendingProvision? = withTimeoutOrNull(timeoutMillis) {
        var envelope = take(link)
        while (envelope == null) {
            delay(pollMillis)
            envelope = take(link)
        }
        val (message, code) = withContext(dispatchers.default) { link.session.open(envelope) }
        link.session.destroy()
        PendingProvision(message, code, link.session.provisioningId)
    }

    private suspend fun take(link: CompanionLink) = withContext(dispatchers.io) { gateway.takeProvisioning(link.session.provisioningId) }

    /** Companion side, after the user confirmed the codes match. */
    suspend fun completeCompanionLink(pending: PendingProvision): AccountState.Registered {
        val state = registrar.register(pending.message, selfLabel)
        refresh(alert = false)
        return state
    }

    /**
     * Mirrors the gateway's device list into Room. Returns the ids of devices that appeared since the last refresh;
     * those not approved here raise an alert (unless this is the first refresh, or [alert] is false).
     */
    suspend fun refresh(alert: Boolean = true): List<Int> = withContext(dispatchers.io) {
        val record = accounts.current() ?: return@withContext emptyList()
        val self = record.userId.toString()
        val identity = identityStore.getIdentityKeyPair()
        val server = gateway.listDevices(record.deviceId)
        val known = devices.observeForUser(self).first().associateBy { it.deviceId }
        val now = Instant.ofEpochMilli(clock.nowMillis())
        val appeared = mutableListOf<Pair<Int, String?>>()
        server.forEach { device ->
            val label = if (device.isThisDevice) selfLabel else DeviceLabel.open(identity, device.encryptedName)
            val linkedAt = instantOf(device.createdAtIso) ?: known[device.deviceId]?.linkedAt ?: now
            val existing = known[device.deviceId]?.takeIf { it.revokedAt == null && it.linkedAt == linkedAt }
            if (existing == null && !device.isThisDevice) appeared += device.deviceId to label?.name
            devices.upsert(
                DeviceEntity(
                    userId = self,
                    deviceId = device.deviceId,
                    name = label?.name ?: existing?.name,
                    platform = label?.platform?.let(::platformOf) ?: existing?.platform ?: DevicePlatform.UNKNOWN,
                    registrationId = device.registrationId,
                    identityKey = existing?.identityKey,
                    isCurrentDevice = device.isThisDevice,
                    linkedAt = linkedAt,
                    lastActiveAt = if (device.isThisDevice) now else instantOf(device.lastSeenAtIso),
                    lastLocationHint = existing?.lastLocationHint,
                ),
            )
        }
        val listed = server.map { it.deviceId }.toSet()
        known.values.filter { it.revokedAt == null && it.deviceId !in listed }.forEach { devices.revoke(self, it.deviceId, now) }
        val firstSync = known.isEmpty()
        if (alert && !firstSync) {
            appeared.forEach { (id, name) ->
                if (approvedHere.getAndUpdate { (it - 1).coerceAtLeast(0) } == 0) alerts.deviceLinked(id, name)
            }
        }
        appeared.map { it.first }
    }

    /** Remote logout: the gateway revokes the companion's credentials and the row is marked revoked. */
    suspend fun revoke(deviceId: Int): Unit = withContext(dispatchers.io) {
        val record = accounts.current() ?: throw NotRegisteredException()
        require(deviceId != record.deviceId) { "sign out to unlink this device" }
        gateway.removeDevice(deviceId)
        devices.revoke(record.userId.toString(), deviceId, Instant.ofEpochMilli(clock.nowMillis()))
    }

    private fun platformOf(kind: DevicePlatformKind) = when (kind) {
        DevicePlatformKind.Android -> DevicePlatform.ANDROID
        DevicePlatformKind.Ios -> DevicePlatform.IOS
        DevicePlatformKind.Desktop -> DevicePlatform.DESKTOP
        DevicePlatformKind.Web -> DevicePlatform.WEB
        DevicePlatformKind.Unknown -> DevicePlatform.UNKNOWN
    }

    private fun instantOf(iso: String): Instant? = try {
        if (iso.isBlank()) null else Instant.parse(iso)
    } catch (e: DateTimeParseException) {
        SafeLogger.w(TAG, e) { "unparseable device time" }
        null
    }

    private fun millisOf(iso: String) = instantOf(iso)?.toEpochMilli()

    companion object {
        private const val TAG = "DeviceLink"
        const val POLL_MILLIS = 1_500L
        const val LINK_TIMEOUT_MILLIS = 10 * 60_000L
    }
}
