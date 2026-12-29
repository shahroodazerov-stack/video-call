package com.aether.app.startup

import android.app.Application
import android.content.ComponentCallbacks2
import androidx.test.core.app.ApplicationProvider
import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.memory.MemoryTrimLevel
import com.aether.core.common.memory.MemoryTrimRegistry
import com.aether.core.common.memory.MemoryTrimmable
import com.aether.core.database.AetherDatabase
import com.aether.core.database.prefs.EcoMode
import com.aether.core.database.prefs.StealthPreferences
import com.aether.core.network.relay.AppVisibility
import dagger.Lazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class MemoryTrimCoordinatorTest {
    private val context: Application = ApplicationProvider.getApplicationContext()

    private class FakeVisibility(initial: Boolean) : AppVisibility {
        val state = MutableStateFlow(initial)
        override val foreground: StateFlow<Boolean> = state
    }

    @After
    fun tearDown() = MemoryTrimRegistry.clearForTests()

    @Test
    @Suppress("DEPRECATION")
    fun mapsAndroidTrimLevelsAcrossThresholds() {
        assertNull(MemoryTrimCoordinator.mapAndroidLevel(0))
        assertEquals(
            MemoryTrimLevel.MODERATE,
            MemoryTrimCoordinator.mapAndroidLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE),
        )
        assertEquals(
            MemoryTrimLevel.UI_HIDDEN,
            MemoryTrimCoordinator.mapAndroidLevel(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN),
        )
        assertEquals(
            MemoryTrimLevel.UI_HIDDEN,
            MemoryTrimCoordinator.mapAndroidLevel(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND),
        )
        assertEquals(
            MemoryTrimLevel.CRITICAL,
            MemoryTrimCoordinator.mapAndroidLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW),
        )
        assertEquals(
            MemoryTrimLevel.CRITICAL,
            MemoryTrimCoordinator.mapAndroidLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL),
        )
        assertEquals(
            MemoryTrimLevel.CRITICAL,
            MemoryTrimCoordinator.mapAndroidLevel(ComponentCallbacks2.TRIM_MEMORY_COMPLETE),
        )
    }

    @Test
    fun trimDispatchesToRegistryWithoutForcingLazyDatabaseInit() = runTest {
        var dbInitializedByTrim = false
        val failingLazyDb = Lazy<AetherDatabase> {
            dbInitializedByTrim = true
            error("database must not be eagerly created during trim")
        }
        val visibility = FakeVisibility(initial = true)
        val coordinator = MemoryTrimCoordinator(
            context = context,
            database = failingLazyDb,
            visibility = visibility,
            dispatchers = SingleAetherDispatchers(Dispatchers.Unconfined),
        )
        val received = mutableListOf<MemoryTrimLevel>()
        val listener = MemoryTrimmable { received += it }
        MemoryTrimRegistry.register(listener)

        coordinator.installProcessLifecycleObserver(backgroundScope)
        visibility.state.value = false
        coordinator.onAndroidTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, this)
        coordinator.onLowMemory(this)

        assertFalse(dbInitializedByTrim)
        assertEquals(listOf(MemoryTrimLevel.UI_HIDDEN, MemoryTrimLevel.UI_HIDDEN, MemoryTrimLevel.CRITICAL), received)
    }

    @Test
    fun resolvesEcoModeAcrossPreferencesAndStealthState() {
        val defaultPrefs = StealthPreferences()
        assertFalse(MemoryTrimCoordinator.resolveEcoActive(context, defaultPrefs))
        assertTrue(MemoryTrimCoordinator.resolveEcoActive(context, defaultPrefs.copy(stealthEnabled = true)))
        assertTrue(MemoryTrimCoordinator.resolveEcoActive(context, defaultPrefs.copy(iranBlackoutMode = true)))
        assertTrue(MemoryTrimCoordinator.resolveEcoActive(context, defaultPrefs.copy(ecoMode = EcoMode.ON)))
        assertFalse(
            MemoryTrimCoordinator.resolveEcoActive(
                context,
                defaultPrefs.copy(ecoMode = EcoMode.OFF, stealthEnabled = true, iranBlackoutMode = true),
            ),
        )
    }
}
