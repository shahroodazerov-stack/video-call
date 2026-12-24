package com.aether.app.e2e

import android.Manifest
import android.content.Context
import android.os.Bundle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.aether.app.MainActivity
import com.aether.app.debug.TwoPhonesAccess
import com.aether.core.common.id.Ulid
import com.aether.core.crypto.backup.BackupCredential
import com.aether.core.crypto.backup.RecoveryKey
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.model.CallOutcome
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.MessageStatus
import com.aether.core.network.http.ApiException
import com.aether.core.sync.chat.OutgoingContent
import com.aether.core.sync.discovery.AddContactResult
import com.aether.core.webrtc.group.GroupCallPhase
import com.aether.core.webrtc.session.CallPhase
import com.aether.core.webrtc.session.CallUiState
import com.aether.feature.settings.backup.BackupOutcome
import com.aether.feature.settings.backup.RestoreOutcome
import dagger.hilt.android.EntryPointAccessors
import io.livekit.android.room.Room
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import livekit.org.webrtc.RTCStatsReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * One phone's half of a conversation between two real app installs and a real gateway. `scripts/run_two_phones.sh`
 * starts a stage on both phones at once (or on one, while the other's app is not running) and passes the arguments;
 * without them, as in the ordinary connected tests, everything here is skipped.
 */
@RunWith(AndroidJUnit4::class)
class TwoPhonesTest {
    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    private val args: Bundle = InstrumentationRegistry.getArguments()
    private val role = args.getString("e2eRole").orEmpty()
    private val run = args.getString("e2eRun").orEmpty()
    private val app: TwoPhonesAccess by lazy {
        EntryPointAccessors.fromApplication(ApplicationProvider.getApplicationContext<Context>(), TwoPhonesAccess::class.java)
    }
    private val isAnna get() = role == "anna"
    private val peerName get() = nameOf(if (isAnna) "ben" else "anna")

    @Before
    fun onlyWithTwoPhones() = assumeTrue("needs scripts/run_two_phones.sh", role.isNotEmpty())

    private fun nameOf(who: String) = "${who}_$run"

    private fun stage(block: suspend CoroutineScope.() -> Unit) {
        ActivityScenario.launch(MainActivity::class.java).use { runBlocking { withTimeout(STAGE_MS, block) } }
    }

    private suspend fun <T> within(what: String, millis: Long = STEP_MS, block: suspend () -> T): T = try {
        withTimeout(millis) { block() }
    } catch (e: TimeoutCancellationException) {
        throw AssertionError("$role: not within ${millis / 1_000} s: $what", e)
    }

    // ---- stages, in the order the script runs them ----

    /** Both sign up, find each other, talk and see each other's ticks. */
    @Test
    fun s1_text() = stage {
        register()
        app.accountApi().claimUsername(nameOf(role))
        val chat = meetPeer()
        if (isAnna) {
            val hello = send(chat, "hello from anna")
            awaitStatus(hello, MessageStatus.READ)
            readFromPeer("hello from ben")
        } else {
            readFromPeer("hello from anna")
            awaitStatus(send(chat, "hello from ben"), MessageStatus.READ)
        }
    }

    /** A voice call each way, connected and with sound arriving on both sides. */
    @Test
    fun s2_calls() = stage {
        load()
        if (isAnna) {
            placeCall()
            answerCall()
        } else {
            answerCall()
            placeCall()
        }
    }

    /** Adding a person moves a call into a LiveKit room. Nobody has the id that is added, so the two stay among themselves. */
    @Test
    fun s2_addPerson() = stage {
        load()
        if (isAnna) {
            app.calls().startCall(peerId().toBytes(), video = false).join()
            talk()
            app.calls().addPerson(app.ids().next().toBytes())
        } else {
            val ringing = within("the phone to ring") { call { it.phase == CallPhase.RINGING_LOCAL } }
            app.calls().answer(ringing.callId, withVideo = false)
        }
        val call = within("the call to move into a room") {
            app.groupCalls().state.filterNotNull().first { it.phase == GroupCallPhase.CONNECTED && it.participants.size == 2 }
            checkNotNull(app.groupCalls().active.value)
        }
        var sound = emptyMap<String, Any?>()
        try {
            // Nobody may leave before the other one has heard them too, so whoever hears raises a hand.
            withTimeout(STEP_MS) {
                while (!call.state.value.participants.all { it.handRaised }) {
                    sound = inboundAudio(call.room)
                    // Audio that came out of the decoder. Packets we have no key for are dropped before it.
                    if ((sound["jitterBufferEmittedCount"] as? Number ?: 0).toLong() > 0) call.interactions.setHandRaised(true)
                    delay(POLL_MS)
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw AssertionError("$role: not both heard each other: ${call.state.value.participants}, sound here: $sound", e)
        }
        // Our hand may still be on its way.
        delay(SETTLE_MS)
        app.groupCalls().leave()
    }

    private suspend fun inboundAudio(room: Room): Map<String, Any?> {
        val report = CompletableDeferred<RTCStatsReport>()
        room.getSubscriberRTCStats { report.complete(it) }
        return report.await().statsMap.values.firstOrNull { it.type == "inbound-rtp" }?.members.orEmpty()
    }

    /** Only one phone's app is running: a message and a call that nobody answers. */
    @Test
    fun s3_whileAway() = stage {
        load()
        send(chatWithPeer(), "sent while you were away").let { awaitStatus(it, MessageStatus.SENT) }
        app.calls().startCall(peerId().toBytes(), video = false).join()
        within("the call to be placed") { call { it.phase == CallPhase.CALLING } }
        delay(UNANSWERED_CALL_MS)
        app.calls().hangUp(checkNotNull(current()).callId)
        within("the call to end") { ended() }
        // The hang-up leaves with the process still alive.
        delay(SETTLE_MS)
    }

    /** The other phone comes back: the message is there, and the call is in its history as missed. */
    @Test
    fun s4_back() = stage {
        load()
        readFromPeer("sent while you were away")
        within("the missed call") {
            app.chatDao().findDirectChat(peerId().toString())!!.let { chat ->
                app.callLogDao().observeForChat(chat.id, limit = 10).first { log -> log.any { it.call.outcome == CallOutcome.MISSED } }
            }
        }
    }

    @Test
    fun s5_backUp() = stage {
        load()
        app.backups().enableWithRecoveryKey(recoveryKey())
        assertEquals(BackupOutcome.Succeeded, app.backups().runBackup())
    }

    /** The app was wiped: a new phone with the same number. Everything comes back, and the chat goes on. */
    @Test
    fun s6_newPhone() = stage {
        register()
        val descriptor = within("finding the backup") { checkNotNull(app.backups().findBackup()) }
        val credential = BackupCredential.Recovery(recoveryKey())
        assertEquals(RestoreOutcome.Restored, app.backups().restore(descriptor, credential))
        val chat = chatWithPeer()
        val bodies = bodies(chat)
        listOf("hello from anna", "hello from ben", "sent while you were away").forEach { assertTrue("$it in $bodies", it in bodies) }
        awaitStatus(send(chat, "from my new phone"), MessageStatus.DELIVERED)
        readFromPeer("welcome back")
    }

    /** The one who kept their phone, at the same time as [s6_newPhone]. */
    @Test
    fun s6_oldFriend() = stage {
        load()
        readFromPeer("from my new phone")
        awaitStatus(send(chatWithPeer(), "welcome back"), MessageStatus.DELIVERED)
    }

    // ---- steps ----

    private suspend fun load() {
        app.accounts().load()
        within("being signed in") { app.accounts().isRegistered.first { it } }
    }

    private suspend fun register() {
        val number = checkNotNull(args.getString("e2eNumber"))
        val code = checkNotNull(args.getString("e2eCode"))
        val accounts = app.accounts()
        accounts.load()
        accounts.verifyOtp(retrying("asking for a code") { accounts.requestOtp(number) }, code, displayName = role)
        within("publishing prekeys") { while (!accounts.publishPreKeysIfNeeded()) delay(POLL_MS) }
    }

    private suspend fun meetPeer(): Ulid {
        val added = within("finding $peerName") {
            var result: AddContactResult
            do {
                result = retrying("looking up $peerName") { app.directory().addByUsername(peerName) }
                if (result !is AddContactResult.Added) delay(POLL_MS)
            } while (result !is AddContactResult.Added)
            result as AddContactResult.Added
        }
        app.chatDao().findDirectChat(added.userId)?.let { return it.id }
        val now = Instant.now()
        val chat = ChatEntity(app.ids().next(), ChatType.DIRECT, peerUserId = added.userId, createdAt = now, updatedAt = now)
        app.chatDao().insert(chat)
        return checkNotNull(app.chatDao().findDirectChat(added.userId)).id
    }

    private suspend fun <T> retrying(what: String, block: suspend () -> T): T {
        repeat(RETRIES) {
            try {
                return block()
            } catch (e: ApiException) {
                throw e
            } catch (_: IOException) {
                delay(POLL_MS)
            }
        }
        throw AssertionError("$role: $what kept failing")
    }

    private suspend fun peerId(): Ulid = Ulid.parse(checkNotNull(app.chatDao().get(chatWithPeer())?.peerUserId))

    private suspend fun chatWithPeer(): Ulid {
        val id = checkNotNull(app.accountApi().lookupUsername(peerName)) { "$peerName is not registered" }
        return checkNotNull(app.chatDao().findDirectChat(id)) { "no chat with $peerName" }.id
    }

    private suspend fun send(chat: Ulid, text: String): Ulid {
        app.messages().send(chat, OutgoingContent.Text(text))
        return within("the message in the chat") {
            app.messageDao().observeLatest(chat, LATEST).first { list -> list.any { it.message.body == text } }
                .first { it.message.body == text }.message.id
        }
    }

    private suspend fun awaitStatus(id: Ulid, atLeast: MessageStatus) = within("$atLeast for a sent message") {
        app.messageDao().observe(id).filterNotNull().first { it.message.status.code >= atLeast.code && it.message.status != MessageStatus.FAILED }
    }

    private suspend fun bodies(chat: Ulid) = app.messageDao().observeLatest(chat, LATEST).first().map { it.message.body }

    /** Waits for [text] and opens the chat, which is what sends the read receipt. */
    private suspend fun readFromPeer(text: String): MessageEntity {
        val peer = checkNotNull(app.accountApi().lookupUsername(peerName))
        val message = within("\"$text\" to arrive") {
            while (app.chatDao().findDirectChat(peer) == null) delay(POLL_MS)
            val chat = app.chatDao().findDirectChat(peer)!!.id
            app.messageDao().observeLatest(chat, LATEST).first { list -> list.any { it.message.body == text } }
                .first { it.message.body == text }.message
        }
        assertEquals(peer, message.senderUserId)
        app.chats().acceptRequest(message.chatId)
        app.chats().markRead(message.chatId, message.id, mapOf(peer to listOf(message.id)))
        // The receipt leaves before the stage ends.
        delay(SETTLE_MS)
        return message
    }

    private suspend fun placeCall() {
        app.calls().startCall(peerId().toBytes(), video = false).join()
        talk()
        val callId = checkNotNull(current()).callId
        app.calls().hangUp(callId)
        within("the call to end") { ended() }
        heardThePeer(callId)
    }

    private suspend fun answerCall() {
        val ringing = within("the phone to ring") { call { it.phase == CallPhase.RINGING_LOCAL } }
        app.calls().answer(ringing.callId, withVideo = false)
        talk()
        within("the other side to hang up") { ended() }
        heardThePeer(ringing.callId)
    }

    private suspend fun talk() {
        within("the call to connect") { call { it.phase == CallPhase.CONNECTED } }
        delay(TALK_MS)
        assertNotNull("the call broke off", current())
    }

    /** Sound arrived: the emulator's microphone is silent, but silence is encoded and sent too. */
    private suspend fun heardThePeer(callId: String) = within("the finished call in the history") {
        var log = app.callLogDao().findByCallId(callId)
        while (log?.endedAt == null) {
            delay(POLL_MS)
            log = app.callLogDao().findByCallId(callId)
        }
        assertEquals(CallOutcome.ANSWERED, log.outcome)
        assertTrue("no sound arrived", log.bytesReceived > 0)
    }

    private fun current(): CallUiState? = app.calls().activeCall.value?.state?.value?.takeIf { it.phase != CallPhase.ENDED }

    private suspend fun call(matching: (CallUiState) -> Boolean): CallUiState =
        app.calls().activeCall.filterNotNull().flatMapLatest { it.state }.first(matching)

    private suspend fun ended() {
        while (current() != null) delay(POLL_MS)
    }

    private fun recoveryKey() = RecoveryKey.parse(checkNotNull(args.getString("e2eRecoveryKey")))

    private companion object {
        const val STAGE_MS = 300_000L
        const val STEP_MS = 90_000L
        const val POLL_MS = 500L
        const val SETTLE_MS = 3_000L
        const val TALK_MS = 4_000L
        const val UNANSWERED_CALL_MS = 5_000L
        const val RETRIES = 20
        const val LATEST = 50
    }
}
