package com.aether.feature.calls.group

import com.aether.core.common.time.FakeClock
import com.aether.core.webrtc.group.FloatingReaction
import com.aether.core.webrtc.group.GroupCallPhase
import com.aether.core.webrtc.group.layout.GroupLayoutMode
import com.aether.core.webrtc.session.ScreenShareProblem
import com.aether.feature.calls.engine.CallTarget
import com.aether.feature.calls.testing.FakeAudioFeatures
import com.aether.feature.calls.testing.FakeGroupEngine
import com.aether.feature.calls.testing.FakeHeadphones
import com.aether.feature.calls.testing.MainDispatcherExtension
import com.aether.feature.calls.testing.groupState
import com.aether.feature.calls.testing.member
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension

@OptIn(ExperimentalCoroutinesApi::class)
class GroupCallViewModelTest {
    @JvmField
    @RegisterExtension
    val main = MainDispatcherExtension()

    private val engine = FakeGroupEngine()
    private val headphones = FakeHeadphones()
    private val target = CallTarget.Group(ByteArray(16) { 7 }, "Design crew", "Me")

    private fun TestScope.viewModel(): GroupCallViewModel {
        val vm = GroupCallViewModel(engine, FakeAudioFeatures(), headphones, FakeClock())
        backgroundScope.launch { vm.state.collect {} }
        backgroundScope.launch { vm.finished.collect {} }
        vm.onSurfaceSize(1_000, 2_000, 200)
        runCurrent()
        return vm
    }

    private fun members(count: Int) = Array(count) { member(('a' + it).toString(), local = it == 0, order = it) }

    @Test
    fun fourMembersFillATwoByTwoGridAndSubscribeOnlyVisibleTiles() = runTest(main.dispatcher) {
        engine.stateFlow.value = groupState(*members(4))
        val vm = viewModel()
        val model = vm.state.value
        assertEquals(GroupLayoutMode.GRID, model.mode)
        assertEquals(4, model.tiles.size)
        assertEquals(2, model.tiles.map { it.y }.toSet().size)
        assertTrue(model.tiles.all { it.width == 496 })
        assertEquals(listOf("a", "b", "c", "d").toSet(), engine.visible.last().map { it.participantId }.toSet())
    }

    @Test
    fun spotlightPutsOneMemberOnStageAndTheRestInTheFilmstrip() = runTest(main.dispatcher) {
        engine.stateFlow.value = groupState(*members(4))
        val vm = viewModel()
        vm.setMode(GroupLayoutMode.SPOTLIGHT)
        runCurrent()
        val model = vm.state.value
        assertEquals(1, model.tiles.size)
        assertEquals(3, model.filmstrip.size)
        assertEquals(1_000, model.tiles.single().width)
        assertEquals(200, engine.visible.last().last().widthPx)
    }

    @Test
    fun aRemoteScreenShareTakesTheSpotlight() = runTest(main.dispatcher) {
        engine.stateFlow.value = groupState(member("a", local = true), member("b"), member("c", name = "Cleo", screen = true))
        val vm = viewModel()
        val model = vm.state.value
        assertEquals(GroupLayoutMode.SPOTLIGHT, model.mode)
        assertTrue(model.tiles.single().screenShare)
        assertEquals("c", model.tiles.single().id)
        assertEquals("Cleo", model.presenter)
    }

    @Test
    fun aSharedScreenIsDrawnAgainWhenItsPictureArrives() = runTest(main.dispatcher) {
        val cleo = member("c", name = "Cleo", screen = true)
        engine.stateFlow.value = groupState(member("a", local = true), cleo)
        val vm = viewModel()
        assertEquals(false, vm.state.value.tiles.single().videoReady)
        engine.stateFlow.value = groupState(member("a", local = true), cleo.copy(screenReady = true))
            .copy(screenShareProblem = ScreenShareProblem.WEAK_NETWORK)
        runCurrent()
        assertTrue(vm.state.value.tiles.single().videoReady)
        assertEquals(ScreenShareProblem.WEAK_NETWORK, vm.state.value.screenShareProblem)
    }

