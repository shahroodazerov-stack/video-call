package com.aether.core.sync.fanout

import com.aether.core.common.id.Ulid
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.wipe
import com.aether.core.crypto.CryptoException
import com.aether.core.crypto.UntrustedIdentityException
import com.aether.core.crypto.group.GroupCipher
import com.aether.core.crypto.group.GroupSessionCoordinator
import com.aether.core.crypto.group.MembershipChange
import com.aether.core.crypto.group.SenderKeyDistributionMessage
import com.aether.core.crypto.group.SenderKeyMessage
import com.aether.core.crypto.group.SenderKeyStore
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.crypto.session.SessionManager
import com.aether.core.database.dao.DeviceDao
import com.aether.core.database.model.OutboxPriority
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.proto.wire.ServerError
import com.aether.core.proto.wire.clientFrame
import com.aether.core.proto.wire.encryptedMessage
import com.aether.core.sync.inbound.isBrokenSession
import com.aether.core.sync.inbound.isTemporary
import com.aether.core.sync.outbox.DeviceAddress
import com.aether.core.sync.outbox.OutboxTransport
import com.google.protobuf.ByteString
import java.io.IOException
import java.nio.ByteBuffer
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Binds [GroupCipher] and [GroupSessionCoordinator] to the local device once its address is known. */
class GroupCryptoSession(
    private val store: SenderKeyStore,
    private val sessions: SessionManager,
    private val localAddress: LocalDeviceAddress,
) {
    private val mutex = Mutex()
    private var bound: Pair<GroupCipher, GroupSessionCoordinator>? = null

    private suspend fun bind(): Pair<GroupCipher, GroupSessionCoordinator> = mutex.withLock {
        bound ?: GroupCipher(store, localAddress()).let { it to GroupSessionCoordinator(it, sessions) }.also { bound = it }
    }

    suspend fun cipher(): GroupCipher = bind().first

    suspend fun coordinator(): GroupSessionCoordinator = bind().second

    suspend fun address(): ProtocolAddress = localAddress()
}

/** Recipient devices of one fan-out, split by whether a pairwise session (needed to carry the SKDM) exists. */
class FanOutTargets(
    /** Devices with a pairwise session, our own other devices included. */
    val ready: List<ProtocolAddress>,
    /** Devices without a session (or users whose devices are unknown, as [DeviceAddress.ALL_DEVICES]). */
    val missing: List<DeviceAddress>,
) {
    /** Accounts that receive the relay's copy (at least one ready device). */
    val users: List<String> get() = ready.map { it.name }.distinct()
}

/**
 * Phase 110 — "encrypt once for a recipient set" (gap G4).
 *
 * * [sealOnce] makes sure every target device holds our **current** chain of the distribution, then encrypts the
 *   plaintext a single time with [GroupCipher]. The relay copies that one ciphertext to every member device
 *   (`EncryptedMessage.fanout_recipients`), so a send to 1,024 members costs one encryption and one upload.
 * * SKDMs travel only inside pairwise Double Ratchet sessions (`SENDER_KEY_DISTRIBUTION` envelopes) and only to
 *   devices that do not have the current chain yet ([SenderKeyShareLedger]). They are acknowledged by the relay
 *   **before** the group message is sealed, so every recipient mailbox holds the key ahead of the message.
 * * Rotation: when the policy's epoch grows (member removed or left) or a device that held the chain is no longer a
 *   target (unlinked device, departed member), the chain is rotated via [GroupSessionCoordinator.onMembershipChanged]
 *   and redistributed to the remaining devices only. Departed senders' chains are dropped by [forgetSenders].
 *
 * Nothing here is group-specific: stories (Phases 161–163) reuse it with an audience id as the distribution.
 */
