package com.aether.core.common.memory

import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Severity levels for in-process memory trimming, decoupled from Android's `ComponentCallbacks2`
 * constants so `:core:*` JVM modules can register trim hooks without Android framework coupling.
 */
enum class MemoryTrimLevel {
    /** App UI moved to background (e.g. `TRIM_MEMORY_UI_HIDDEN` or `ProcessLifecycleOwner.ON_STOP`). */
    UI_HIDDEN,

    /** System memory pressure (`TRIM_MEMORY_RUNNING_MODERATE` / `TRIM_MEMORY_BACKGROUND`). */
    MODERATE,

    /** Severe memory pressure (`TRIM_MEMORY_RUNNING_LOW` / `CRITICAL` / `onLowMemory`). */
    CRITICAL,
}

/** Implemented by caches, native decoders, and pools that can shed memory on demand. */
fun interface MemoryTrimmable {
    fun onTrimMemory(level: MemoryTrimLevel)

    /** Optional hook invoked when process-wide Eco memory budget toggles while this participant is alive. */
    fun onEcoModeChanged(eco: Boolean) {}
}

/**
 * Process-wide registry of instantiated caches and native pools.
 *
 * Subsystems register themselves lazily when first constructed (using weak references so temporary
 * or test instances never leak). Dispatching [trim] only touches objects that are already alive,
 * avoiding accidental eager Hilt/native initialization during a memory-trim callback.
 */
object MemoryTrimRegistry {
    private val listeners = CopyOnWriteArrayList<WeakReference<MemoryTrimmable>>()

    @Volatile
    private var ecoModeEnabled: Boolean = false

    fun isEcoMode(): Boolean = ecoModeEnabled

    /** Updates the process-wide Eco budget flag and notifies all live registered participants. */
    fun setEcoMode(eco: Boolean): Int {
        ecoModeEnabled = eco
        var invoked = 0
        val stale = ArrayList<WeakReference<MemoryTrimmable>>()
        for (ref in listeners) {
            val target = ref.get()
            if (target == null) {
                stale.add(ref)
            } else {
                runCatching { target.onEcoModeChanged(eco) }
                invoked++
            }
        }
        if (stale.isNotEmpty()) {
            listeners.removeAll(stale.toSet())
        }
        return invoked
    }

    fun register(trimmable: MemoryTrimmable) {
        pruneAndCheckDuplicate(trimmable)?.let { return }
        listeners.add(WeakReference(trimmable))
    }

    fun unregister(trimmable: MemoryTrimmable) {
        listeners.removeIf { ref ->
            val target = ref.get()
            target == null || target === trimmable
        }
    }

    /** Notifies every live registered participant and returns the number invoked. */
    fun trim(level: MemoryTrimLevel): Int {
        var invoked = 0
        val stale = ArrayList<WeakReference<MemoryTrimmable>>()
        for (ref in listeners) {
            val target = ref.get()
            if (target == null) {
                stale.add(ref)
            } else {
                runCatching { target.onTrimMemory(level) }
                invoked++
            }
        }
        if (stale.isNotEmpty()) {
            listeners.removeAll(stale.toSet())
        }
        return invoked
    }

    fun registeredCount(): Int {
        listeners.removeIf { it.get() == null }
        return listeners.size
    }

    fun clearForTests() {
        listeners.clear()
        ecoModeEnabled = false
    }

    private fun pruneAndCheckDuplicate(candidate: MemoryTrimmable): WeakReference<MemoryTrimmable>? {
        var existing: WeakReference<MemoryTrimmable>? = null
        val stale = ArrayList<WeakReference<MemoryTrimmable>>()
        for (ref in listeners) {
            val target = ref.get()
            when {
                target == null -> stale.add(ref)
                target === candidate -> existing = ref
            }
        }
        if (stale.isNotEmpty()) {
            listeners.removeAll(stale.toSet())
        }
        return existing
    }
}
