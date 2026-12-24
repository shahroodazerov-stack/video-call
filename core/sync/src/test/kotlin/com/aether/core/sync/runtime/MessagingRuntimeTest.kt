package com.aether.core.sync.runtime

import com.aether.core.sync.chat.ExpirationScheduler
import com.aether.core.sync.chat.PendingMediaReleaser
import com.aether.core.sync.chat.PresenceRepository
import com.aether.core.sync.chat.ScheduledSendScheduler
import com.aether.core.sync.engine.SyncEngine
import com.aether.core.sync.location.LiveLocationRepository
import com.aether.core.sync.outbox.DeviceAddress
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.prekey.SessionBootstrapper
import com.aether.core.sync.profile.ProfileSharing
import com.aether.core.sync.receipts.ReceiptProcessor
import com.aether.core.sync.recovery.MessageResender
import com.aether.core.sync.work.SyncWorkScheduler
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class MessagingRuntimeTest {
    private val needs = MutableSharedFlow<List<DeviceAddress>>()
    private val outbox = mockk<OutboxProcessor>(relaxed = true) { every { sessionsNeeded } returns needs }
    private val bootstrapper = mockk<SessionBootstrapper>()
    private val media = mockk<PendingMediaReleaser>()
    private val presence = mockk<PresenceRepository>()
    private val work = mockk<SyncWorkScheduler>()
    private val scheduled = mockk<ScheduledSendScheduler>()
    private val expirations = mockk<ExpirationScheduler>()
    private val live = mockk<LiveLocationRepository>()
    private val profiles = mockk<ProfileSharing>(relaxed = true)
    private val receipts = mockk<ReceiptProcessor>()
    private val resender = mockk<MessageResender>()
    private val sync = mockk<SyncEngine> { every { applied } returns MutableSharedFlow() }
    private val onEstablished = slot<() -> Unit>()
    private val requests = slot<Flow<List<DeviceAddress>>>()

    private fun <T : Any> lazyOf(value: T) = Lazy { value }

    private fun runtime() = MessagingRuntime(
        lazyOf(outbox), lazyOf(bootstrapper), lazyOf(media), lazyOf(presence), lazyOf(work),
        lazyOf(scheduled), lazyOf(expirations), lazyOf(live), lazyOf(profiles), lazyOf(receipts), lazyOf(resender), lazyOf(sync),
    )

    private fun TestScope.stubStarts() {
        every { bootstrapper.start(any(), capture(requests), capture(onEstablished)) } returns Job()
        every { media.start(any()) } returns Job()
        every { presence.start(any()) } returns Job()
        every { profiles.start(any()) } returns Job()
        every { receipts.start(any()) } returns Job()
        every { resender.start(any()) } returns Job()
        every { work.watchOutbox(any()) } returns Job()
        coEvery { scheduled.rearm() } returns Unit
        coEvery { expirations.rearm() } returns Unit
        coEvery { live.resume() } returns Unit
    }

    @Test
    fun `start runs every messaging component the registered session needs`() = runTest {
        stubStarts()
        runtime().start(backgroundScope)
        runCurrent()

        assertSame(needs, requests.captured, "the bootstrapper serves the outbox's session requests")
        verify { media.start(any()) }
        verify { presence.start(any()) }
        verify { receipts.start(any()) }
        verify { resender.start(any()) }
        verify { work.watchOutbox(any()) }
        coVerify { scheduled.rearm() }
        coVerify { expirations.rearm() }
        coVerify { live.resume() }

        onEstablished.captured()
        runCurrent()
        coVerify { outbox.expedite() }
    }

    @Test
    fun `a timer that cannot be re-armed does not keep the others unarmed`() = runTest {
        stubStarts()
        coEvery { scheduled.rearm() } throws IllegalStateException("database is locked")
        runtime().rearmTimers()

        coVerify { expirations.rearm() }
        coVerify { live.resume() }
    }
}
