package com.aether.feature.calls.history

import androidx.paging.testing.asSnapshot
import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.time.FakeClock
import com.aether.core.database.entity.CallLogEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.CallDirection
import com.aether.core.database.model.CallOutcome
import com.aether.core.database.model.CallType
import com.aether.core.database.relation.CallLogWithPeer
import com.aether.core.webrtc.history.CallQualityGrade
import com.aether.core.webrtc.session.CallPhase
import com.aether.feature.calls.testing.FakeHistorySource
import com.aether.feature.calls.testing.FakeOneToOneEngine
import com.aether.feature.calls.testing.MainDispatcherExtension
import com.aether.feature.calls.testing.callState
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension

@OptIn(ExperimentalCoroutinesApi::class)
class CallHistoryViewModelTest {
    @JvmField
    @RegisterExtension
    val main = MainDispatcherExtension()

    private val now = 1_700_000_000_000L
    private val utc = ZoneId.of("UTC")
    private val lanes get() = SingleAetherDispatchers(main.dispatcher)

    @Test
    fun rowsCarryOutcomeDurationAndQuality() {
        val answered = log("01HX0000000000000000000001", CallOutcome.ANSWERED, connectedFor = 125, mos = 4.2f)
        val row = CallHistoryViewModel.row(CallLogWithPeer(answered, user("Alex")), now, utc, Locale.US)
        assertEquals("Alex", row.name)
        assertEquals("2:05", row.duration)
        assertEquals(CallQualityGrade.EXCELLENT, row.quality)
        assertTrue(row.canCallBack)
        assertFalse(row.missed)

        val missedLog = CallLogWithPeer(log("01HX0000000000000000000002", CallOutcome.MISSED), null)
        val missed = CallHistoryViewModel.row(missedLog, now, utc, Locale.US)
        assertTrue(missed.missed)
        assertNull(missed.duration)
        assertNull(missed.name)

        val group = log("01HX0000000000000000000003", CallOutcome.ANSWERED, type = CallType.GROUP_VIDEO, peer = null)
        val groupRow = CallHistoryViewModel.row(CallLogWithPeer(group, null), now, utc, Locale.US)
        assertTrue(groupRow.group)
        assertTrue(groupRow.video)
        assertFalse(groupRow.canCallBack)
    }

    @Test
    fun todayShowsTheTimeOtherDaysTheDate() {
        val today = CallHistoryViewModel.timeLabel(now - 60_000, now, utc, Locale.US)
        val earlier = CallHistoryViewModel.timeLabel(now - 3 * 86_400_000L, now, utc, Locale.US)
        assertEquals("10:12\u202fPM", today.replace(' ', '\u202f'))
        assertTrue(earlier.startsWith("Nov 11, 2023"), earlier)
    }

    @Test
    fun openingTheTabClearsTheMissedBadgeAndFiltersPage() = runTest(main.dispatcher) {
        val rows = listOf(
            CallLogWithPeer(log("01HX0000000000000000000001", CallOutcome.ANSWERED), user("Alex")),
            CallLogWithPeer(log("01HX0000000000000000000002", CallOutcome.MISSED), user("Bea")),
        )
        val source = FakeHistorySource(rows, unread = 1)
        val vm = CallHistoryViewModel(source, FakeOneToOneEngine(), FakeClock(now), lanes)
        backgroundScope.launch { vm.unreadMissed.collect {} }
        advanceUntilIdle()
        assertEquals(1, source.markedRead)
        assertEquals(0, vm.unreadMissed.value)
        assertEquals(2, vm.calls.asSnapshot().size)
        vm.setFilter(HistoryFilter.MISSED)
        advanceUntilIdle()
        assertEquals(listOf(CallOutcome.MISSED), vm.calls.asSnapshot().map { it.outcome })
    }

    @Test
    fun callBackStartsTheCallAndOpensIt() = runTest(main.dispatcher) {
        val engine = FakeOneToOneEngine()
        val entry = log("01HX0000000000000000000001", CallOutcome.MISSED)
        val source = FakeHistorySource(listOf(CallLogWithPeer(entry, user("Alex"))))
        source.onCallBack = { engine.state.value = callState(CallPhase.CALLING) }
        val vm = CallHistoryViewModel(source, engine, FakeClock(now), lanes)
        val row = CallHistoryViewModel.row(CallLogWithPeer(entry, user("Alex")), now, utc, Locale.US)
        vm.callBack(row)
        runCurrent()
        assertEquals("c0ffee", vm.openCallEvents.first())
        assertEquals(listOf(entry), source.calledBack)
    }

    @Test
    fun bannerFollowsTheOngoingCall() = runTest(main.dispatcher) {
        val engine = FakeOneToOneEngine()
        val vm = CallHistoryViewModel(FakeHistorySource(emptyList()), engine, FakeClock(now + 61_000), lanes)
        backgroundScope.launch { vm.banner.collect {} }
        runCurrent()
        assertNull(vm.banner.value)
        engine.state.value = callState(connectedAt = now)
        runCurrent()
        assertEquals("1:01", vm.banner.value?.status)
    }

    private fun user(name: String) =
        UserEntity(id = "01HX00000000000000000000AA", displayName = name, createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH)

    private fun log(
        id: String,
        outcome: CallOutcome,
        connectedFor: Long = 0,
        mos: Float? = null,
        type: CallType = CallType.VOICE,
        peer: String? = "0102030405060708090a0b0c0d0e0f10",
    ): CallLogEntity {
        val started = Instant.ofEpochMilli(now - 60_000)
        return CallLogEntity(
            id = Ulid.parse(id),
            callId = id,
            peerUserId = peer,
            direction = CallDirection.INCOMING,
            type = type,
            outcome = outcome,
            startedAt = started,
            connectedAt = if (connectedFor > 0) started else null,
            endedAt = started.plusSeconds(connectedFor),
            qualityScore = mos,
        )
    }
}