class SenderKeyDistributor(
    private val crypto: GroupCryptoSession,
    private val sessions: SessionManager,
    private val devices: DeviceDao,
    private val ledger: SenderKeyShareLedger,
    private val policy: SenderKeyPolicy,
    private val transport: OutboxTransport,
    private val ulids: UlidGenerator,
) {
    private val locks = ConcurrentHashMap<Ulid, Mutex>()

    private suspend fun <T> locked(distribution: Ulid, block: suspend () -> T): T =
        locks.computeIfAbsent(distribution) { Mutex() }.withLock { block() }

    /** The policy's current re-key epoch of [distribution] (stamped on envelopes as `group_epoch`). */
    suspend fun epoch(distribution: Ulid): Long = policy.epoch(distribution)

    /** Every active device of [users] (our own other devices included, never this device). */
    suspend fun targets(users: Collection<String>): FanOutTargets {
        val self = crypto.address()
        val ready = mutableListOf<ProtocolAddress>()
        val missing = mutableListOf<DeviceAddress>()
        (users.toSet() + self.name).forEach { user ->
            val active = devices.activeDevices(user)
            if (active.isEmpty() && user != self.name) missing += DeviceAddress(user, DeviceAddress.ALL_DEVICES)
            active.map { ProtocolAddress(user, it.deviceId) }.filter { it != self }.forEach { address ->
                if (sessions.hasSession(address)) ready += address else missing += DeviceAddress(address.name, address.deviceId)
            }
        }
        return FanOutTargets(ready, missing)
    }

    /**
     * Encrypts [plaintext] once under [distribution] for [targets]; returns the serialized `SenderKeyMessage`, or `null`
     * when some SKDM was not acknowledged (the caller retries; delivered SKDMs are remembered). A device that cannot take
     * one now ([Shared.SKIPPED]) holds nobody up: it asks for the key when it finds a message it cannot read.
     */
    suspend fun sealOnce(distribution: Ulid, targets: List<ProtocolAddress>, plaintext: ByteArray): ByteArray? = locked(distribution) {
        if (!shareLocked(distribution, targets, keep = emptySet())) return@locked null
        crypto.cipher().encrypt(SenderKeyDistributions.uuidOf(distribution), plaintext)
    }

    /**
     * Eagerly brings [users]' devices up to our current chain (after creating a group, adding members, or a kick, so the
     * rotation does not wait for the next send). Returns `true` when every ready device holds it.
     */
    suspend fun refresh(distribution: Ulid, users: Collection<String>): Boolean {
        val targets = targets(users)
        // Devices still waiting for a session are members too: they must not count as departed (no spurious rotation).
        val waiting = targets.missing
            .filter { it.deviceId != DeviceAddress.ALL_DEVICES }
            .map { ProtocolAddress(it.userId, it.deviceId) }
            .toSet()
        return locked(distribution) { shareLocked(distribution, targets.ready, waiting) } && targets.missing.isEmpty()
    }

    /** [device] lost our chain of [distribution]: the next send hands it out again. */
    suspend fun shareAgain(distribution: Ulid, device: ProtocolAddress) = locked(distribution) {
        val share = ledger.load(distribution) ?: return@locked
        if (device in share.devices) ledger.store(distribution, share.copy(devices = share.devices - device))
    }

    /** Drops every chain we hold from [departed] users' devices (member removed or left). */
    suspend fun forgetSenders(distribution: Ulid, departed: Collection<String>) {
        val cipher = crypto.cipher()
        val id = SenderKeyDistributions.uuidOf(distribution)
        departed.distinct().forEach { user ->
            devices.activeDevices(user).forEach { cipher.forgetSender(ProtocolAddress(user, it.deviceId), id) }
        }
    }

    /** What became of a received SKDM: installed, not allowed (or malformed), or not decryptable here. */
    enum class Installed { APPLIED, REFUSED, UNREADABLE }

    /** Installs a received SKDM (pairwise-decrypted); returns false when it was rejected. */
    suspend fun receive(envelope: EncryptedMessage): Boolean = install(envelope) == Installed.APPLIED

    suspend fun install(envelope: EncryptedMessage): Installed {
        val sender = senderOf(envelope) ?: return Installed.REFUSED
        return try {
            val skdm = SenderKeyDistributionMessage.deserialize(sessions.decrypt(sender, envelope.ciphertext.toByteArray()))
            val distribution = ulidOf(skdm.distributionId)
            if (!policy.mayDistribute(sender.name, distribution)) return Installed.REFUSED
            crypto.cipher().processDistributionMessage(sender, skdm)
            Installed.APPLIED
        } catch (e: CryptoException) {
            if (e.isTemporary()) throw e
            SafeLogger.w(TAG, e) { "rejected sender key distribution" }
            if (e.isBrokenSession()) Installed.UNREADABLE else Installed.REFUSED
        }
    }

    /**
     * Decrypts a `SENDER_KEY` envelope. The distribution inside the signed message must match the envelope's group, and
     * the sender must be allowed by the policy (a removed member's messages are refused even with a valid chain).
     * An envelope without a sender (`SENDER_HIDDEN` fan-out) is attributed by [GroupCipher.decryptUnidentified].
     */
    suspend fun open(envelope: EncryptedMessage): OpenResult {
        val stamped = senderOf(envelope)
        if (stamped == null && !envelope.senderUser.isEmpty) return OpenResult.Rejected("BAD_SENDER")
        val bytes = envelope.ciphertext.toByteArray()
        val message = try {
            SenderKeyMessage.deserialize(bytes)
        } catch (_: CryptoException) {
            return OpenResult.Rejected("SKEY_MALFORMED")
        }
        val distribution = ulidOf(message.distributionId)
        val claimed = runCatching { envelope.groupId.toUlidOrNull() ?: envelope.recipient.toUlidOrNull() }.getOrNull()
        if (claimed != distribution) return OpenResult.Rejected("SKEY_WRONG_DISTRIBUTION")
        if (stamped != null && !policy.mayReceive(stamped.name, distribution)) return OpenResult.Rejected("SKEY_NOT_MEMBER")
        val opened = decrypt(stamped, bytes, distribution)
        // A sender-hidden envelope names its author only once its chain verified; the membership check follows.
        if (stamped == null && opened is OpenResult.Opened && !policy.mayReceive(opened.sender.name, distribution)) {
            opened.plaintext.wipe()
            return OpenResult.Rejected("SKEY_NOT_MEMBER")
        }
        return opened
    }

    private suspend fun decrypt(stamped: ProtocolAddress?, bytes: ByteArray, distribution: Ulid): OpenResult = try {
        val cipher = crypto.cipher()
        val (sender, plaintext) = if (stamped != null) {
            stamped to cipher.decrypt(stamped, bytes)
        } else {
            cipher.decryptUnidentified(bytes) { writerDevices(distribution) }
        }
        OpenResult.Opened(sender, plaintext)
    } catch (e: CryptoException) {
        if (e.isTemporary()) throw e
        OpenResult.Rejected("DECRYPT_${e.javaClass.simpleName}", resend = e.isBrokenSession())
    }

    private suspend fun writerDevices(distribution: Ulid): List<ProtocolAddress> {
        val self = crypto.address()
        return policy.writers(distribution)
            .flatMap { user -> devices.activeDevices(user).map { ProtocolAddress(user, it.deviceId) } }
            .filter { it != self }
    }

    sealed interface OpenResult {
        class Opened(val sender: ProtocolAddress, val plaintext: ByteArray) : OpenResult

        class Rejected(val reason: String, val resend: Boolean = false) : OpenResult
    }

    private suspend fun shareLocked(distribution: Ulid, targets: List<ProtocolAddress>, keep: Set<ProtocolAddress>): Boolean {
        val id = SenderKeyDistributions.uuidOf(distribution)
        val coordinator = crypto.coordinator()
        val epoch = policy.epoch(distribution)
        val current = crypto.cipher().createDistributionMessage(id)
        var share = ledger.load(distribution)?.takeIf { it.keyId == current.keyId }
        val targetSet = targets.toSet() + keep
        val stale = share == null || share.epoch < epoch || (share.devices - targetSet).isNotEmpty()
        val skdm = if (stale) {
            // New epoch: fresh chain + signing key; the departed devices never see it.
            val departed = share?.devices.orEmpty() - targetSet
            current.chainKey.wipe()
            coordinator.onMembershipChanged(id, MembershipChange.MEMBER_REMOVED, departed, emptyList())
            val rotated = crypto.cipher().createDistributionMessage(id)
            share = SenderKeyShareLedger.Share(rotated.keyId, epoch, emptySet())
            ledger.store(distribution, share)
            rotated
        } else {
            current
        }
        val pending = targets.filter { it !in checkNotNull(share).devices }
        val serialized = skdm.serialize()
        skdm.chainKey.wipe()
        if (pending.isEmpty()) return true.also { serialized.wipe() }
        val delivered = coroutineScope {
            pending.map { device ->
                async(start = CoroutineStart.UNDISPATCHED) { device to sendSkdm(distribution, device, serialized) }
            }.awaitAll()
        }
        serialized.wipe()
        val holders = delivered.filter { it.second == Shared.DELIVERED }.map { it.first }
        ledger.store(distribution, checkNotNull(share).copy(devices = share!!.devices + holders))
        return delivered.none { it.second == Shared.RETRY }
    }

    private enum class Shared { DELIVERED, RETRY, SKIPPED }

    private suspend fun sendSkdm(distribution: Ulid, device: ProtocolAddress, skdm: ByteArray): Shared {
        val recipientId = Ulid.parseOrNull(device.name) ?: return Shared.SKIPPED
        return try {
            val ciphertext = sessions.encrypt(device, skdm)
            val frame = clientFrame {
                send = encryptedMessage {
                    id = ulids.next().toByteString()
                    recipient = recipientId.toByteString()
                    recipientDevice = device.deviceId
                    type = EncryptedMessage.Type.SENDER_KEY_DISTRIBUTION
                    this.ciphertext = ByteString.copyFrom(ciphertext.serialize())
                    groupId = distribution.toByteString()
                }
            }
            val reply = transport.send(OutboxPriority.P1_TEXT_MESSAGES, frame)
            when {
                !reply.hasError() -> Shared.DELIVERED
                reply.error.code == ServerError.Code.UNKNOWN_RECIPIENT -> {
                    devices.revoke(device.name, device.deviceId, Instant.now())
                    Shared.SKIPPED
                }
                reply.error.code == ServerError.Code.MAILBOX_FULL -> Shared.SKIPPED
                else -> Shared.RETRY
            }
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "sender key distribution send failed" }
            Shared.RETRY
        } catch (e: UntrustedIdentityException) {
            SafeLogger.w(TAG, e) { "sender key held back: a new identity key awaits approval" }
            Shared.SKIPPED
        } catch (e: CryptoException) {
            SafeLogger.w(TAG, e) { "sender key distribution could not be sealed" }
            Shared.RETRY
        }
    }

    /** The device the envelope names as its sender; null for sender-hidden group copies. */
    fun senderOf(envelope: EncryptedMessage): ProtocolAddress? {
        val user = runCatching { envelope.senderUser.toUlidOrNull() }.getOrNull() ?: return null
        if (envelope.senderDevice !in 1..ProtocolAddress.MAX_DEVICE_ID) return null
        return ProtocolAddress(user.toString(), envelope.senderDevice)
    }

    private fun ulidOf(id: UUID): Ulid {
        val bytes = ByteBuffer.allocate(Ulid.BYTES).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).array()
        return Ulid.fromBytes(bytes)
    }

    private companion object {
        const val TAG = "SenderKeyFanOut"
    }
}
