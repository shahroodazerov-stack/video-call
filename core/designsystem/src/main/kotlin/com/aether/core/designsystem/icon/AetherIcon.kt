package com.aether.core.designsystem.icon

import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/**
 * Aether's bespoke rounded-stroke icon set, drawn on a 24-unit grid with 1.75-unit round-capped strokes and a
 * 2-unit safe margin. Each entry is the SVG path data of its strokes, in drawing order (used by the animated
 * stroke-draw of message ticks).
 */
@Suppress("MaxLineLength", "ktlint:standard:max-line-length")
enum class AetherIcon(val paths: ImmutableList<String>) {
    // Message delivery ticks
    TickQueued(
        persistentListOf(
            "M12 4.75a7.25 7.25 0 1 0 0 14.5a7.25 7.25 0 1 0 0-14.5z",
            "M12 8.25v4l2.5 1.75",
        ),
    ),
    TickSent(persistentListOf("M5.5 12.5l4 4l9-9")),
    TickDelivered(persistentListOf("M2.5 12.75l4 4l8.5-8.5", "M11.75 15.75l1 1l8.5-8.5")),
    TickRead(persistentListOf("M2.5 12.75l4 4l8.5-8.5", "M11.75 15.75l1 1l8.5-8.5")),
    TickFailed(
        persistentListOf(
            "M12 4.75a7.25 7.25 0 1 0 0 14.5a7.25 7.25 0 1 0 0-14.5z",
            "M12 8.5v4",
            "M12 15.5v0.01",
        ),
    ),

    // Security
    LockShield(
        persistentListOf(
            "M12 3.25l6.75 2.5v5.5c0 4.25-2.85 7.6-6.75 9.5c-3.9-1.9-6.75-5.25-6.75-9.5v-5.5z",
            "M9.5 11.75h5a0.75 0.75 0 0 1 0.75 0.75v3a0.75 0.75 0 0 1-0.75 0.75h-5a0.75 0.75 0 0 1-0.75-0.75v-3a0.75 0.75 0 0 1 0.75-0.75z",
            "M10.25 11.75v-1.5a1.75 1.75 0 0 1 3.5 0v1.5",
        ),
    ),

    // Network badges
    Network2G(
        persistentListOf(
            "M4.75 6.25h14.5a2 2 0 0 1 2 2v7.5a2 2 0 0 1-2 2h-14.5a2 2 0 0 1-2-2v-7.5a2 2 0 0 1 2-2z",
            "M6.5 10.25a1.75 1.6 0 0 1 3.5 0c0 1.5-3.5 2.4-3.5 4h3.5",
            "M17.75 10.1a2.35 2.35 0 1 0 0.35 2.4h-1.85",
        ),
    ),
    Network3G(
        persistentListOf(
            "M4.75 6.25h14.5a2 2 0 0 1 2 2v7.5a2 2 0 0 1-2 2h-14.5a2 2 0 0 1-2-2v-7.5a2 2 0 0 1 2-2z",
            "M6.5 9.5h3.25l-1.75 1.9a1.45 1.4 0 1 1-1.5 2.35",
            "M17.75 10.1a2.35 2.35 0 1 0 0.35 2.4h-1.85",
        ),
    ),
    Network4G(
        persistentListOf(
            "M4.75 6.25h14.5a2 2 0 0 1 2 2v7.5a2 2 0 0 1-2 2h-14.5a2 2 0 0 1-2-2v-7.5a2 2 0 0 1 2-2z",
            "M9.25 14.75v-5.25l-3 3.6h4.25",
            "M17.75 10.1a2.35 2.35 0 1 0 0.35 2.4h-1.85",
        ),
    ),
    Wifi(
        persistentListOf(
            "M2.75 9.25a13 13 0 0 1 18.5 0",
            "M5.75 12.5a8.75 8.75 0 0 1 12.5 0",
            "M8.75 15.75a4.5 4.5 0 0 1 6.5 0",
            "M12 19.25v0.01",
        ),
    ),

