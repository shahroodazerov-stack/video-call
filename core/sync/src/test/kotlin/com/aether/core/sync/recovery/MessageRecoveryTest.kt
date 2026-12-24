package com.aether.core.sync.recovery

import com.aether.core.common.id.Ulid
import com.aether.core.crypto.pqxdh.PreKeyBundleFactory
import com.aether.core.crypto.prekey.PreKeyUpload
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.GroupEntity
import com.aether.core.database.entity.GroupMemberEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MemberStatus
import com.aether.core.database.model.SystemEvent
import com.aether.core.proto.WireIds
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.AckBatch
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.proto.wire.OneTimePreKey
import com.aether.core.proto.wire.PqPreKey
import com.aether.core.proto.wire.PreKeyBundle
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.SignedPreKey
import com.aether.core.proto.wire.ackBatch
import com.aether.core.proto.wire.serverFrame
import com.aether.core.sync.chat.OutgoingContent
import com.aether.core.sync.engine.InboundSource
import com.aether.core.sync.engine.SyncEngine
import com.aether.core.sync.groups.Device
import com.aether.core.sync.groups.GroupNetwork
import com.aether.core.sync.groups.NewGroup
import com.aether.core.sync.prekey.PreKeyBundleSource
import com.aether.core.sync.prekey.SessionBootstrapper
import com.aether.core.sync.receipts.DeliveryReceipts
import com.google.protobuf.ByteString
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Messages whose session broke on the receiving side: asked for, sent again, and shown in place of the notice. */
@RunWith(RobolectricTestRunner::class)
class MessageRecoveryTest {
    private val network = GroupNetwork()
    private val phones = mutableMapOf<String, Phone>()

    /** A test [Device] with the production inbound engine and both halves of the recovery. */
    private inner class Phone(val device: Device) {
        val acked = mutableListOf<ByteString>()
        val db = device.db
        val missing = MissingMessages(
            db.messageDao(), db.chatDao(), db.groupDao(), db.userDao(), device.outbox, { device.userId }, network.clock,
        )
        val engine = SyncEngine(
            source = object : InboundSource {
                override val deliveries = Channel<ServerFrame>()
                override val syncReplies = Channel<ServerFrame>()

                override suspend fun request(frame: ClientFrame): ServerFrame = error("unused")
            },
            opener = device.opener,
            applier = device.inbound,
            syncState = db.syncStateDao(),
            transaction = device.tx,
            acks = { acked += it },
            clock = network.clock,
            dispatchers = device.dispatchers,
            followUps = InboundFollowUps(DeliveryReceipts(db.messageDao(), device.outbox), missing),
            handled = db.handledEnvelopeDao(),
        )
        var fetches = 0
        private val prekeys = object : PreKeyBundleSource {
            override suspend fun fetchBundles(user: Ulid, deviceId: Int?): List<PreKeyBundle> {
                fetches++
                return listOf(published(phones.getValue(user.toString()).device).also { check(it.deviceId == deviceId) })
            }
        }
        val resender = MessageResender(
            db.messageDao(), db.chatDao(), db.groupDao(), db.userDao(), db.deviceDao(), device.dispatcher, device.outbox,
            SessionBootstrapper(prekeys, device.sessions, db.userDao(), db.deviceDao(), network.clock),
            device.distributor, device.credentials, { acked += it }, device.dispatchers,
        )

        suspend fun receive(envelopes: List<EncryptedMessage>) =
            engine.processBatch(envelopes.map { envelope -> serverFrame { deliver = envelope } })

        suspend fun chatWith(peer: Phone): Ulid {
            db.chatDao().findDirectChat(peer.device.userId)?.let { return it.id }
            val chat = ChatEntity(
                id = device.ulids.next(),
                type = ChatType.DIRECT,
                peerUserId = peer.device.userId,
                createdAt = network.now(),
                updatedAt = network.now(),
            )
            db.chatDao().insert(chat)
            return chat.id
        }

        suspend fun send(chat: Ulid, text: String): Ulid {
            network.clock.advanceBy(1)
            return device.messages.send(chat, OutgoingContent.Text(text)).messageId
        }

        suspend fun row(id: Ulid): MessageEntity? = db.messageDao().get(id)

        suspend fun loseSessionWith(peer: Phone) = device.sessions.deleteSession(peer.device.address)
    }