    @Test
    fun moreThanEightMembersArePaged() = runTest(main.dispatcher) {
        engine.stateFlow.value = groupState(*members(10))
        val vm = viewModel()
        assertEquals(2, vm.state.value.pageCount)
        assertEquals(8, vm.state.value.tiles.size)
        vm.showPage(1)
        runCurrent()
        assertEquals(1, vm.state.value.page)
        assertEquals(2, vm.state.value.tiles.size)
    }

    @Test
    fun pinnedMemberLeadsTheLayout() = runTest(main.dispatcher) {
        engine.stateFlow.value = groupState(*members(4))
        val vm = viewModel()
        vm.togglePin("d")
        runCurrent()
        assertEquals("d", vm.state.value.tiles.first().id)
        assertTrue(vm.state.value.tiles.first().pinned)
        vm.togglePin("d")
        runCurrent()
        assertFalse(vm.state.value.tiles.any { it.pinned })
    }

    @Test
    fun spatialAudioIsOfferedOnlyOnHeadphonesAndTurnsOffWhenTheyDisconnect() = runTest(main.dispatcher) {
        engine.stateFlow.value = groupState(*members(3))
        val vm = viewModel()
        assertFalse(vm.state.value.spatialAvailable)
        vm.toggleSpatial()
        assertFalse(engine.calls.contains("spatial:true"))
        headphones.connected.value = true
        runCurrent()
        assertTrue(vm.state.value.spatialAvailable)
        vm.toggleSpatial()
        runCurrent()
        assertTrue(vm.state.value.spatialAudio)
        headphones.connected.value = false
        runCurrent()
        assertFalse(vm.state.value.spatialAudio)
        assertEquals("spatial:false", engine.calls.last())
    }

    @Test
    fun joinsOnceAndFinishesWhenTheRoomEnds() = runTest(main.dispatcher) {
        val vm = viewModel()
        vm.join(target, video = true)
        vm.join(target, video = true)
        assertEquals(1, engine.calls.count { it.startsWith("join:") })
        assertTrue(engine.calls.single { it.startsWith("join:") }.endsWith(":Me:true"))
        engine.stateFlow.value = groupState(*members(2))
        runCurrent()
        assertEquals("Design crew", vm.state.value.title)
        assertFalse(vm.finished.value)
        engine.stateFlow.value = groupState(*members(2), phase = GroupCallPhase.ENDED)
        runCurrent()
        assertTrue(vm.finished.value)
    }

    @Test
    fun aRoomThatCannotBeJoinedSaysSoBeforeTheScreenCloses() = runTest(main.dispatcher) {
        engine.stateFlow.value = groupState(phase = GroupCallPhase.ENDED)
        val vm = viewModel()
        assertEquals(GroupCallPhase.CONNECTING, vm.state.value.phase, "the call before is not shown")
        engine.stateFlow.value = groupState(phase = GroupCallPhase.CONNECTING)
        vm.join(target, video = false)
        runCurrent()
        engine.stateFlow.value = groupState(phase = GroupCallPhase.ENDED).copy(error = "no room")
        runCurrent()
        assertTrue(vm.state.value.failed)
        assertFalse(vm.finished.value)
        advanceTimeBy(2_001)
        assertTrue(vm.finished.value)
    }

    @Test
    fun reactionsCarryTheSenderNameAndHandStateIsMirrored() = runTest(main.dispatcher) {
        engine.stateFlow.value = groupState(member("a", local = true), member("b", name = "Bea"))
        val vm = viewModel()
        engine.reactionsFlow.value = persistentListOf(FloatingReaction(1, "b", "🎉", 0))
        vm.toggleHand()
        runCurrent()
        assertEquals("Bea", vm.state.value.reactions.single().name)
        assertTrue(vm.state.value.handRaised)
        vm.toggleMic()
        assertEquals("mic:false", engine.calls.last())
    }
}