    // Call controls
    CallAccept(
        persistentListOf(
            "M6.5 3.75h2.25l1.5 4l-2 1.25a11 11 0 0 0 6.75 6.75l1.25-2l4 1.5v2.25a2 2 0 0 1-2 2a15.5 15.5 0 0 1-13.75-13.75a2 2 0 0 1 2-2z",
        ),
    ),
    CallDecline(
        persistentListOf(
            "M3.5 14.25c4.75-4.25 12.25-4.25 17 0l-0.25 2.5l-3.5 0.5l-0.75-2.5a9 9 0 0 0-6 0l-0.75 2.5l-3.5-0.5z",
        ),
    ),
    Mic(
        persistentListOf(
            "M12 3.75a2.75 2.75 0 0 1 2.75 2.75v5a2.75 2.75 0 0 1-5.5 0v-5a2.75 2.75 0 0 1 2.75-2.75z",
            "M6.25 11a5.75 5.75 0 0 0 11.5 0",
            "M12 16.75v3.5",
        ),
    ),
    MicOff(
        persistentListOf(
            "M12 3.75a2.75 2.75 0 0 1 2.75 2.75v5a2.75 2.75 0 0 1-5.5 0v-5a2.75 2.75 0 0 1 2.75-2.75z",
            "M6.25 11a5.75 5.75 0 0 0 11.5 0",
            "M12 16.75v3.5",
            "M4.25 4.25l15.5 15.5",
        ),
    ),
    Speaker(
        persistentListOf(
            "M4.75 9.25h3l4.5-3.75v13l-4.5-3.75h-3a1 1 0 0 1-1-1v-3.5a1 1 0 0 1 1-1z",
            "M15.5 9.5a3.5 3.5 0 0 1 0 5",
            "M18 7a7 7 0 0 1 0 10",
        ),
    ),
    VideoOn(
        persistentListOf(
            "M4.75 6.75h8.5a2 2 0 0 1 2 2v6.5a2 2 0 0 1-2 2h-8.5a2 2 0 0 1-2-2v-6.5a2 2 0 0 1 2-2z",
            "M15.25 10.5l5-2.75v8.5l-5-2.75",
        ),
    ),
    VideoOff(
        persistentListOf(
            "M4.75 6.75h8.5a2 2 0 0 1 2 2v6.5a2 2 0 0 1-2 2h-8.5a2 2 0 0 1-2-2v-6.5a2 2 0 0 1 2-2z",
            "M15.25 10.5l5-2.75v8.5l-5-2.75",
            "M3.25 3.25l17.5 17.5",
        ),
    ),
    FlipCamera(
        persistentListOf(
            "M4.75 12a7.25 7.25 0 0 1 12.6-4.9",
            "M17.75 4.5v2.85h-2.85",
            "M19.25 12a7.25 7.25 0 0 1-12.6 4.9",
            "M6.25 19.5v-2.85h2.85",
        ),
    ),
    ScreenShare(
        persistentListOf(
            "M3.75 5.25h16.5a1 1 0 0 1 1 1v10a1 1 0 0 1-1 1h-16.5a1 1 0 0 1-1-1v-10a1 1 0 0 1 1-1z",
            "M9 20.75h6",
            "M12 14v-5.5",
            "M9.75 10.5l2.25-2.25l2.25 2.25",
        ),
    ),

    // Media studio tools
    Flash(persistentListOf("M13 3.5l-7.25 9.75h5.5l-0.75 7.25l7.75-10h-5.75z")),
    FlashOff(persistentListOf("M13 3.5l-7.25 9.75h5.5l-0.75 7.25l7.75-10h-5.75z", "M4 4l16 16")),
    Crop(persistentListOf("M6.75 3v13.25a1 1 0 0 0 1 1h13.25", "M3 6.75h13.25a1 1 0 0 1 1 1v13.25")),
    Rotate(persistentListOf("M5.25 12a6.75 6.75 0 1 0 2-4.8", "M4.75 3.75v3.75h3.75")),
    Draw(persistentListOf("M14.75 5.25l4 4l-10.5 10.5h-4v-4z", "M12.75 7.25l4 4")),
    Text(persistentListOf("M5.25 7v-1.75h13.5v1.75", "M12 5.25v13.5", "M9.75 18.75h4.5")),
    Sticker(
        persistentListOf(
            "M19.25 12.75v-6a2 2 0 0 0-2-2h-10.5a2 2 0 0 0-2 2v10.5a2 2 0 0 0 2 2h6z",
            "M13.25 19.25v-4.5a2 2 0 0 1 2-2h4",
            "M9.25 9.5v0.01",
            "M14.75 9.5v0.01",
        ),
    ),
    Filter(
        persistentListOf(
            "M12 3.75a4.25 4.25 0 1 0 0 8.5a4.25 4.25 0 1 0 0-8.5z",
            "M8.25 10.5a4.25 4.25 0 1 0 0 8.5a4.25 4.25 0 1 0 0-8.5z",
            "M15.75 10.5a4.25 4.25 0 1 0 0 8.5a4.25 4.25 0 1 0 0-8.5z",
        ),
    ),
    Adjust(
        persistentListOf(
            "M12 8.25a3.75 3.75 0 1 0 0 7.5a3.75 3.75 0 1 0 0-7.5z",
            "M12 3v1.75",
            "M12 19.25v1.75",
            "M3 12h1.75",
            "M19.25 12h1.75",
            "M5.65 5.65l1.25 1.25",
            "M17.1 17.1l1.25 1.25",
            "M5.65 18.35l1.25-1.25",
            "M17.1 6.9l1.25-1.25",
        ),
    ),
    Undo(persistentListOf("M9 8.25h6.5a4.75 4.75 0 0 1 0 9.5h-8", "M11.5 5.25l-3 3l3 3")),

