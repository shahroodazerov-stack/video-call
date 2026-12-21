package com.aether.core.sync.chat

import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.time.FakeClock
import com.aether.core.crypto.identity.IdentityChangedEvent
import com.aether.core.crypto.identity.IdentityKey
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.SystemEvent
import com.aether.core.sync.testing.TestTransactions
import com.aether.core.sync.testing.inMemoryDatabase
import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A peer's new identity key shows once in the chat with them, whichever of their devices reported it. */
@RunWith(RobolectricTestRunner::class)
class IdentityChangeNoticesTest {
    private val clock = FakeClock(Instant.parse("2026-12-17T10:00:00Z").toEpochMilli())
    private val db = inMemoryDatabase(clock)
    private val notices = IdentityChangeNotices(TestTransactions(db), db.chatDao(), db.messageDao(), db.userDao(), UlidGenerator(clock))
    private val peer = "01J00000000000000000000BOB"
    private val chatId = UlidGenerator(clock).next()

    @After
    fun close() = db.close()

    private fun key(seed: Int) = IdentityKey(ByteArray(32) { seed.toByte() }, ByteArray(32) { (seed + 1).toByte() })

    private fun change(device: Int, key: IdentityKey, verified: Boolean = false) =
        IdentityChangedEvent(ProtocolAddress(peer, device), key(0), key, verified, clock.nowMillis())

    private suspend fun seedChat() {
        val at = Instant.ofEpochMilli(clock.nowMillis())
        db.userDao().upsertAll(listOf(UserEntity(id = peer, displayName = "Bob", createdAt = at, updatedAt = at)))
        db.chatDao().insert(ChatEntity(id = chatId, type = ChatType.DIRECT, peerUserId = peer, createdAt = at, updatedAt = at))
    }

    @Test
    fun aNewKeyIsRecordedOncePerKeyAndNeverUnread(): Unit = runBlocking {
        seedChat()

        assertTrue(notices.record(change(device = 1, key(7), verified = true)))
        assertFalse("the peer's second device reports the same key", notices.record(change(device = 2, key(7))))
        clock.advanceBy(1_000)
        assertTrue("a further change is shown again", notices.record(change(device = 1, key(9))))

        val rows = db.messageDao().observeLatest(chatId, 10).first().map { it.message }.sortedBy { it.timestamp }
        assertEquals(listOf(MessageType.SYSTEM, MessageType.SYSTEM), rows.map { it.type })
        assertEquals(listOf(SystemEvent.SECURITY_CODE_CHANGED, SystemEvent.SECURITY_CODE_CHANGED), rows.map { it.systemEvent })
        assertEquals(listOf<Long?>(1L, 0L), rows.map { it.systemValue })
        assertTrue(rows.none { it.isOutgoing })
        assertEquals(0, db.chatDao().get(chatId)!!.unreadCount)
    }

    @Test
    fun verifyingIsNotedAndANewKeyClearsTheVerifiedMark(): Unit = runBlocking {
        seedChat()
        notices.verificationChanged(peer, verified = true, Instant.ofEpochMilli(clock.nowMillis()))
        assertTrue(db.userDao().get(peer)!!.identityVerified)
        val marked = db.messageDao().latestNotice(chatId, SystemEvent.IDENTITY_VERIFIED)!!
        assertEquals(1L, marked.systemValue)
        assertTrue("the local user did it", marked.isOutgoing)

        clock.advanceBy(1_000)
        notices.record(change(device = 1, key(7), verified = true))
        assertFalse("a verification covers one key", db.userDao().get(peer)!!.identityVerified)
    }

    @Test
    fun noChatWithThePeerMeansNoNotice(): Unit = runBlocking {
        assertFalse(notices.record(change(device = 1, key(7))))
    }
}
