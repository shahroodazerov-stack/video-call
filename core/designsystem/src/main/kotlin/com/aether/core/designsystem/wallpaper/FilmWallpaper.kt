package com.aether.core.designsystem.wallpaper

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Chat wallpapers. Five are macro views of one soap film at different thicknesses, which is all that separates a
 * bronze one from a violet one. [Raft] is a sheet of small bubbles you can pop. Serial names and [key]s are the ones
 * already stored on phones.
 */
@Serializable
enum class FilmWallpaper(
    /** What per-chat overrides store; never change one. */
    val key: String,
    /** Film thickness in micrometres, or 0 for wallpapers without a film. */
    val thickness: Float,
    val seed: Float,
) {
    /** Just the canvas of the palette. */
    @SerialName("PaletteDefault")
    Plain("PaletteDefault", 0f, 0f),
    Aurora("Aurora", 0.62f, 2.4f),
    Lagoon("Lagoon", 0.33f, 5.1f),
    Ember("Ember", 0.20f, 1.2f),
    Orchid("Orchid", 0.27f, 7.7f),
    Nocturne("Nocturne", 0.46f, 3.6f),
    Raft("Raft", 0f, 0f),
}
