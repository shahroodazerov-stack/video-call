package com.aether.core.webrtc.media

/** Which of the device's cameras a call uses; the first one of a side is its main lens. */
internal object CameraChoice {
    /** The main camera on the wanted side, or any camera when that side has none. */
    fun pick(names: List<String>, front: Boolean, isFront: (String) -> Boolean): String? =
        names.firstOrNull { isFront(it) == front } ?: names.firstOrNull()

    /** The main camera on the other side; `null` when there is nothing to flip to. */
    fun opposite(names: List<String>, front: Boolean, isFront: (String) -> Boolean): String? =
        names.firstOrNull { isFront(it) != front }
}