    private suspend fun published(device: Device): PreKeyBundle {
        val b = PreKeyBundleFactory(device.identity, device.preKeys).create(device.address.deviceId)
        fun bytes(b: ByteArray) = ByteString.copyFrom(b)
        return PreKeyBundle.newBuilder()
            .setRegistrationId(b.registrationId)
            .setDeviceId(b.deviceId)
            .setIdentityKey(bytes(b.identityKey.signingKey))
            .setIdentityAgreementKey(bytes(b.identityKey.agreementKey))
            .setIdentityAgreementSignature(bytes(PreKeyUpload.agreementSignature(device.identity.getIdentityKeyPair())))
            .setSignedPrekey(
                SignedPreKey.newBuilder().setKeyId(b.signedPreKeyId).setPublicKey(bytes(b.signedPreKey))
                    .setSignature(bytes(b.signedPreKeySignature)),
            )
            .setPqPrekey(
                PqPreKey.newBuilder().setKeyId(b.kyberPreKeyId).setPublicKey(bytes(b.kyberPreKey))
                    .setSignature(bytes(b.kyberPreKeySignature)),
            )
            .apply {
                val id = b.oneTimePreKeyId
                val key = b.oneTimePreKey
                if (id != null && key != null) setOneTimePrekey(OneTimePreKey.newBuilder().setKeyId(id).setPublicKey(bytes(key)))
            }
            .build()
    }

    private fun phone(name: String) = Phone(network.device(name)).also { phones[it.device.userId] = it }

    private var receiptsSeen = 0

    /** Resend requests handed to their addressees so far. */
    private val requests = mutableListOf<AckBatch>()

    /** Moves envelopes and resend requests until nothing is left to move. */
    private suspend fun settle() {
        repeat(ROUNDS) {
            phones.values.forEach { it.device.outbox.drain() }
            var moved = 0
            phones.values.forEach { phone ->
                val mail = network.relay.take(phone.device.address)
                moved += mail.size
                if (mail.isNotEmpty()) phone.receive(mail)
            }
            while (receiptsSeen < network.relay.receipts.size) {
                val ack = network.relay.receipts[receiptsSeen]
                val target = phones.getValue(network.relay.receiptTargets[receiptsSeen])
                receiptsSeen++
                if (ack.kind != AckBatch.Kind.RESEND) continue
                moved++
                requests += ack
                target.resender.process(request(ack))
            }
            if (moved == 0) return
        }
        error("recovery did not settle")
    }

    private fun request(ack: AckBatch) = serverFrame {
        mailboxId = network.devices.first().ulids.next().toByteString()
        this.ack = ack
    }

    @Test
    fun aMessageThatCannotBeReadIsAskedForAndReplacesItsNotice(): Unit = runBlocking {
        val alice = phone("alice")
        val bob = phone("bob")
        network.connectAll()
        val chat = alice.chatWith(bob)
        val bobsChat = bob.chatWith(alice)
        bob.loseSessionWith(alice)
        val id = alice.send(chat, "lost")

        alice.device.outbox.drain()
        bob.receive(network.relay.take(bob.device.address))
        val notice = bob.row(id)
        assertEquals(SystemEvent.MESSAGE_PENDING, notice?.systemEvent)
        assertEquals("a notice is not an unread message", 0, bob.db.chatDao().get(bobsChat)?.unreadCount)
        assertEquals("the relay may forget it: the request is durable", 1, bob.acked.size)

        settle()
        val message = bob.row(id)
        assertEquals("lost", message?.body)
        assertEquals(SystemEvent.NONE, message?.systemEvent)
        assertEquals(1, bob.db.chatDao().get(bobsChat)?.unreadCount)
        assertEquals(1, requests.size)

        val next = alice.send(chat, "works again")
        settle()
        assertEquals("works again", bob.row(next)?.body)
        assertEquals("no further request", 1, requests.size)
    }

    @Test
    fun aWholeBurstComesBack(): Unit = runBlocking {
        val alice = phone("alice")
        val bob = phone("bob")
        network.connectAll()
        val chat = alice.chatWith(bob)
        bob.chatWith(alice)
        val before = alice.send(chat, "read before")
        settle()
        bob.loseSessionWith(alice)
        val ids = listOf("one", "two", "three").map { alice.send(chat, it) }
        settle()
        assertEquals(listOf("one", "two", "three"), ids.map { bob.row(it)?.body })
        assertEquals("read before", bob.row(before)?.body)
        assertEquals(1, requests.size)
        assertNull("the burst's own notice is gone", WireIds.unpackIds(requests.single().messageIds).firstNotNullOfOrNull { bob.row(it) })
        assertEquals("one prekey spent", 1, alice.fetches)
    }

    @Test
    fun anEnvelopeTheRelayRepeatsIsOnlyDealtWithOnce(): Unit = runBlocking {
        val alice = phone("alice")
        val bob = phone("bob")
        network.connectAll()
        val id = alice.send(alice.chatWith(bob), "hello")
        alice.device.outbox.drain()
        val mail = network.relay.take(bob.device.address)
        bob.receive(mail)
        assertEquals("hello", bob.row(id)?.body)
        // Its message key is used up by now, so opening it again would fail and ask for it.
        bob.receive(mail)
        settle()
        assertTrue(requests.isEmpty())
        assertEquals("hello", bob.row(id)?.body)
        assertEquals(2, bob.acked.size)
    }

