package com.aether.feature.settings.diagnostics

import com.aether.core.common.diagnostics.AppInfo
import com.aether.core.common.diagnostics.CrashReportStore
import com.aether.core.common.diagnostics.CrashReporter
import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.time.FakeClock
import com.aether.feature.settings.testing.MainDispatcherExtension
import java.io.File
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir

@ExtendWith(MainDispatcherExtension::class)
class DiagnosticsViewModelTest {
    @TempDir
    lateinit var tmp: Path

    private val app = AppInfo("1.0.0", 1, "release", 35, "arm64-v8a")

    private fun store() = CrashReportStore(File(tmp.toFile(), "crash-reports"))

    private fun viewModel(store: CrashReportStore) = DiagnosticsViewModel(store, SingleAetherDispatchers(Dispatchers.Unconfined))

    private fun crash(store: CrashReportStore) =
        CrashReporter(store, app, FakeClock(), previous = null).record("main", IllegalStateException("call +1 415 555 0100"))

    @Test
    fun `opting in persists and reports appear with their exact json`() {
        val store = store()
        val vm = viewModel(store)
        assertTrue(vm.state.value.loaded)
        assertFalse(vm.state.value.optedIn)

        vm.setOptedIn(true)
        assertTrue(store.isOptedIn())
        val report = crash(store)!!
        vm.refresh()

        val item = vm.state.value.reports.single()
        assertEquals(report.id, item.id)
        assertEquals("IllegalStateException", item.exceptionType)
        assertEquals(store.list().single().json, item.json)
        // The random id can hold any digits.
        assertFalse(item.json.replace(item.id, "").contains("555"))

        vm.inspect(item.id)
        assertEquals(item, vm.state.value.inspecting)
        vm.closeInspection()
        assertNull(vm.state.value.inspecting)
    }

    @Test
    fun `deleting the inspected report closes it and opting out wipes the rest`() {
        val store = store().apply { setOptedIn(true) }
        val first = crash(store)!!
        crash(store)
        val vm = viewModel(store)
        assertEquals(2, vm.state.value.reports.size)

        vm.inspect(first.id)
        vm.delete(first.id)
        assertNull(vm.state.value.inspecting)
        assertEquals(1, vm.state.value.reports.size)

        vm.setOptedIn(false)
        assertFalse(vm.state.value.optedIn)
        assertTrue(vm.state.value.reports.isEmpty())
        assertTrue(store.list().isEmpty())
    }
}
