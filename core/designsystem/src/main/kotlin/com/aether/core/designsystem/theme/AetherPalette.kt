package com.aether.core.designsystem.theme

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The five rooms the app can be lit in. Each names a canvas, the material of your own messages and the thickness of
 * the soap film, which decides the colours every bubble shows. Serial names are the ones already stored on phones.
 */
@Serializable
enum class AetherPalette(
    val isDark: Boolean,
    /** What per-chat overrides store; never change one. */
    val key: String,
) {
    /** Default dark: a black studio, smoked glass and mother-of-pearl. */
    @SerialName("ObsidianVelvet")
    Night(isDark = true, key = "ObsidianVelvet"),

    /** Night on a pixel-off canvas for OLED screens. */
    @SerialName("AmoledPitch")
    Black(isDark = true, key = "AmoledPitch"),

    /** Default light: a white studio, pearl and black lacquer. */
    @SerialName("PorcelainStudio")
    Day(isDark = false, key = "PorcelainStudio"),

    /** Dark olive with pistachio-green messages. */
    @SerialName("BotanicalDusk")
    Pistachio(isDark = true, key = "BotanicalDusk"),

    /** Cream pith with messages like pomegranate seeds: red gel that light passes through. */
    @SerialName("SolarWarmth")
    Pomegranate(isDark = false, key = "SolarWarmth"),
}