    // Navigation
    Chats(
        persistentListOf(
            "M12 4.25c4.55 0 8.25 3.15 8.25 7.05s-3.7 7.05-8.25 7.05c-1.05 0-2.05-0.15-2.95-0.45l-4.3 1.85l1.1-3.55c-1.3-1.25-2.1-2.95-2.1-4.9c0-3.9 3.7-7.05 8.25-7.05z",
        ),
    ),
    Stories(
        persistentListOf(
            "M12 3.75a8.25 8.25 0 0 1 8.25 8.25",
            "M20.25 12a8.25 8.25 0 0 1-8.25 8.25",
            "M12 20.25a8.25 8.25 0 0 1-7.15-4.1",
            "M3.75 12a8.25 8.25 0 0 1 4.1-7.15",
            "M12 9a3 3 0 1 0 0 6a3 3 0 1 0 0-6z",
        ),
    ),
    Calls(
        persistentListOf(
            "M6.5 3.75h2.25l1.5 4l-2 1.25a11 11 0 0 0 6.75 6.75l1.25-2l4 1.5v2.25a2 2 0 0 1-2 2a15.5 15.5 0 0 1-13.75-13.75a2 2 0 0 1 2-2z",
        ),
    ),
    Communities(
        persistentListOf(
            "M9 11.25a3 3 0 1 0 0-6a3 3 0 1 0 0 6z",
            "M3.75 19.25a5.25 5.25 0 0 1 10.5 0",
            "M16 11.25a2.5 2.5 0 1 0 0-5",
            "M17.25 14.25a4.5 4.5 0 0 1 3 5",
        ),
    ),

    // Message actions & transport
    Reply(persistentListOf("M9.75 6.75l-5 5l5 5", "M4.75 11.75h9.5a5 5 0 0 1 5 5v1.5")),
    Forward(persistentListOf("M14.25 6.75l5 5l-5 5", "M19.25 11.75h-9.5a5 5 0 0 0-5 5v1.5")),
    Copy(
        persistentListOf(
            "M8.75 8.75h9.5a1 1 0 0 1 1 1v9.5a1 1 0 0 1-1 1h-9.5a1 1 0 0 1-1-1v-9.5a1 1 0 0 1 1-1z",
            "M15.25 8.75v-3a1 1 0 0 0-1-1h-9.5a1 1 0 0 0-1 1v9.5a1 1 0 0 0 1 1h3",
        ),
    ),
    Delete(
        persistentListOf(
            "M4.75 7.25h14.5",
            "M9.75 7.25v-2.5h4.5v2.5",
            "M6.75 7.25l0.75 12a1 1 0 0 0 1 1h7a1 1 0 0 0 1-1l0.75-12",
        ),
    ),
    Pin(
        persistentListOf(
            "M14.5 4.25l5.25 5.25l-3 1.5l-3.25 3.25l-0.5 3.5l-7-7l3.5-0.5l3.25-3.25z",
            "M8.25 15.75l-4 4",
        ),
    ),
    Star(persistentListOf("M12 4l2.45 4.95l5.45 0.8l-3.95 3.85l0.95 5.45l-4.9-2.6l-4.9 2.6l0.95-5.45l-3.95-3.85l5.45-0.8z")),
    Play(persistentListOf("M8 5.75v12.5l10-6.25z")),
    Pause(persistentListOf("M8.75 5.75v12.5", "M15.25 5.75v12.5")),
    Close(persistentListOf("M6.25 6.25l11.5 11.5", "M17.75 6.25l-11.5 11.5")),
    More(persistentListOf("M6 12v0.01", "M12 12v0.01", "M18 12v0.01")),
    Offline(
        persistentListOf(
            "M2.75 9.25a13 13 0 0 1 4.6-3",
            "M12 5.25a13 13 0 0 1 9.25 4",
            "M8.75 15.75a4.5 4.5 0 0 1 6.5 0",
            "M12 19.25v0.01",
            "M3.75 3.75l16.5 16.5",
        ),
    ),
}
