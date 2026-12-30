package com.aether.core.designsystem.theme

/** The five first-class handcrafted Aether ceramic and gemstone palettes. */
enum class AetherPalette(val isDark: Boolean) {
    /** Default dark: smoked volcanic basalt ceramic with Nishapur turquoise crystal and brushed champagne gold. */
    ObsidianVelvet(isDark = true),

    /** Battery-saver dark: true-black OLED canvas with obsidian ceramic slabs and platinum-gold specular rims. */
    AmoledPitch(isDark = true),

    /** Default light: warm alabaster canvas, sculpted white porcelain slabs, and soft frosted turquoise crystal. */
    PorcelainStudio(isDark = false),

    /** Deep Persian pine canvas with carved jade ceramic, antique brass highlights, and emerald-turquoise crystal. */
    BotanicalDusk(isDark = true),

    /** Warm limestone canvas with carved sandstone slabs, burnished copper-gold rims, and terracotta crystal. */
    SolarWarmth(isDark = false),
}
