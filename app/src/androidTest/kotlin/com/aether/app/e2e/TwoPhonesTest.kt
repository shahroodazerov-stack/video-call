package com.aether.app.e2e

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.aether.app.MainActivity
import com.aether.app.debug.TwoPhonesAccess
import com.aether.core.common.id.Ulid
import com.aether.core.crypto.applock.AppLockState
import com.aether.core.crypto.backup.BackupCredential
import com.aether.core.crypto.backup.RecoveryKey
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.model.AttachmentKind
import com.aether.core.database.model.CallOutcome
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.StoryAudience
import com.aether.core.database.search.MessageSearchQuery
import com.aether.core.network.http.ApiException
import com.aether.core.network.nqe.NetworkProfile
import com.aether.core.network.preview.LinkPreviewClient
import com.aether.core.network.preview.LinkPreviewResult
import com.aether.core.network.transport.NativeRelaySetup
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.Ping
import com.aether.core.sync.chat.EditResult
import com.aether.core.sync.chat.OutgoingContent
import com.aether.core.sync.chat.PreparedAttachment
import com.aether.core.sync.chat.SendOptions
import com.aether.core.sync.discovery.AddContactResult
import com.aether.core.sync.groups.ChannelInvite
import com.aether.core.sync.groups.NewChannel
import com.aether.core.sync.groups.NewGroup
import com.aether.core.sync.stories.StoryDraft
import com.aether.core.sync.stories.StoryDraftMedia
import com.aether.core.webrtc.group.CallRoom
import com.aether.core.webrtc.group.GroupCallPhase
import com.aether.core.webrtc.group.LiveKitGroupCall
import com.aether.core.webrtc.group.TileViewport
import com.aether.core.webrtc.notification.CallIntents
import com.aether.core.webrtc.screenshare.ScreenShareRequest
import com.aether.core.webrtc.session.CallPhase
import com.aether.core.webrtc.session.CallSessionController
import com.aether.core.webrtc.session.CallUiState
import com.aether.feature.calls.screenshare.ScreenCaptureContract
import com.aether.feature.home.model.ChatSwipeAction
import com.aether.feature.settings.backup.BackupOutcome
import com.aether.feature.settings.backup.RestoreOutcome
import dagger.hilt.android.EntryPointAccessors
import io.livekit.android.room.Room
import io.livekit.android.room.track.RemoteTrackPublication
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.VideoQuality
import java.io.File
import java.io.IOException
import java.time.Instant
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import livekit.org.webrtc.RTCStatsReport
import livekit.org.webrtc.VideoFrame
import livekit.org.webrtc.VideoSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.POST_NOTIFICATIONS,
        // The call screen asks for a headset too; an unanswered system box would hold the tapped call back.
        Manifest.permission.BLUETOOTH_CONNECT,
    )

    private val args: Bundle = InstrumentationRegistry.getArguments()

    /** A step may be given longer on a route that is slow by design. */
    private val patience by lazy { args.getString("e2ePatience")?.toLong() ?: STEP_MS }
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

    /**
     * Like [stage], for a stage in which the app's own notification opens a second activity: an [ActivityScenario]
     * cannot close the one underneath it, so this one is left to end with the process.
     */
    private fun unscopedStage(block: suspend CoroutineScope.() -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val launch = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        InstrumentationRegistry.getInstrumentation().startActivitySync(launch)
        runBlocking { withTimeout(STAGE_MS, block) }
    }

    private suspend fun <T> within(what: String, millis: Long = patience, block: suspend () -> T): T = try {
        val started = SystemClock.elapsedRealtime()
        // How long each wait took, so a slow route shows up in a run that passes too.
        withTimeout(millis) { block() }.also { Log.i("TwoPhones", "$role: ${(SystemClock.elapsedRealtime() - started) / 1_000} s for $what") }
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
        if (args.getString("s320Setup") == "1") marker("chat", chat.toString())
        if (isAnna) {
            val hello = send(chat, "hello from anna")
            awaitStatus(hello, MessageStatus.READ)
            readFromPeer("hello from ben")
        } else {
            readFromPeer("hello from anna")
            awaitStatus(send(chat, "hello from ben"), MessageStatus.READ)
        }
    }

    /** Database and receipt probe. The controller supplies only this device's outgoing text. */
    @Test
    fun softwareLink() {
        val count = checkNotNull(args.getString("s320Count")).toInt()
        require(count == 2 || count == 32)
        val cold = args.getString("s320Cold") == "1"
        val chat = Ulid.parse(markerFile("chat").readText())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val open = Intent(context, MainActivity::class.java)
            .setAction(MainActivity.ACTION_OPEN_CHAT)
            .putExtra(MainActivity.EXTRA_CHAT_ID, chat.toString())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        check(MainActivity.destinationOf(open) != null)
        ActivityScenario.launch<MainActivity>(open).use {
            runBlocking {
                withTimeout((count * 700L + 1_200L) * 1_000) {
                    load()
                    val peer = checkNotNull(app.chatDao().get(chat)?.peerUserId)
                    val messages = app.messageDao().observeLatest(chat, LATEST)
                    surface { it.isEditable }
                    if (!cold) {
                        // Keep waiting for setup traffic outside the measured interval.
                        val authenticated = app.relay().session.filterNotNull().first { it.isOpen }
                        // A separate instrumentation invocation restarts the process and loses the
                        // in-memory sender certificate. Provision it through an ordinary round trip.
                        val began = SystemClock.elapsedRealtime()
                        // Complete a real two-way exchange before either endpoint declares
                        // itself ready. Do not race the two process restarts or synthesize reads.
                        suspend fun seeSetup(who: String) {
                            val text = "setup-$who-$run"
                            val received = awaitText(chat, text)
                            assertEquals(peer, received.senderUserId)
                            surface { it.text?.toString() == text && it.isVisibleToUser }
                        }
                        if (!isAnna) seeSetup("anna")
                        val setup = send(chat, "setup-$role-$run")
                        awaitStatus(setup, MessageStatus.READ)
                        if (isAnna) seeSetup("ben")
                        app.outbox().pendingCount.first { it == 0 }
                        delay(10_000)
                        val current = checkNotNull(app.relay().session.value)
                        check(current.isOpen)
                        marker("protocol", current.connection.negotiatedProtocol)
                        marker("initial", authenticated.connection.negotiatedProtocol)
                        marker("native", "${NativeRelaySetup.stage}/${NativeRelaySetup.result}")
                        marker("warmup", (SystemClock.elapsedRealtime() - began).toString())
                        check(authenticated.isOpen && app.relay().session.value === authenticated)
                    }
                    val seen = messages.first().map { it.message.id }.toMutableSet()
                    val origin = SystemClock.elapsedRealtime()
                    val queueMonitor = launch {
                        app.outbox().pendingCount.collect { depth ->
                            val elapsed = SystemClock.elapsedRealtime() - origin
                            val events = markerFile("depth")
                            if (events.length() < 16_384) events.appendText("$elapsed $depth\n")
                        }
                    }
                    val monitor = launch {
                        app.relay().state.collect { state ->
                            val elapsed = SystemClock.elapsedRealtime() - origin
                            val events = markerFile("connections")
                            val previous = app.relay().previousCloseCategory
                            if (events.length() < 16_384) events.appendText("$elapsed ${state.javaClass.simpleName} $previous\n")
                        }
                    }
                    marker("ready", "1")
                    repeat(count) { i ->
                        if (isAnna == (i % 2 == 0)) {
                            val input = markerFile("draft$i")
                            while (!input.exists()) delay(100)
                            val command = input.readText().trim()
                            val words = String(Base64.decode(command.substringAfter(' '), Base64.DEFAULT), Charsets.UTF_8)
                            if (command.startsWith("review ")) {
                                val local = markerFile("localDraft")
                                val raw = local.readText()
                                check(raw.isNotBlank() && raw != words)
                                typeDraft(raw)
                                check(local.delete())
                                marker("corrected$i", "1")
                            }
                            val text = if (command.startsWith("checkin ")) selectPhrase(words) else typeDraft(words)
                            marker("prepared$i", Base64.encodeToString(text.toByteArray(), Base64.NO_WRAP))
                            while (!markerFile("send$i").exists()) delay(50)
                            val start = SystemClock.elapsedRealtime()
                            sendDraft()
                            marker("clicked$i", "1")
                            val id = messages.first { rows ->
                                rows.any { it.message.isOutgoing && it.message.body == text && it.message.id !in seen }
                            }.map { it.message }.single { it.isOutgoing && it.body == text && it.id !in seen }.id
                            seen.add(id)
                            marker("stored$i", fingerprint(id.toString()))
                            launch {
                                within("recipient receipt", if (cold) 1_500_000L else 900_000L) {
                                    app.messageDao().observe(id).filterNotNull().first {
                                        marker("status$i", it.message.status.code.toString())
                                        it.message.status == MessageStatus.DELIVERED || it.message.status == MessageStatus.READ
                                    }
                                }
                                marker("ack$i", (SystemClock.elapsedRealtime() - start).toString())
                            }
                        } else {
                            val items = messages.first { rows ->
                                rows.any { it.message.senderUserId == peer && it.message.id !in seen }
                            }
                            val received = items.map { it.message }.single { it.senderUserId == peer && it.id !in seen }
                            seen.add(received.id)
                            val bytes = checkNotNull(received.body).toByteArray(Charsets.UTF_8)
                            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                            marker("peerid$i", fingerprint(received.id.toString()))
                            marker("commit$i", digest.joinToString("") { "%02x".format(it) })
                            val visible = surface { it.text?.toString() == received.body && it.isVisibleToUser }
                            marker("shown$i", fingerprint(checkNotNull(visible.text).toString()))
                        }
                    }
                    while (!markerFile("finish").exists()) delay(100)
                    queueMonitor.cancel()
                    monitor.cancel()
                }
            }
        }
    }

    private fun fingerprint(value: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private suspend fun selectPhrase(words: String): String {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val attach = context.getString(com.aether.feature.chat.R.string.chat_attach)
        val catalog = context.getString(com.aether.feature.chat.R.string.check_in)
        val open = surface("attachment control") { it.isVisibleToUser && it.contentDescription?.toString() == attach }
        clickLabel(open)
        val choose = surface("check-in menu") { it.isVisibleToUser && it.text?.toString() == catalog }
        clickLabel(choose)
        val review = context.getString(com.aether.feature.chat.R.string.check_review)
        surface("check-in sheet") { it.text?.toString() == review }
        var nextScroll = SystemClock.elapsedRealtime() + 500
        val visible = surface("check-in phrase") { node ->
            if (
                node.isScrollable && node.isVisibleToUser && node.contentDescription?.toString() == catalog &&
                SystemClock.elapsedRealtime() >= nextScroll
            ) {
                node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                nextScroll = SystemClock.elapsedRealtime() + 800
            }
            node.isVisibleToUser && node.text?.toString() == words
        }
        clickLabel(visible)
        val preview = surface("exact check-in preview") {
            it.isVisibleToUser && it.text?.toString()?.startsWith("$words (") == true
        }
        val approved = checkNotNull(preview.text).toString()
        val useDraft = context.getString(com.aether.feature.chat.R.string.check_draft)
        clickLabel(surface("confirm check-in draft") { it.isVisibleToUser && it.text?.toString() == useDraft })
        val draft = surface("check-in review draft") {
            it.isEditable && it.isVisibleToUser && it.text?.toString() == approved
        }
        return checkNotNull(draft.text).toString()
    }

    // Compose can expose a button label as a separate, non-clickable child.
    private fun clickLabel(label: AccessibilityNodeInfo) {
        val button = generateSequence(label) { it.parent }.take(5).first { it.isClickable && it.isVisibleToUser }
        check(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private suspend fun typeDraft(text: String): String {
        val input = surface { it.isEditable && it.isVisibleToUser }
        val parameters = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        check(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, parameters))
        surface { it.isEditable && it.isVisibleToUser && it.text?.toString() == text }
        return text
    }

    private suspend fun sendDraft() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val label = context.getString(com.aether.feature.chat.R.string.chat_send)
        val send = surface { it.isClickable && it.isVisibleToUser && it.contentDescription?.toString() == label }
        check(send.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private suspend fun surface(
        description: String = "conversation accessibility surface",
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo = within(description) {
        val ui = InstrumentationRegistry.getInstrumentation().uiAutomation
        var match: AccessibilityNodeInfo? = null
        var window: String? = null
        while (match == null) {
            val nodes = ArrayDeque<AccessibilityNodeInfo>()
            ui.rootInActiveWindow?.let { root ->
                val owner = root.packageName?.toString()
                if (owner != window) {
                    window = owner
                    marker("window", owner ?: "unknown")
                }
                nodes.add(root)
            }
            while (nodes.isNotEmpty()) {
                val node = nodes.removeFirst()
                if (predicate(node)) {
                    match = node
                    break
                }
                repeat(node.childCount) { index -> node.getChild(index)?.let { nodes.add(it) } }
            }
            if (match == null) {
                // Re-fetch the real hierarchy after paging invalidations. Still require
                // exact visible text from the active window before reporting display.
                if (Build.VERSION.SDK_INT >= 34) ui.clearCache()
                delay(100)
            }
        }
        checkNotNull(match)
    }

    /** Synthetic debug-only voice fixture. Neither bytes nor digest are supplied to the receiver. */
    @Test
    fun softwareNote() {
        val codec = com.aether.core.media.voice.LowRateVoice
        val context = ApplicationProvider.getApplicationContext<Context>()
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking {
                withTimeout(2_100_000L) {
                    load()
                    val chat = Ulid.parse(markerFile("chat").readText())
                    val peer = checkNotNull(app.chatDao().get(chat)?.peerUserId)
                    val rows = app.messageDao().observeLatest(chat, LATEST)
                    val caption = "note-$run"
                    check(codec.available)
                    if (args.getString("noteReplay") == "1") {
                        check(!isAnna)
                        val id = Ulid.parse(markerFile("noteMessage").readText())
                        val row = rows.first().single { it.message.id == id }
                        check(row.message.body == caption && row.message.senderUserId == peer)
                        val item = row.attachments.single()
                        check(item.mimeType == codec.MIME)
                        marker("noteReopened", "1")
                        val bytes = app.downloads().download(item.id).readBytes()
                        val pcm = checkNotNull(codec.decode(bytes))
                        check(pcm.any { it.toInt() != 0 })
                        val before = SystemClock.elapsedRealtime()
                        com.aether.feature.chat.conversation.playExperimentalNote(context, pcm)
                        val elapsed = SystemClock.elapsedRealtime() - before
                        check(elapsed >= pcm.size / 8 - 500)
                        marker("played", "${fileDigest(bytes)} ${pcm.size} $elapsed")
                    } else {
                        val session = app.relay().session.filterNotNull().first { it.isOpen }
                        if (isAnna) {
                            val clip = markerFile("speech.ogg")
                            val data = checkNotNull(codec.encode(clip, com.aether.core.media.voice.LowRateVoice.Mode.LOW))
                            val file = markerFile("speech.ac2").apply { writeBytes(data) }
                            val kind = AttachmentKind.entries.firstOrNull { it.name == "DOCUMENT" }
                                ?: AttachmentKind.valueOf("FILE")
                            val note = PreparedAttachment(kind, codec.MIME, file.path, file.length(), fileName = "speech.ac2")
                            marker("noteReady", "${fileDigest(data)} ${data.size}")
                            while (!markerFile("noteSend").exists()) delay(50)
                            check(session.isOpen)
                            val sent = app.messages().send(chat, OutgoingContent.Media(listOf(note), caption = caption))
                            check(sent.pendingUploads.isNotEmpty())
                            sent.pendingUploads.forEach { app.uploads().enqueue(it) }
                            marker("noteQueued", "1")
                        } else {
                            check(rows.first().none { it.message.body == caption })
                            marker("noteReady", "1")
                            val note = rows.mapNotNull { batch ->
                                batch.singleOrNull { it.message.senderUserId == peer && it.message.body == caption }
                            }.first()
                            marker("noteMessage", note.message.id.toString())
                            if (args.getString("noteCache") == "1") {
                                val attachment = note.attachments.single()
                                val cached = app.downloads().download(attachment.id)
                                marker("noteCached", fileDigest(cached.readBytes()))
                            }
                        }
                        while (!markerFile("finish").exists()) delay(200)
                    }
                }
            }
        }
    }

    /** Offline companion. Only the sender constructs the fixture. The controller compares digests. */
    @Test
    fun softwareQueue() = stage {
        load()
        val chat = Ulid.parse(markerFile("chat").readText())
        val ids = mutableListOf<Ulid>()
        val expected = (1..20).map { i ->
            val words = if (i % 2 == 0) "Please meet Sara at gate" else "لطفاً به مینا خبر بده، در"
            "$words $i #${java.util.UUID.randomUUID()}"
        }
        expected.forEach { ids.add(send(chat, it)) }
        val data = ByteArray(PHOTO_BYTES).also { java.security.SecureRandom().nextBytes(it) }
        val file = markerFile("fixture").apply { writeBytes(data) }
        val photo = PreparedAttachment(AttachmentKind.IMAGE, "image/jpeg", file.path, file.length(), width = 640, height = 480)
        val bulk = app.messages().send(chat, OutgoingContent.Media(listOf(photo), caption = "fixture-$run"))
        bulk.pendingUploads.forEach { app.uploads().enqueue(it) }
        marker("bulkMessage", bulk.messageId.toString())
        ids.add(bulk.messageId)
        val urgent = "Please reply. (${java.time.Instant.now()})"
        ids.add(app.messages().checkIn(chat, urgent).messageId)
        marker("ids", ids.joinToString(","))
        marker("expected", (expected + urgent).joinToString(",") { fingerprint(it) })
        marker("bulk", fileDigest(data))
        checkPending()
        marker("queued", "1")
        while (!markerFile("finish").exists()) {
            delay(500)
            checkPending()
        }
    }

    private fun fileDigest(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private suspend fun checkPending() {
        val ids = markerFile("ids").readText().split(",").map { Ulid.parse(it) }
        check(ids.distinct().size == 22)
        ids.forEach { id ->
            val row = app.messageDao().observe(id).filterNotNull().first().message
            check(row.isOutgoing && row.status != MessageStatus.DELIVERED && row.status != MessageStatus.READ && row.status != MessageStatus.FAILED)
        }
    }

    @Test
    fun softwareDrain() {
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking {
                withTimeout(3_000_000L) {
                    load()
                    val chat = Ulid.parse(markerFile("chat").readText())
                    val peer = checkNotNull(app.chatDao().get(chat)?.peerUserId)
                    val started = SystemClock.elapsedRealtime()
                    val connections = launch {
                        app.relay().state.collect { state ->
                            val file = markerFile("drainState")
                            val elapsed = SystemClock.elapsedRealtime() - started
                            if (file.length() < 16_384) file.appendText("$elapsed ${state.javaClass.simpleName}\n")
                        }
                    }
                    val depth = launch {
                        app.outbox().pendingCount.collect { count ->
                            val file = markerFile("drainDepth")
                            val elapsed = SystemClock.elapsedRealtime() - started
                            if (file.length() < 16_384) file.appendText("$elapsed $count\n")
                        }
                    }
                    val transfer = if (isAnna) launch {
                        val id = Ulid.parse(markerFile("bulkMessage").readText())
                        var last = ""
                        app.messageDao().observe(id).collect { row ->
                            val status = row?.message?.status?.name ?: "Absent"
                            val state = row?.attachments?.singleOrNull()?.transferState?.name ?: "Absent"
                            val value = (status + "With" + state).replace("_", "")
                            val file = markerFile("drainMedia")
                            if (last != value && file.length() < 16_384) {
                                file.appendText("${SystemClock.elapsedRealtime() - started} $value\n")
                                last = value
                            }
                        }
                    } else null
                    val deliveries = if (isAnna) {
                        checkPending()
                        marker("restarted", "1")
                        while (!markerFile("restoring").exists()) {
                            checkPending()
                            marker("pending", SystemClock.elapsedRealtime().toString())
                            delay(500)
                        }
                        null
                    } else {
                        val messages = app.messageDao().observeLatest(chat, LATEST)
                        val initial = messages.first().map { it.message.id }.toSet()
                        marker("watching", "1")
                        launch {
                            launch {
                                messages.collect { rows ->
                                    val incoming = rows.map { it.message }.filter { it.id !in initial && it.senderUserId == peer }
                                    val hashes = incoming.mapNotNull { row -> row.body?.let { fingerprint(it) } }
                                    if (hashes.isNotEmpty()) marker("incoming", hashes.joinToString(","))
                                }
                            }
                            launch {
                                val photo = messages.mapNotNull { rows ->
                                    rows.singleOrNull { it.message.id !in initial && it.message.body == "fixture-$run" }
                                }.first()
                                marker("photoArrived", "1")
                                app.chats().markRead(chat, photo.message.id, mapOf(peer to listOf(photo.message.id)))
                                val item = photo.attachments.single()
                                marker("downloaded", fileDigest(app.downloads().download(item.id).readBytes()))
                            }
                        }
                    }
                    while (!markerFile("finish").exists()) delay(250)
                    connections.cancel()
                    depth.cancel()
                    transfer?.cancel()
                    deliveries?.cancel()
                }
            }
        }
    }

    /** New instrumentation process. No expected text supplied to the receiver. */
    @Test
    fun softwareHistory() = stage {
        load()
        val chat = Ulid.parse(markerFile("chat").readText())
        val rows = app.messageDao().observeLatest(chat, LATEST).first()
        val items = rows.mapNotNull { row -> row.message.body?.let { fingerprint(it) } }
        marker("history", items.joinToString(","))
    }

    private fun markerFile(name: String) = File(ApplicationProvider.getApplicationContext<Context>().filesDir, "s320-$name")

    private fun marker(name: String, value: String) {
        val temp = markerFile("$name.part")
        temp.writeText(value)
        check(temp.renameTo(markerFile(name)))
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
        awaitHearingEachOther(call)
        // Our hand may still be on its way.
        delay(SETTLE_MS)

        // Cameras on. Whoever has decoded the other's picture takes the hand down again.
        call.setCameraEnabled(true)
        call.setVisibleTiles(call.state.value.participants.filterNot { it.isLocal }.map { TileViewport(it.id, 320, 240) })
        var picture = emptyMap<String, Any?>()
        try {
            withTimeout(STEP_MS) {
                while (call.state.value.participants.any { it.handRaised }) {
                    picture = inbound(call.room, "video")
                    if ((picture["framesDecoded"] as? Number ?: 0).toLong() > 0) call.interactions.setHandRaised(false)
                    delay(POLL_MS)
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw AssertionError("$role: not both saw each other: ${call.state.value.participants}, picture here: $picture", e)
        }
        delay(SETTLE_MS)
        app.groupCalls().leave()
    }

    /** Both hear each other. Nobody may leave before the other one has heard them too, so whoever hears raises a hand. */
    private suspend fun awaitHearingEachOther(call: LiveKitGroupCall) {
        var sound = emptyMap<String, Any?>()
        try {
            withTimeout(STEP_MS) {
                while (!call.state.value.participants.all { it.handRaised }) {
                    sound = inbound(call.room, "audio")
                    // Audio that came out of the decoder. Packets we have no key for are dropped before it.
                    if ((sound["jitterBufferEmittedCount"] as? Number ?: 0).toLong() > 0) call.interactions.setHandRaised(true)
                    delay(POLL_MS)
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw AssertionError("$role: not both heard each other: ${call.state.value.participants}, sound here: $sound", e)
        }
    }

    private suspend fun inbound(room: Room, kind: String): Map<String, Any?> {
        val report = CompletableDeferred<RTCStatsReport>()
        room.getSubscriberRTCStats { report.complete(it) }
        return report.await().statsMap.values.firstOrNull { it.type == "inbound-rtp" && it.members["kind"] == kind }?.members.orEmpty()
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

    /** A group, where the admin deletes what the other wrote, and a broadcast list. */
    @Test
    fun s7_group() = stage {
        load()
        if (isAnna) {
            val group = app.groups().createGroup(NewGroup(GROUP, description = null, memberIds = listOf(peerId().toString())))
            awaitStatus(send(group, "hello group"), MessageStatus.READ)
            assertTrue(app.messages().revoke(group, awaitText(group, "hello from a member").id))
            val list = app.broadcasts().save(null, "Everyone", listOf(peerId().toString()))
            awaitStatus(send(list, "to the whole list"), MessageStatus.READ)
        } else {
            val group = theGroup()
            val hello = awaitText(group, "hello group")
            app.chats().markRead(group, hello.id, mapOf(checkNotNull(hello.senderUserId) to listOf(hello.id)))
            val mine = send(group, "hello from a member")
            within("the admin deleting it") { app.messageDao().observe(mine).filterNotNull().first { it.message.revokedByAdmin } }
            readFromPeer("to the whole list")
        }
    }

    /** Ben turns a group call down, then joins it while it is going on: both still hear each other. */
    @Test
    fun s7_joinLater() = stage {
        load()
        awaitHearingEachOther(groupCall())
        delay(SETTLE_MS)
        app.groupCalls().leave()
    }

    /**
     * Anna shares her screen into the group: Ben sees all of it, and a layer for weak internet that can still be read.
     * Then she is cut off until her room is lost, and the screen goes on by itself in the next one.
     */
    @Test
    fun s7_shareScreen() = stage {
        load()
        val call = groupCall()
        awaitHearingEachOther(call)
        delay(SETTLE_MS)
        if (isAnna) {
            app.groupCalls().startScreenShare(ScreenShareRequest(screenConsent(), withSystemAudio = false)).join()
            assertTrue("not sharing: ${call.state.value}", call.state.value.screenSharing)
            within("the other side to see the screen", STAGE_MS) { call.state.first { room -> room.participants.any { !it.handRaised } } }
            try {
                limitUplink(on = true, "loss 100%")
                within("the room to be lost", STAGE_MS) { app.groupCalls().active.first { it !== call } }
            } finally {
                limitUplink(on = false)
            }
            within("the other side to see the screen again", STAGE_MS) {
                app.groupCalls().state.filterNotNull().first { room -> room.participants.any { !it.isLocal && it.handRaised } }
            }
            assertTrue("still sharing", checkNotNull(app.groupCalls().state.value).screenSharing)
            app.groupCalls().stopScreenShare()
            within("the screen to stop") { app.groupCalls().state.filterNotNull().first { !it.screenSharing } }
            delay(SETTLE_MS)
        } else {
            val anna = within("the screen to be shared") {
                call.state.mapNotNull { room -> room.participants.firstOrNull { !it.isLocal && it.screenSharing } }.first().id
            }
            call.setVisibleTiles(listOf(TileViewport(anna, 1_080, 1_920, screenShare = true)))
            within("the track of the screen") { while (call.videoTrack(anna, screenShare = true) == null) delay(POLL_MS) }
            val pictures = Pictures()
            checkNotNull(call.videoTrack(anna, screenShare = true)).addRenderer(pictures)
            awaitShape(pictures, portrait = true)
            val screen = call.room.remoteParticipants.values.single().getTrackPublication(Track.Source.SCREEN_SHARE)
            (screen as RemoteTrackPublication).setVideoQuality(VideoQuality.LOW)
            try {
                withTimeout(STEP_MS) { while (pictures.width !in SMALL_SCREEN) delay(POLL_MS) }
            } catch (e: TimeoutCancellationException) {
                throw AssertionError("no small layer: ${pictures.width}x${pictures.height}", e)
            }
            val before = call.videoTrack(anna, screenShare = true)
            call.interactions.setHandRaised(false)
            within("the screen to come back", STAGE_MS) {
                while (call.videoTrack(anna, screenShare = true).let { it == null || it === before }) delay(POLL_MS)
            }
            val again = Pictures()
            checkNotNull(call.videoTrack(anna, screenShare = true)).addRenderer(again)
            awaitShape(again, portrait = true)
            call.interactions.setHandRaised(true)
            within("the screen to go away") { call.state.first { room -> room.participants.none { it.screenSharing } } }
        }
        app.groupCalls().leave()
    }

    private suspend fun groupCall(): LiveKitGroupCall {
        val group = checkNotNull(app.groupDao().getByChat(theGroup())) { "no group" }
        val room = CallRoom.Group(group.id.toBytes())
        if (isAnna) {
            app.groupCalls().join(room, group.name, role, video = false, micOn = true)
        } else {
            val ringing = within("the phone to ring") { call { it.phase == CallPhase.RINGING_LOCAL } }
            app.calls().decline(ringing.callId)
            within("the ringing to end") { ended() }
            // Anna's call is well under way, with a key of its own, before anyone else is in it.
            delay(SETTLE_MS)
            app.groupCalls().join(room, group.name, role, video = false, micOn = true)
        }
        return within("both in the room", STAGE_MS) {
            app.groupCalls().state.filterNotNull().first { it.phase == GroupCallPhase.CONNECTED && it.participants.size == 2 }
            checkNotNull(app.groupCalls().active.value)
        }
    }

    /** A photo: uploaded, announced, downloaded and the same bytes. */
    @Test
    fun s8_photo() = stage {
        load()
        val picture = ByteArray(PHOTO_BYTES) { (it * it + it / 7).toByte() }
        val chat = chatWithPeer()
        if (isAnna) {
            val file = File(ApplicationProvider.getApplicationContext<Context>().filesDir, "photo-$run.jpg").apply { writeBytes(picture) }
            val photo = PreparedAttachment(AttachmentKind.IMAGE, "image/jpeg", file.path, file.length(), width = 640, height = 480)
            val sent = app.messages().send(chat, OutgoingContent.Media(listOf(photo), caption = "a photo"))
            sent.pendingUploads.forEach { app.uploads().enqueue(it) }
            awaitStatus(sent.messageId, MessageStatus.READ)
        } else {
            val message = readFromPeer("a photo")
            val attachment = checkNotNull(app.messageDao().getWithRelations(message.id)).attachments.single()
            val file = within("the download") { app.downloads().download(attachment.id) }
            assertTrue("the photo changed on the way", picture.contentEquals(file.readBytes()))
        }
    }

    /** Reply, reaction, edit, delete for everyone and a poll, each seen on the other phone; then search finds them. */
    @Test
    fun s8_messages() = stage {
        load()
        val chat = chatWithPeer()
        if (isAnna) {
            val question = send(chat, "question $run")
            val answer = awaitText(chat, "answer $run")
            assertEquals("not a reply", question, answer.replyToMessageId)
            within("the reaction") { app.messages().observeReactions(question).first { r -> r.any { it.emoji == THUMB } } }
            assertEquals(EditResult.APPLIED, app.messages().edit(chat, question, "edited $run"))
            val mistake = send(chat, "mistake $run")
            awaitStatus(mistake, MessageStatus.READ)
            assertTrue("not deleted", app.messages().revoke(chat, mistake))
            val poll = app.messages().send(chat, OutgoingContent.Poll("tea $run?", listOf("yes", "no"))).messageId
            within("the vote") {
                app.messages().observeMessage(poll).filterNotNull().first { m -> !m.poll?.votes.isNullOrEmpty() }
            }
        } else {
            val question = readFromPeer("question $run")
            app.messages().send(chat, OutgoingContent.Text("answer $run"), SendOptions(replyToMessageId = question.id))
            app.messages().react(chat, question.id, THUMB, remove = false)
            within("the edit") { app.messageDao().observe(question.id).filterNotNull().first { it.message.body == "edited $run" } }
            val mistake = readFromPeer("mistake $run")
            within("the deletion") { app.messageDao().observe(mistake.id).filterNotNull().first { it.message.isRevoked } }
            val poll = within("the poll") {
                var found = app.messageDao().observeLatest(chat, LATEST).first().firstOrNull { it.message.type == MessageType.POLL }
                while (found == null) {
                    delay(POLL_MS)
                    found = app.messageDao().observeLatest(chat, LATEST).first().firstOrNull { it.message.type == MessageType.POLL }
                }
                found.message.id
            }
            // A vote names the poll itself, not the message that carries it.
            val pollId = app.messages().observeMessage(poll).filterNotNull().first().poll?.poll?.id
            assertTrue("vote refused", app.messages().vote(chat, checkNotNull(pollId) { "no poll" }, setOf(0)))
            val hits = app.search().search(MessageSearchQuery("edited"))
            assertTrue("search missed the edited message", hits.isNotEmpty())
        }
    }

    // ---- maximum privacy (the "tor" route of the script), after s1_text, s8_photo and s8_voiceAndFile ----

    @Test
    fun tor_preview() = stage {
        load()
        val previews = LinkPreviewClient(app.http(), MutableStateFlow(NetworkProfile.STANDARD_4G))
        val result = retrying("the link preview") {
            previews.preview("https://example.com/", userInitiated = true).also { check(it is LinkPreviewResult.Loaded) { "$it" } }
        }
        assertTrue(result is LinkPreviewResult.Loaded)
    }

    /** Under maximum privacy a call is not even started. */
    @Test
    fun tor_callRefused() = stage {
        load()
        app.calls().startCall(peerId().toBytes(), video = false).join()
        delay(TALK_MS)
        assertNull("a call was started", app.calls().activeCall.value)
    }

    /** The phone under maximum privacy, while the other one calls it. */
    @Test
    fun tor_notRung() = stage {
        load()
        val rang = withTimeoutOrNull(RING_WATCH_MS) { app.calls().activeCall.filterNotNull().first() }
        assertNull("the phone rang", rang)
    }

    /** The other phone, which calls directly: the call ends without being answered. */
    @Test
    fun tor_isRefused() = stage {
        load()
        // Time for the other phone to be listening.
        delay(TALK_MS)
        app.calls().startCall(peerId().toBytes(), video = false).join()
        within("the call to end") { ended() }
    }

    @Test
    fun tor_say() = stage {
        load()
        awaitStatus(send(chatWithPeer(), "${args.getString("torText")} $run"), MessageStatus.DELIVERED)
    }

    @Test
    fun tor_hear() = stage {
        load()
        readFromPeer("${args.getString("torText")} $run")
    }

    /**
     * The real switch, with a finger. The app ends its process to start again, and this test with it, so the script
     * reads the result from the phone rather than from here.
     */
    @Test
    fun tor_tapSwitch() = unscopedStage {
        load()
        tap(string(com.aether.feature.home.R.string.home_settings))
        tap(string(com.aether.feature.settings.R.string.settings_privacy_title))
        val title = string(com.aether.feature.settings.R.string.settings_privacy_maximum)
        val screen = ApplicationProvider.getApplicationContext<Context>().resources.displayMetrics
        val middle = screen.widthPixels / 2
        within("the switch to scroll into view") {
            while (title !in screenText()) {
                shell("input swipe $middle ${screen.heightPixels * 2 / 3} $middle ${screen.heightPixels / 3} 300")
                delay(SETTLE_MS)
            }
        }
        tap(title)
        tap(string(com.aether.feature.settings.R.string.settings_privacy_maximum_confirm))
        delay(TALK_MS)
        throw AssertionError("the app did not restart")
    }

    /** With no way to the gateway through Tor, a text stays on the phone. */
    @Test
    fun tor_held() = stage {
        load()
        // The chat the phone already has: looking the other person up would itself need the gateway.
        val chat = within("the chat on the phone") {
            app.chatDao().observeChatList(archived = false, includeLocked = false)
                .first { chats -> chats.any { it.chat.type == ChatType.DIRECT } }.first { it.chat.type == ChatType.DIRECT }.chat.id
        }
        val id = send(chat, "held $run")
        delay(HELD_MS)
        val status = checkNotNull(app.messageDao().observe(id).filterNotNull().first()).message.status
        assertTrue("the text left while Tor was cut: $status", status.code < MessageStatus.SENT.code)
    }

    /** The same text, once Tor is back. */
    @Test
    fun tor_flushed() = stage {
        load()
        val chat = chatWithPeer()
        awaitStatus(awaitText(chat, "held $run").id, MessageStatus.DELIVERED)
    }

    /** A voice note and a document: uploaded, downloaded and the same bytes. */
    @Test
    fun s8_voiceAndFile() = stage {
        load()
        val chat = chatWithPeer()
        val content = ByteArray(PHOTO_BYTES) { (it * 31 + it / 11).toByte() }
        listOf(
            Triple(AttachmentKind.VOICE_NOTE, "audio/ogg", "voice $run"),
            Triple(AttachmentKind.DOCUMENT, "application/pdf", "file $run"),
        ).forEach { (kind, mime, caption) ->
            if (isAnna) {
                val file = File(ApplicationProvider.getApplicationContext<Context>().filesDir, "${kind.name}-$run").apply {
                    writeBytes(content)
                }
                val attachment = PreparedAttachment(kind, mime, file.path, file.length(), durationMs = 2_000L, fileName = file.name)
                val sent = app.messages().send(chat, OutgoingContent.Media(listOf(attachment), caption = caption))
                sent.pendingUploads.forEach { app.uploads().enqueue(it) }
                awaitStatus(sent.messageId, MessageStatus.READ)
            } else {
                val message = readFromPeer(caption)
                val attachment = checkNotNull(app.messageDao().getWithRelations(message.id)).attachments.single()
                val file = within("the download of the $caption") { app.downloads().download(attachment.id) }
                assertTrue("$caption changed on the way", content.contentEquals(file.readBytes()))
            }
        }
    }

    /** A text status reaches the contact, and the author learns it was seen. */
    @Test
    fun s8_story() = stage {
        load()
        if (isAnna) {
            val id = app.stories().post(StoryDraft(StoryAudience.ALL_CONTACTS, text = "status $run"))
            app.stories().publish(id)
            within("the view") { app.stories().observeViews(id).first { it.isNotEmpty() } }
        } else {
            val story = within("the status") {
                val author = app.stories().observeAuthors().first { it.isNotEmpty() }.first().authorUserId
                app.stories().observeStories(author).first { it.isNotEmpty() }.first().story
            }
            assertEquals("status $run", story.body)
            app.stories().markViewed(story.id)
            delay(SETTLE_MS)
        }
    }

    /** A channel: the other subscribes by its invite and reads a post. */
    @Test
    fun s8_channel() = stage {
        load()
        val chat = chatWithPeer()
        if (isAnna) {
            val channel = app.channels().createChannel(NewChannel("News $run", null, null, withDiscussion = false))
            val invite = within("the invite") { app.channels().observeChannel(channel).filterNotNull().first().invite }
            send(chat, "join ${checkNotNull(invite).code}")
            within("the subscriber") { readFromPeer("subscribed $run") }
            app.channels().post(channel, "news $run")
            delay(SETTLE_MS)
        } else {
            val message = within("the invite") {
                var found = bodies(chat).filterNotNull().firstOrNull { it.startsWith("join ") }
                while (found == null) {
                    delay(POLL_MS)
                    found = bodies(chat).filterNotNull().firstOrNull { it.startsWith("join ") }
                }
                found
            }
            val invite = checkNotNull(ChannelInvite.parse(message.removePrefix("join ")))
            app.channels().subscribe(invite)
            within("the welcome") { app.channels().observeChannel(invite.channelId).filterNotNull().first { it.subscribed } }
            send(chat, "subscribed $run")
            within("the post") { app.channels().observePosts(invite.channelId).first { p -> p.any { it.body == "news $run" } } }
        }
    }

    /** Anna links a second device: the wiped other phone, which shows the QR code this one scans. */
    @Test
    fun s9_oldDevice() = stage {
        load()
        val approved = app.linking().approveCompanion(String(Base64.decode(checkNotNull(args.getString("e2eQr")), Base64.DEFAULT)))
        app.history().startSending(approved.transferId)
        within("the new device in the list") { app.linking().selfDevices.first { devices -> devices.size > 1 } }
        // What either device writes shows on the other.
        send(chatWithPeer(), "from my first device")
        awaitText(chatWithPeer(), "from my second device")
        awaitText(theGroup(), "to the group from my second device")
    }

    @Test
    fun s9_newDevice() = stage {
        app.accounts().load()
        val link = app.linking().startCompanionLink()
        val qr = File(ApplicationProvider.getApplicationContext<Context>().filesDir, "qr.txt")
        qr.writeText(Base64.encodeToString(link.qrContent.toByteArray(), Base64.NO_WRAP))
        val provision = checkNotNull(app.linking().awaitProvision(link)) { "nobody scanned the code" }
        app.linking().completeCompanionLink(provision)
        app.history().startReceiving(provision.transferId)
        val peer = within("the account") { checkNotNull(app.accountApi().lookupUsername(peerName)) }
        val chat = within("the chat on the new device") {
            while (app.chatDao().findDirectChat(peer) == null) delay(POLL_MS)
            app.chatDao().findDirectChat(peer)!!.id
        }
        awaitText(chat, "from my first device")
        within("the older messages") { while ("hello from ben" !in bodies(chat)) delay(POLL_MS) }
        send(chat, "from my second device")
        // It knows the groups made before it was linked, and can write in them.
        send(theGroup(), "to the group from my second device")
        within("both messages to leave") { app.outbox().pendingCount.first { it == 0 } }
    }

    /** Forwarding, pinning, muting, archiving, blocking and a disappearing message. */
    @Test
    fun s8_controls() = stage {
        load()
        val chat = chatWithPeer()
        val group = theGroup()
        if (isAnna) {
            val original = send(chat, "forward $run")
            app.messages().forward(listOf(original), listOf(group), hideSender = false)
            listRowActions(chat)

            awaitText(group, "blocked $run")
            send(chat, "while blocked $run")
            send(group, "sent $run")
            awaitText(group, "unblocked $run")
            send(chat, "after block $run")

            app.chats().setDisappearingTimer(chat, SHORTEST_TIMER)
            val vanishing = send(chat, "vanishes $run")
            awaitStatus(vanishing, MessageStatus.READ)
            // What the chat on screen does with its newest message; my own timer starts when I have seen it.
            app.chats().markRead(chat, vanishing, emptyMap())
            within("my disappearing message to go", GONE_MS) { while ("vanishes $run" in bodies(chat)) delay(POLL_MS) }
            app.chats().setDisappearingTimer(chat, null)
        } else {
            awaitText(group, "forward $run")
            val peer = peerId().toString()
            assertTrue("block refused", app.chats().setBlocked(peer, true))
            send(group, "blocked $run")
            awaitText(group, "sent $run")
            delay(SETTLE_MS)
            assertTrue("a blocked person's message arrived", "while blocked $run" !in bodies(chat))
            assertTrue("unblock refused", app.chats().setBlocked(peer, false))
            send(group, "unblocked $run")
            awaitText(chat, "after block $run")

            readFromPeer("vanishes $run")
            assertEquals(SHORTEST_TIMER, app.chatDao().get(chat)?.disappearingTimerSeconds)
            within("the disappearing message to go", GONE_MS) { while ("vanishes $run" in bodies(chat)) delay(POLL_MS) }
        }
    }

    /** Each swipe action of the chat list, on and off again. */
    private suspend fun listRowActions(chat: Ulid) {
        suspend fun row() = checkNotNull(app.chatDao().get(chat))
        listOf(true, false).forEach { on ->
            app.chatList().apply(chat.toString(), ChatSwipeAction.TogglePin)
            assertEquals("pin", on, row().pinnedAt != null)
            app.chatList().apply(chat.toString(), ChatSwipeAction.ToggleMute)
            assertEquals("mute", on, row().mutedUntil != null)
            app.chatList().apply(chat.toString(), ChatSwipeAction.ToggleArchive)
            assertEquals("archive", on, row().isArchived)
        }
    }

    /** A video message, a photo status and a video status: each arrives with the same bytes. */
    @Test
    fun s8_videoAndStories() = stage {
        load()
        val chat = chatWithPeer()
        val context = ApplicationProvider.getApplicationContext<Context>()
        fun bytes(seed: Int) = ByteArray(PHOTO_BYTES) { (it * seed + it / 13).toByte() }
        val statuses = listOf("image/jpeg" to bytes(17), "video/mp4" to bytes(23))
        if (isAnna) {
            val file = File(context.filesDir, "circle-$run").apply { writeBytes(bytes(29)) }
            val circle = PreparedAttachment(AttachmentKind.VIDEO_CIRCLE, "video/mp4", file.path, file.length(), durationMs = 2_000L)
            val sent = app.messages().send(chat, OutgoingContent.Media(listOf(circle), caption = "circle $run"))
            sent.pendingUploads.forEach { app.uploads().enqueue(it) }
            awaitStatus(sent.messageId, MessageStatus.READ)
            statuses.forEach { (mime, content) ->
                val media = File(context.filesDir, "status-${content.first()}-${mime.substringBefore('/')}-$run").apply { writeBytes(content) }
                val draft = StoryDraft(StoryAudience.ALL_CONTACTS, media = StoryDraftMedia(media, null, mime, 64, 64, null))
                assertTrue("$mime status not published", app.stories().publish(app.stories().post(draft)))
            }
        } else {
            val message = readFromPeer("circle $run")
            val attachment = checkNotNull(app.messageDao().getWithRelations(message.id)).attachments.single()
            val downloaded = within("the video message") { app.downloads().download(attachment.id) }
            assertTrue("video message changed on the way", bytes(29).contentEquals(downloaded.readBytes()))
            val author = peerId().toString()
            statuses.forEach { (mime, content) ->
                val story = within("the $mime status") {
                    app.stories().observeStories(author).first { list -> list.any { it.story.mimeType == mime } }
                        .first { it.story.mimeType == mime }.story
                }
                val path = within("the download of the $mime status") {
                    var path = app.stories().fetchMedia(story.id, preview = false)
                    while (path == null) {
                        delay(POLL_MS)
                        path = app.stories().fetchMedia(story.id, preview = false)
                    }
                    path
                }
                assertTrue("$mime status changed on the way", content.contentEquals(File(path).readBytes()))
            }
        }
    }

    /** The main paths with a finger on the real buttons: open a chat, write, send, call, answer and hang up. */
    @Test
    fun s10_taps() = unscopedStage {
        load()
        val chat = chatWithPeer()
        val text = "tapped $run"
        if (isAnna) {
            // A chat row reads out its name first, then the last message and the time.
            tap("@$peerName, ", prefix = true)
            typeDraft(text)
            sendDraft()
            awaitText(chat, text)
            awaitText(chat, "got it $run")
            tap(string(com.aether.feature.chat.R.string.chat_voice_call))
            talk()
            tap(string(com.aether.feature.calls.R.string.call_action_end))
            within("the call to end") { ended() }
        } else {
            awaitText(chat, text)
            send(chat, "got it $run")
            val ringing = within("the phone to ring") { call { it.phase == CallPhase.RINGING_LOCAL } }
            // With the app open the call rings as a banner of Android's own. Touching it opens the call screen,
            // which is what this does; the banner is in a window the test cannot read.
            val context = ApplicationProvider.getApplicationContext<Context>()
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .setAction(CallIntents.ACTION_SHOW_INCOMING)
                    .putExtra(CallIntents.EXTRA_CALL_ID, ringing.callId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
            tap(string(com.aether.feature.calls.R.string.call_action_answer))
            talk()
            within("the call to end") { ended() }
        }
    }

    private suspend fun pinSheet() {
        surface("the phone's PIN sheet") { it.isEditable && it.isVisibleToUser && it.isPassword }
    }

    /** Settings opened by hand, then the app lock: it covers the app and the phone's PIN opens it. */
    @Test
    fun s10_lockAndSettings() {
        shell("locksettings set-pin $PIN")
        try {
            stage {
                load()
                tap(string(com.aether.feature.home.R.string.home_settings))
                tap(string(com.aether.feature.settings.R.string.settings_privacy_title))
                surface("the privacy page") {
                    it.isVisibleToUser && it.text?.toString() == string(com.aether.feature.settings.R.string.settings_privacy_read_receipts)
                }
                app.securityPreferences().setAppLock(true)
                within("the lock to be on") { app.appLock().state.first { it == AppLockState.Unlocked } }
                app.appLock().engine.lockNow()
                val unlock = string(com.aether.app.R.string.app_lock_unlock)
                // The system's own PIN sheet opens by itself, at once, and hides what it covers: put it away first.
                pinSheet()
                val ui = InstrumentationRegistry.getInstrumentation().uiAutomation
                within("the sheet to close") {
                    while (ui.rootInActiveWindow?.packageName?.toString() != InstrumentationRegistry.getInstrumentation().targetContext.packageName) {
                        // The first press may only close the keyboard.
                        shell("input keyevent KEYCODE_BACK")
                        delay(SETTLE_MS)
                    }
                }
                tap(unlock)
                pinSheet()
                shell("input text $PIN")
                shell("input keyevent KEYCODE_ENTER")
                within("the app to open") { app.appLock().state.first { it == AppLockState.Unlocked } }
                app.securityPreferences().setAppLock(false)
            }
        } finally {
            shell("locksettings clear --old $PIN")
        }
    }

    private fun string(id: Int): String = ApplicationProvider.getApplicationContext<Context>().getString(id)

    /** Presses whatever on screen is labelled [label], or with [prefix] starts with it. */
    private suspend fun tap(label: String, prefix: Boolean = false) {
        fun CharSequence?.matches() = this != null && if (prefix) startsWith(label) else toString() == label
        val found = try {
            surface("\"$label\" to press") { it.isVisibleToUser && (it.text.matches() || it.contentDescription.matches()) }
        } catch (e: AssertionError) {
            throw AssertionError("${e.message}; on screen: ${screenText()}", e)
        }
        clickLabel(found)
    }

    /** The window in front and every label in it, to say what was there instead. */
    private fun screenText(): String {
        val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow ?: return "no window"
        val labels = mutableListOf<CharSequence>()
        val nodes = ArrayDeque(listOf(root))
        while (nodes.isNotEmpty()) {
            val node = nodes.removeFirst()
            listOfNotNull(node.text, node.contentDescription).forEach { labels += it }
            repeat(node.childCount) { index -> node.getChild(index)?.let { nodes.add(it) } }
        }
        return "${root.packageName}: ${labels.joinToString(" | ")}"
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
            var result: AddContactResult? = null
            do {
                // The other phone may still be signing up. Asking too often is refused, so wait as long as told.
                result = try {
                    retrying("looking up $peerName") { app.directory().addByUsername(peerName) }
                } catch (e: ApiException) {
                    if (e.status != RATE_LIMITED) throw e
                    delay(e.retryAfterMillis ?: LOOKUP_MS)
                    continue
                }
                if (result !is AddContactResult.Added) delay(LOOKUP_MS)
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
        val found = retrying("looking up $peerName") { app.accountApi().lookupUsername(peerName) }
        val id = checkNotNull(found) { "$peerName is not registered" }
        return checkNotNull(app.chatDao().findDirectChat(id)) { "no chat with $peerName" }.id
    }

    private suspend fun send(chat: Ulid, text: String): Ulid {
        app.messages().send(chat, OutgoingContent.Text(text))
        return within("the message in the chat") {
            app.messageDao().observeLatest(chat, LATEST).first { list -> list.any { it.message.body == text } }
                .first { it.message.body == text }.message.id
        }
    }

    private suspend fun awaitText(chat: Ulid, text: String): MessageEntity = within("\"$text\" to arrive") {
        app.messageDao().observeLatest(chat, LATEST).first { list -> list.any { it.message.body == text } }
            .first { it.message.body == text }.message
    }

    private suspend fun awaitStatus(id: Ulid, atLeast: MessageStatus) = within("$atLeast for a sent message") {
        app.messageDao().observe(id).filterNotNull().first { it.message.status.code >= atLeast.code && it.message.status != MessageStatus.FAILED }
    }

    private suspend fun theGroup(): Ulid = within("the group") {
        app.chatDao().observeChatList(archived = false, includeLocked = false)
            .first { chats -> chats.any { it.chat.type == ChatType.GROUP } }.first { it.chat.type == ChatType.GROUP }.chat.id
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
        // The receipt leaves before the stage ends; on a slow connection it first waits for others to go with.
        within("the receipt to leave") { app.outbox().pendingCount.first { it == 0 } }
        return message
    }

    /** A video call: whoever has seen the other's picture mutes, and nobody hangs up before both have. */
    @Test
    fun s2_video() = stage {
        load()
        val call = videoCall()
        awaitPicture(call)
        call.setMuted(true)
        within("the other side to see us") { call { it.remoteMuted } }
        delay(SETTLE_MS)
        if (isAnna) app.calls().hangUp(call.state.value.callId)
        within("the call to end") { ended() }
    }

    /** A video call of fixed length whose own summary (rate, round trip, loss, score) the script collects. */
    @Test
    fun s2_quality() = stage {
        load()
        val call = videoCall()
        awaitPicture(call)
        // netem words joined by underscores: the script passes one argument.
        val netem = args.getString("e2eNetem")?.replace('_', ' ')
        try {
            if (isAnna && netem != null) limitUplink(on = true, netem)
            delay(QUALITY_MS)
            marker("quality", call.quality.summary().toString())
        } finally {
            if (isAnna && netem != null) limitUplink(on = false)
        }
        if (isAnna) {
            delay(SETTLE_MS)
            app.calls().hangUp(call.state.value.callId)
        }
        within("the call to end") { ended() }
    }

    /**
     * The same weak uplink, watched for what matters when the video pauses: the voice goes on arriving at the other
     * phone, and once the connection is good again nothing is left queued behind.
     */
    @Test
    fun s2_weakVoice() = stage {
        load()
        val call = videoCall()
        val pictures = awaitPicture(call)
        if (isAnna) {
            try {
                limitUplink(on = true)
                awaitVideo(call, paused = true)
                delay(LISTEN_MS)
            } finally {
                limitUplink(on = false)
            }
            // What the connections to the server are doing while the call recovers, for when it does not.
            val sockets = StringBuilder()
            repeat(SOCKET_SAMPLES) {
                sockets.append("+${it * SOCKET_MS} ms ${serverSockets()} paused=${call.state.value.videoPausedByNetwork}\n")
                delay(SOCKET_MS)
            }
            marker("weaktcp", sockets.toString())
            awaitVideo(call, paused = false)
            delay(STEADY_MS)
        } else {
            within("the other side's video to stop") { while (pictures.sinceLastMs < STOPPED_MS) delay(POLL_MS) }
            // Only the voice is left now. Every window has to bring some of it.
            val windows = mutableListOf<Long>()
            var before = call.quality.summary().bytesReceived
            repeat(WINDOWS) {
                delay(WINDOW_MS)
                val now = call.quality.summary().bytesReceived
                windows += now - before
                before = now
            }
            marker("weakvoice", "bytes per $WINDOW_MS ms $windows")
            assertTrue("the voice stopped: $windows", windows.all { it > 0 })
            // Anna's link stays bad for LISTEN_MS, and her app tries the video in between: a picture that shows up
            // before the link is good again says nothing about recovery.
            delay(LISTEN_MS - WINDOWS * WINDOW_MS)
            val lifted = SystemClock.elapsedRealtime()
            var liveSince = lifted
            within("the picture to return and stay", RECOVERY_MS) {
                while (SystemClock.elapsedRealtime() - liveSince < HOLD_MS) {
                    delay(POLL_MS)
                    if (pictures.sinceLastMs >= STOPPED_MS) liveSince = SystemClock.elapsedRealtime()
                }
            }
            val telemetry = call.state.value.telemetry
            marker("weaklag", "steady ${liveSince - lifted} ms after the link was good again, then $telemetry")
            val roundTrip = checkNotNull(telemetry?.roundTripTimeMs) { "no round trip measured" }
            assertTrue("still behind: $telemetry", roundTrip < CAUGHT_UP_MS)
        }
        if (isAnna) app.calls().hangUp(call.state.value.callId)
        within("the call to end") { ended() }
    }

    /** Anna's connection turns bad in a video call: her video pauses, the call goes on, and the video comes back by itself. */
    @Test
    fun s2_weakLink() = stage {
        load()
        val call = videoCall()
        val pictures = awaitPicture(call)
        call.setMuted(true)
        within("the other side to see us") { call { it.remoteMuted } }
        if (isAnna) {
            try {
                limitUplink(on = true)
                awaitVideo(call, paused = true)
                delay(WEAK_MS)
                assertEquals("the call goes on", CallPhase.CONNECTED, call.state.value.phase)
            } finally {
                limitUplink(on = false)
            }
            awaitVideo(call, paused = false)
            delay(STEADY_MS)
            assertFalse("video stays on: ${call.state.value}", call.state.value.videoPausedByNetwork)
            call.setMuted(false)
            within("the other side to see us again") { call { !it.remoteMuted } }
            app.calls().hangUp(call.state.value.callId)
        } else {
            within("the other side's video to come back", STAGE_MS) { call { !it.remoteMuted } }
            // A laptop server's calls travel over TCP, which delivers the pictures sent just before the pause late instead
            // of losing them: they fill the start of the pause, so the other side sees a shorter stop (3.3 s of 5 measured).
            val stop = if (args.getString("e2eLaptop") == "1") WEAK_MS / 2 else WEAK_MS
            assertTrue("the picture stopped: ${pictures.longestGapMs} ms", pictures.longestGapMs >= stop)
            assertTrue("the picture is back: ${pictures.sinceLastMs} ms ago", pictures.sinceLastMs < SETTLE_MS)
            call.setMuted(false)
        }
        within("the call to end") { ended() }
    }

    /**
     * Anna's internet is gone for longer than any retry used to last: neither phone hangs up, and they find each other again
     * once it is back.
     */
    @Test
    fun s2_outage() = stage {
        load()
        val call = videoCall()
        val pictures = awaitPicture(call)
        // One after the other: once Anna sees Ben's, hers has arrived, and her line can be cut.
        if (isAnna) call.setMuted(true)
        within("the other side to see us") { call { it.remoteMuted } }
        if (!isAnna) call.setMuted(true)
        if (isAnna) {
            try {
                limitUplink(on = true, "loss 100%")
                within("the call to look for a connection") { call.state.value.phase == CallPhase.RECONNECTING }
                delay(OUTAGE_MS)
                assertEquals("the call waits", CallPhase.RECONNECTING, call.state.value.phase)
            } finally {
                limitUplink(on = false)
            }
            within("the call to be back", STAGE_MS) { call.state.value.phase == CallPhase.CONNECTED }
            awaitFreshPicture(pictures)
            call.setMuted(false)
            within("the other side to see us again", STAGE_MS) { call { !it.remoteMuted } }
            app.calls().hangUp(call.state.value.callId)
        } else {
            within("the other side to be back", OUTAGE_MS + STAGE_MS) { call { !it.remoteMuted } }
            // The gap counts once a picture ends it.
            awaitFreshPicture(pictures)
            assertTrue("the picture stopped: ${pictures.longestGapMs} ms", pictures.longestGapMs >= OUTAGE_MS)
            call.setMuted(false)
        }
        within("the call to end") { ended() }
    }

    /** Anna's Wi-Fi goes away in a video call: it moves to mobile data, and both pictures and the call go on. */
    @Test
    fun s2_switchNetwork() = stage {
        load()
        val call = videoCall()
        val pictures = awaitPicture(call)
        call.setMuted(true)
        within("the other side to see us") { call { it.remoteMuted } }
        if (isAnna) {
            try {
                shell("svc wifi disable")
                // Pictures already on their way over the old network are not the ones to count.
                delay(SETTLE_MS)
                awaitFreshPicture(pictures)
                assertEquals("the call goes on", CallPhase.CONNECTED, call.state.value.phase)
                // Said over the new network: this is how the other phone learns that the switch is over.
                call.setMuted(false)
                within("the other side to see us again") { call { !it.remoteMuted } }
            } finally {
                shell("svc wifi enable")
            }
            app.calls().hangUp(call.state.value.callId)
        } else {
            within("the other side to have switched", STAGE_MS) { call { !it.remoteMuted } }
            awaitFreshPicture(pictures)
            call.setMuted(false)
        }
        within("the call to end") { ended() }
    }

    /**
     * Anna shares her screen in a video call: Ben sees all of it, also after she turns the phone, still gets new pictures
     * when her connection is too weak for video, and sees her camera again afterwards. Muting is how they take turns.
     */
    @Test
    fun s2_shareScreen() = stage {
        load()
        val call = videoCall()
        val pictures = awaitPicture(call)
        call.setMuted(true)
        within("the other side to see us") { call { it.remoteMuted } }
        if (isAnna) {
            app.calls().startScreenShare(ScreenShareRequest(screenConsent(), withSystemAudio = false)).join()
            assertTrue("not sharing: ${call.state.value}", call.state.value.screenSharing)
            within("the other side to see the screen", STAGE_MS) { call { !it.remoteMuted } }
            try {
                shell("wm user-rotation lock 1")
                within("the other side to see it turned", STAGE_MS) { call { it.remoteMuted } }
            } finally {
                shell("wm user-rotation lock 0")
            }
            try {
                limitUplink(on = true, SLIDESHOW_LINK)
                awaitVideo(call, paused = true)
                call.setMuted(false)
                within("the other side to see the slideshow", STAGE_MS) { call { !it.remoteMuted } }
                assertTrue("still sharing: ${call.state.value}", call.state.value.screenSharing)
            } finally {
                limitUplink(on = false)
            }
            app.calls().stopScreenShare()
            within("the camera to be back", STAGE_MS) { call { it.localVideoEnabled && it.remoteMuted } }
            app.calls().hangUp(call.state.value.callId)
        } else {
            within("the screen to be shared", STAGE_MS) { call { it.remoteScreenSharing } }
            awaitShape(pictures, portrait = true)
            call.setMuted(false)
            awaitShape(pictures, portrait = false)
            call.setMuted(true)
            within("the other side's connection to turn bad", STAGE_MS) { call { !it.remoteMuted } }
            delay(SETTLE_MS)
            awaitFreshPicture(pictures)
            call.setMuted(false)
            within("the screen to stop", STAGE_MS) { call { !it.remoteScreenSharing } }
            delay(SETTLE_MS)
            awaitFreshPicture(pictures)
            call.setMuted(true)
        }
        within("the call to end") { ended() }
    }

    /** The user's yes to Android's own question, which the app op answers in their place. */
    private suspend fun screenConsent(): Intent {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        shell("appops set ${instrumentation.targetContext.packageName} PROJECT_MEDIA allow")
        val answer = CompletableDeferred<Intent?>()
        instrumentation.runOnMainSync {
            val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MainActivity>().single()
            activity.activityResultRegistry.register("e2e-screen", ScreenCaptureContract()) { answer.complete(it) }.launch(Unit)
        }
        return checkNotNull(within("the consent to share the screen") { answer.await() }) { "the screen may not be captured" }
    }

    /** Pictures as tall and as wide as the other phone's display, which is the same model as this one: nothing cut off, no bars. */
    private suspend fun awaitShape(pictures: Pictures, portrait: Boolean) {
        val size = Point()
        @Suppress("DEPRECATION") // The size of the display, not of a window.
        ApplicationProvider.getApplicationContext<Context>().getSystemService(DisplayManager::class.java)
            .getDisplay(Display.DEFAULT_DISPLAY).getRealSize(size)
        val long = maxOf(size.x, size.y).toFloat()
        val short = minOf(size.x, size.y)
        val expected = if (portrait) short / long else long / short
        try {
            withTimeout(STEP_MS) {
                while (pictures.height == 0 || abs(pictures.width.toFloat() / pictures.height / expected - 1) > SHAPE_TOLERANCE) delay(POLL_MS)
            }
        } catch (e: TimeoutCancellationException) {
            throw AssertionError("$role: picture ${pictures.width}x${pictures.height} instead of $expected", e)
        }
    }

    /** A picture that arrived only after this was called. */
    private suspend fun awaitFreshPicture(pictures: Pictures) {
        val since = SystemClock.elapsedRealtime()
        within("a new picture") { while (SystemClock.elapsedRealtime() - pictures.sinceLastMs <= since) delay(POLL_MS) }
    }

    /** Ben's phone is locked, its screen off and the app in the background: a call lights it up and is shown. */
    @Test
    fun s2_lockedRing() = unscopedStage {
        load()
        val chat = chatWithPeer()
        val locked = "locked $run"
        if (isAnna) {
            awaitText(chat, locked)
            app.calls().startCall(peerId().toBytes(), video = false).join()
            talk()
            app.calls().hangUp(checkNotNull(current()).callId)
        } else {
            val power = ApplicationProvider.getApplicationContext<Context>().getSystemService(PowerManager::class.java)
            try {
                shell("input keyevent KEYCODE_HOME")
                shell("input keyevent KEYCODE_SLEEP")
                within("the screen to go off") { while (power.isInteractive) delay(POLL_MS) }
                send(chat, locked)
                val ringing = within("the phone to ring") { call { it.phase == CallPhase.RINGING_LOCAL } }
                within("the screen to light up") { while (!power.isInteractive) delay(POLL_MS) }
                within("the call to be shown over the lock screen") {
                    while (!showsOurActivity()) delay(POLL_MS)
                }
                app.calls().answer(ringing.callId, withVideo = false)
                talk()
            } finally {
                shell("input keyevent KEYCODE_WAKEUP")
                shell("wm dismiss-keyguard")
            }
        }
        within("the call to end") { ended() }
    }

    private fun showsOurActivity(): Boolean {
        val top = shell("dumpsys activity activities").lineSequence().firstOrNull { "topResumedActivity" in it }
        return top != null && MainActivity::class.java.name in top
    }

    private suspend fun videoCall(): CallSessionController {
        if (isAnna) {
            app.calls().startCall(peerId().toBytes(), video = true).join()
        } else {
            val ringing = within("the phone to ring") { call { it.phase == CallPhase.RINGING_LOCAL } }
            assertTrue("a voice call came in", ringing.videoCall)
            app.calls().answer(ringing.callId, withVideo = true)
        }
        within("the call to connect") { call { it.phase == CallPhase.CONNECTED } }
        return checkNotNull(app.calls().activeCall.value)
    }

    private suspend fun awaitPicture(call: CallSessionController): Pictures {
        val pictures = Pictures()
        within("the other's video track") { call.videoTracks.mapNotNull { it.remote }.first() }.addSink(pictures)
        try {
            withTimeout(STEP_MS) { pictures.first.await() }
        } catch (e: TimeoutCancellationException) {
            throw AssertionError("$role: no picture arrived: ${call.state.value}", e)
        }
        return pictures
    }

    private suspend fun awaitVideo(call: CallSessionController, paused: Boolean) = try {
        withTimeout(STEP_MS) { call.state.first { it.videoPausedByNetwork == paused } }
    } catch (e: TimeoutCancellationException) {
        throw AssertionError("$role: video not ${if (paused) "paused" else "back"}: ${call.state.value}", e)
    }

    /** When the other's pictures arrive. */
    private class Pictures : VideoSink {
        val first = CompletableDeferred<Unit>()

        @Volatile private var last = 0L

        @Volatile var longestGapMs = 0L
            private set

        @Volatile var width = 0
            private set

        @Volatile var height = 0
            private set
        val sinceLastMs get() = SystemClock.elapsedRealtime() - last

        override fun onFrame(frame: VideoFrame) {
            val now = SystemClock.elapsedRealtime()
            if (last != 0L) longestGapMs = maxOf(longestGapMs, now - last)
            last = now
            width = frame.rotatedWidth
            height = frame.rotatedHeight
            first.complete(Unit)
        }
    }

    /** Lets this phone send next to nothing. Needs the root shell the script switches on. */
    private fun limitUplink(on: Boolean, limit: String = "rate 24kbit limit 10") {
        listOf("wlan0", "eth0").forEach { shell(if (on) "tc qdisc replace dev $it root netem $limit" else "tc qdisc del dev $it root") }
        val now = shell("tc qdisc show")
        assertEquals("network limit: $now", on, "netem" in now)
    }

    /** State, queues and TCP timers of this phone's connections to the server: no addresses but the port. */
    private fun serverSockets(): String = shell("ss -tino").lines().windowed(2)
        .filter { (socket, _) -> ":$SERVER_PORT " in "$socket " }
        .joinToString(" | ") { (socket, info) ->
            val queues = socket.trim().split(Regex("\\s+")).take(3).joinToString(" ")
            val timer = socket.substringAfter("timer:", "none")
            val tcp = info.trim().split(' ').filter { it.substringBefore(':') in TCP_FIELDS }.joinToString(" ")
            "$queues timer=$timer $tcp"
        }

    private fun shell(command: String): String {
        val output = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(output).bufferedReader().use { it.readText() }
    }

    private suspend fun placeCall() {
        app.calls().startCall(peerId().toBytes(), video = false).join()
        talk()
        // Not before the other side has talked as well: a slow phone gets there later.
        val callId = within("the other side to have talked") { call { it.remoteMuted } }.callId
        app.calls().hangUp(callId)
        within("the call to end") { ended() }
        heardThePeer(callId)
    }

    private suspend fun answerCall() {
        val ringing = within("the phone to ring") { call { it.phase == CallPhase.RINGING_LOCAL } }
        app.calls().answer(ringing.callId, withVideo = false)
        talk()
        checkNotNull(app.calls().activeCall.value).setMuted(true)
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
        // Says whether nothing was sent either, or the link never carried media, when this fails.
        assertTrue("no sound arrived: $log", log.bytesReceived > 0)
    }

    private fun current(): CallUiState? = app.calls().activeCall.value?.state?.value?.takeIf { it.phase != CallPhase.ENDED }

    private suspend fun call(matching: (CallUiState) -> Boolean): CallUiState =
        app.calls().activeCall.filterNotNull().flatMapLatest { it.state }.first(matching)

    /**
     * The call is over and the hang-up is with the gateway: the process ends with the stage, and after a slow line the hang-up
     * may still be waiting behind everything else. The gateway answers in order, so a ping sent after it says when.
     */
    private suspend fun ended() {
        while (current() != null) delay(POLL_MS)
        delay(SETTLE_MS)
        app.relay().request(ClientFrame.newBuilder().setPing(Ping.newBuilder().setClientTs(System.currentTimeMillis())).build())
    }

    private fun recoveryKey() = RecoveryKey.parse(checkNotNull(args.getString("e2eRecoveryKey")))

    private companion object {
        const val STAGE_MS = 300_000L
        const val STEP_MS = 90_000L
        const val POLL_MS = 500L
        const val SETTLE_MS = 3_000L
        const val TALK_MS = 4_000L
        private const val RING_WATCH_MS = 45_000L
        private const val HELD_MS = 30_000L
        const val QUALITY_MS = 30_000L
        const val LISTEN_MS = 30_000L
        const val STOPPED_MS = 2_000L
        const val WINDOW_MS = 3_000L
        const val WINDOWS = 5
        const val CAUGHT_UP_MS = 1_000

        /** The app waits longer before each new try of the video; recovery has this long. */
        const val RECOVERY_MS = 45_000L
        const val HOLD_MS = 10_000L
        const val SOCKET_SAMPLES = 10
        const val SOCKET_MS = 3_000L
        const val SERVER_PORT = 8443
        val TCP_FIELDS = setOf("rto", "backoff", "cwnd", "unacked", "retrans", "lastsnd", "lastrcv")
        const val WEAK_MS = 5_000L

        /** A lost call used to end after 60 seconds. */
        const val OUTAGE_MS = 90_000L

        /** Less than the camera needs, but with the patience of a real modem: packets wait instead of being dropped at once. */
        const val SLIDESHOW_LINK = "rate 34kbit limit 60"
        const val SHAPE_TOLERANCE = 0.05f

        /** The layer for weak internet, give or take what the encoder rounds. */
        val SMALL_SCREEN = 500..580

        /** Longer than a retry of the video that fails. */
        const val STEADY_MS = 20_000L
        const val UNANSWERED_CALL_MS = 5_000L
        const val RETRIES = 20
        const val LATEST = 50
        const val GROUP = "Two phones"
        const val PHOTO_BYTES = 300_000
        const val SHORTEST_TIMER = 30L
        const val GONE_MS = 150_000L
        const val PIN = "2580"
        const val RATE_LIMITED = 429
        const val LOOKUP_MS = 3_000L
        const val THUMB = "👍"
    }
}