    @Test
    fun aDeletedMessageTakesItsNoticeWithIt(): Unit = runBlocking {
        val alice = phone("alice")
        val bob = phone("bob")
        network.connectAll()
        bob.chatWith(alice)
        bob.loseSessionWith(alice)
        val id = alice.send(alice.chatWith(bob), "regretted")
        alice.device.outbox.drain()
        bob.receive(network.relay.take(bob.device.address))
        assertNotNull(bob.row(id))
        alice.device.messages.deleteForMe(listOf(id))
        settle()
        assertNull(bob.row(id))
    }

    @Test
    fun onlyRecipientsAreAnsweredAndOnlyAFewTimes(): Unit = runBlocking {
        val alice = phone("alice")
        val bob = phone("bob")
        val eve = phone("eve")
        network.connectAll()
        alice.chatWith(eve)
        val id = alice.send(alice.chatWith(bob), "for bob")
        settle()
        val sent = network.relay.uplink.size

        fun ask(from: Phone) = request(
            ackBatch {
                kind = AckBatch.Kind.RESEND
                senderUser = Ulid.parse(from.device.userId).toByteString()
                senderDevice = 1
                messageIds = WireIds.packIds(listOf(id))
                chatId = id.toByteString()
            },
        )
        alice.resender.process(ask(eve))
        settle()
        assertNull("eve was never sent it", eve.row(id))

        val afterEve = network.relay.uplink.size
        assertEquals("only word that there is nothing to wait for", sent + 1, afterEve)
        repeat(10) { alice.resender.process(ask(bob)) }
        settle()
        assertTrue("sent again ${network.relay.uplink.size - afterEve} times", network.relay.uplink.size - afterEve in 1..3)
        assertEquals("for bob", bob.row(id)?.body)
    }

    @Test
    fun aGroupMemberWithoutTheSenderKeyGetsTheMessageAndTheKey(): Unit = runBlocking {
        val alice = phone("alice")
        val bob = phone("bob")
        val carol = phone("carol")
        network.connectAll()
        val group = network.devices.first().ulids.next()
        phones.values.forEach { phone ->
            val at = network.now()
            phone.db.groupDao().create(
                ChatEntity(id = group, type = ChatType.GROUP, title = "Team", createdAt = at, updatedAt = at),
                GroupEntity(id = group, chatId = group, name = "Team", createdBy = alice.device.userId, createdAt = at, updatedAt = at),
                phones.values.map {
                    GroupMemberEntity(group, it.device.userId, GroupRole.MEMBER, MemberStatus.ACTIVE, joinedAt = at)
                },
            )
        }
        bob.loseSessionWith(alice)
        val first = alice.send(group, "first")
        settle()
        assertEquals("first", carol.row(first)?.body)
        assertEquals("first", bob.row(first)?.body)
        assertTrue("the lost key was asked for too", requests.any { group in WireIds.unpackIds(it.messageIds) })

        val asked = requests.size
        val second = alice.send(group, "second")
        settle()
        assertEquals("second", bob.row(second)?.body)
        assertEquals("the key arrived this time", asked, requests.size)
    }

    @Test
    fun aPhoneThatWasAwayGetsWhatANewMemberWrote(): Unit = runBlocking {
        val alice = phone("alice")
        val bob = phone("bob")
        val carol = phone("carol")
        network.connectAll()
        val group = alice.device.groups.createGroup(NewGroup("Team", null, listOf(bob.device.userId)))
        settle()
        // Bob's phone is off while Carol is added, writes, is removed, comes back and writes again.
        val mail = mutableListOf<EncryptedMessage>()
        suspend fun others() = repeat(ROUNDS) {
            listOf(alice, carol).forEach { it.device.idle() }
            listOf(alice, carol).forEach { it.device.outbox.drain() }
            listOf(alice, carol).forEach { p -> network.relay.take(p.device.address).takeIf { it.isNotEmpty() }?.let { p.receive(it) } }
            mail += network.relay.take(bob.device.address)
        }
        alice.device.groups.addMembers(group, listOf(carol.device.userId))
        others()
        val first = carol.send(group, "hi all")
        others()
        alice.device.groups.removeMember(group, carol.device.userId)
        others()
        alice.device.groups.addMembers(group, listOf(carol.device.userId))
        others()
        val second = carol.send(group, "back again")
        others()
        bob.receive(mail)
        assertEquals("hi all", bob.row(first)?.body)
        assertEquals("back again", bob.row(second)?.body)
        assertEquals(mail.map { it.id }, bob.acked.takeLast(mail.size))
    }

    private companion object {
        const val ROUNDS = 40
    }
}
