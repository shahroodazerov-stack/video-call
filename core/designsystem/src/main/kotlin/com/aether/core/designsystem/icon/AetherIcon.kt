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
    Redo(persistentListOf("M15 8.25h-6.5a4.75 4.75 0 0 0 0 9.5h8", "M12.5 5.25l3 3l-3 3")),
    Expand(persistentListOf("M13.75 5h5.25v5.25", "M19 5l-5.75 5.75", "M10.25 19h-5.25v-5.25", "M5 19l5.75 -5.75")),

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

    // Everyday controls
    Back(persistentListOf("M14.75 5.5l-6.5 6.5l6.5 6.5")),
    Next(persistentListOf("M9.25 5.5l6.5 6.5l-6.5 6.5")),
    Down(persistentListOf("M5.5 9l6.5 6.5l6.5-6.5")),
    Add(
        persistentListOf(
            "M12 5v14",
            "M5 12h14",
        ),
    ),
    Check(persistentListOf("M5.5 12.5l4.25 4.25l9-9.5")),
    CheckRing(
        persistentListOf(
            "M12 3.75a8.25 8.25 0 1 0 0 16.5a8.25 8.25 0 1 0 0-16.5z",
            "M8.25 12.25l2.65 2.65l4.85-5.15",
        ),
    ),
    Ring(persistentListOf("M12 3.75a8.25 8.25 0 1 0 0 16.5a8.25 8.25 0 1 0 0-16.5z")),
    Search(
        persistentListOf(
            "M11 4.5a6.5 6.5 0 1 0 0 13a6.5 6.5 0 1 0 0-13z",
            "M15.75 15.75l4.25 4.25",
        ),
    ),
    Settings(
        persistentListOf(
            "M4 8.5h8.5",
            "M17.5 8.5h2.5",
            "M15 6a2.5 2.5 0 1 0 0 5a2.5 2.5 0 1 0 0-5z",
            "M4 15.5h2.5",
            "M11.5 15.5h8.5",
            "M9 13a2.5 2.5 0 1 0 0 5a2.5 2.5 0 1 0 0-5z",
        ),
    ),
    Send(
        persistentListOf(
            "M20 4.25l-16 6.5l6.5 2.75l2.75 6.5z",
            "M10.5 13.5l4-4",
        ),
    ),
    Share(
        persistentListOf(
            "M12 14.5v-10",
            "M8.5 7.75l3.5-3.5l3.5 3.5",
            "M6.5 11.5h-1a1 1 0 0 0-1 1v6.25a1 1 0 0 0 1 1h13a1 1 0 0 0 1-1v-6.25a1 1 0 0 0-1-1h-1",
        ),
    ),
    Refresh(
        persistentListOf(
            "M19 12a7 7 0 1 1-2.1-5",
            "M17.25 3.5v3.75h-3.75",
        ),
    ),
    Exit(
        persistentListOf(
            "M10 4.75h-3.75a1.5 1.5 0 0 0-1.5 1.5v11.5a1.5 1.5 0 0 0 1.5 1.5h3.75",
            "M14.75 8l4 4l-4 4",
            "M18.5 12h-9",
        ),
    ),
    List(
        persistentListOf(
            "M8.5 6.75h11.5",
            "M8.5 12h11.5",
            "M8.5 17.25h11.5",
            "M4.5 6.75v0.01",
            "M4.5 12v0.01",
            "M4.5 17.25v0.01",
        ),
    ),
    Grid(
        persistentListOf(
            "M5 5h5.25v5.25h-5.25z",
            "M13.75 5h5.25v5.25h-5.25z",
            "M5 13.75h5.25v5.25h-5.25z",
            "M13.75 13.75h5.25v5.25h-5.25z",
        ),
    ),
    Stop(persistentListOf("M8 6.5h8a1.5 1.5 0 0 1 1.5 1.5v8a1.5 1.5 0 0 1-1.5 1.5h-8a1.5 1.5 0 0 1-1.5-1.5v-8a1.5 1.5 0 0 1 1.5-1.5z")),
    Keyboard(
        persistentListOf(
            "M4.75 6.75h14.5a1.5 1.5 0 0 1 1.5 1.5v7.5a1.5 1.5 0 0 1-1.5 1.5h-14.5a1.5 1.5 0 0 1-1.5-1.5v-7.5a1.5 1.5 0 0 1 1.5-1.5z",
            "M7 10.25v0.01",
            "M10.35 10.25v0.01",
            "M13.65 10.25v0.01",
            "M17 10.25v0.01",
            "M8.5 14h7",
        ),
    ),
    Archive(
        persistentListOf(
            "M4 5.5h16a1 1 0 0 1 1 1v2.5a1 1 0 0 1-1 1h-16a1 1 0 0 1-1-1v-2.5a1 1 0 0 1 1-1z",
            "M5.5 10v8.5a1.5 1.5 0 0 0 1.5 1.5h10a1.5 1.5 0 0 0 1.5-1.5v-8.5",
            "M9.75 14h4.5",
        ),
    ),

    // States and warnings
    Info(
        persistentListOf(
            "M12 3.75a8.25 8.25 0 1 0 0 16.5a8.25 8.25 0 1 0 0-16.5z",
            "M12 11.25v4.75",
            "M12 8.1v0.01",
        ),
    ),
    Alert(
        persistentListOf(
            "M12 3.75a8.25 8.25 0 1 0 0 16.5a8.25 8.25 0 1 0 0-16.5z",
            "M12 7.75v5",
            "M12 16v0.01",
        ),
    ),
    Help(
        persistentListOf(
            "M12 3.75a8.25 8.25 0 1 0 0 16.5a8.25 8.25 0 1 0 0-16.5z",
            "M9.75 9.75a2.25 2.25 0 1 1 3.4 1.95c-0.75 0.45-1.15 0.9-1.15 1.8",
            "M12 16.25v0.01",
        ),
    ),
    Warning(
        persistentListOf(
            "M12 4.5l8.5 14.75h-17z",
            "M12 10.25v4",
            "M12 16.9v0.01",
        ),
    ),
    Block(
        persistentListOf(
            "M12 3.75a8.25 8.25 0 1 0 0 16.5a8.25 8.25 0 1 0 0-16.5z",
            "M6.5 6.5l11 11",
        ),
    ),
    Flag(
        persistentListOf(
            "M6 20.5v-16",
            "M6 5h11.5l-2.5 4l2.5 4h-11.5",
        ),
    ),
    Lock(
        persistentListOf(
            "M7 10.75h10a1.5 1.5 0 0 1 1.5 1.5v6a1.5 1.5 0 0 1-1.5 1.5h-10a1.5 1.5 0 0 1-1.5-1.5v-6a1.5 1.5 0 0 1 1.5-1.5z",
            "M8.25 10.75v-2.75a3.75 3.75 0 0 1 7.5 0v2.75",
        ),
    ),
    Shield(
        persistentListOf(
            "M12 3.25l6.75 2.5v5.5c0 4.25-2.85 7.6-6.75 9.5c-3.9-1.9-6.75-5.25-6.75-9.5v-5.5z",
            "M9 12l2.25 2.25l4-4.25",
        ),
    ),
    Eye(
        persistentListOf(
            "M3 12c2.4-4.2 5.4-6.25 9-6.25s6.6 2.05 9 6.25c-2.4 4.2-5.4 6.25-9 6.25s-6.6-2.05-9-6.25z",
            "M12 9.25a2.75 2.75 0 1 0 0 5.5a2.75 2.75 0 1 0 0-5.5z",
        ),
    ),
    Bell(
        persistentListOf(
            "M6.5 16.25v-5a5.5 5.5 0 0 1 11 0v5l1.5 1.75h-14z",
            "M10 20.5a2.2 2.2 0 0 0 4 0",
        ),
    ),
    BellOff(
        persistentListOf(
            "M6.5 16.25v-5a5.5 5.5 0 0 1 11 0v5l1.5 1.75h-14z",
            "M10 20.5a2.2 2.2 0 0 0 4 0",
            "M4 4l16 16",
        ),
    ),
    Clock(
        persistentListOf(
            "M12 3.75a8.25 8.25 0 1 0 0 16.5a8.25 8.25 0 1 0 0-16.5z",
            "M12 7.5v4.75l3 2",
        ),
    ),
    Timer(
        persistentListOf(
            "M12 6.25a7 7 0 1 0 0 14a7 7 0 1 0 0-14z",
            "M12 9.5v3.75",
            "M9.75 3.25h4.5",
            "M18 5.75l1.25 1.25",
        ),
    ),
    Moon(persistentListOf("M19.5 14.25a8 8 0 1 1-9.75-9.75a6.5 6.5 0 0 0 9.75 9.75z")),
    Drop(persistentListOf("M12 3.75c3.5 4.2 5.75 7.1 5.75 10.25a5.75 5.75 0 0 1-11.5 0c0-3.15 2.25-6.05 5.75-10.25z")),
    Bluetooth(persistentListOf("M7 8l10 8.25l-5 4v-16.5l5 4l-10 8.25")),

    // People
    Person(
        persistentListOf(
            "M12 4.25a3.75 3.75 0 1 0 0 7.5a3.75 3.75 0 1 0 0-7.5z",
            "M4.75 19.75a7.25 5.5 0 0 1 14.5 0",
        ),
    ),
    PersonAdd(
        persistentListOf(
            "M10 4.75a3.5 3.5 0 1 0 0 7a3.5 3.5 0 1 0 0-7z",
            "M3.25 19.5a6.75 5.25 0 0 1 13.5 0",
            "M19 8.5v5",
            "M16.5 11h5",
        ),
    ),
    PersonRemove(
        persistentListOf(
            "M10 4.75a3.5 3.5 0 1 0 0 7a3.5 3.5 0 1 0 0-7z",
            "M3.25 19.5a6.75 5.25 0 0 1 13.5 0",
            "M16.5 11h5",
        ),
    ),
    ContactCard(
        persistentListOf(
            "M5 5.5h14a1.5 1.5 0 0 1 1.5 1.5v10a1.5 1.5 0 0 1-1.5 1.5h-14a1.5 1.5 0 0 1-1.5-1.5v-10a1.5 1.5 0 0 1 1.5-1.5z",
            "M9 8.75a1.9 1.9 0 1 0 0 3.8a1.9 1.9 0 1 0 0-3.8z",
            "M6.25 15.75a2.85 2.2 0 0 1 5.5 0",
            "M14.25 10.25h3.25",
            "M14.25 13.75h3.25",
        ),
    ),
    At(
        persistentListOf(
            "M12 8.5a3.5 3.5 0 1 0 0 7a3.5 3.5 0 1 0 0-7z",
            "M15.5 8.5v4.75a2.35 2.35 0 0 0 4.7 0v-1.25a8.2 8.2 0 1 0-3.4 6.65",
        ),
    ),
    Hand(
        persistentListOf(
            "M8 12.5v-6a1.5 1.5 0 0 1 3 0v4.5",
            "M11 10.5v-5.5a1.5 1.5 0 0 1 3 0v5.5",
            "M14 10.75v-4a1.5 1.5 0 0 1 3 0v8a5.75 5.75 0 0 1-5.75 5.75c-2.2 0-3.6-0.9-4.75-2.75l-2.6-4.1a1.4 1.4 0 0 1 2.3-1.6l1.8 2.2",
        ),
    ),
    Smile(
        persistentListOf(
            "M12 3.75a8.25 8.25 0 1 0 0 16.5a8.25 8.25 0 1 0 0-16.5z",
            "M9 10v0.01",
            "M15 10v0.01",
            "M8.5 14a4.25 4.25 0 0 0 7 0",
        ),
    ),
    Megaphone(
        persistentListOf(
            "M4.25 10v4h3l8.5 4.5v-13l-8.5 4.5z",
            "M18.75 9.5a3.5 3.5 0 0 1 0 5",
            "M7.5 14.25l1 5h2.5l-0.9-3.8",
        ),
    ),

    // Things you can send
    Attach(persistentListOf("M19.5 11.5l-7.75 7.75a4.75 4.75 0 0 1-6.7-6.7l8.2-8.2a3.15 3.15 0 0 1 4.45 4.45l-8.2 8.2a1.6 1.6 0 0 1-2.25-2.25l7.5-7.5")),
    Photo(
        persistentListOf(
            "M6 4.75h12a1.75 1.75 0 0 1 1.75 1.75v11a1.75 1.75 0 0 1-1.75 1.75h-12a1.75 1.75 0 0 1-1.75-1.75v-11a1.75 1.75 0 0 1 1.75-1.75z",
            "M4.5 16.25l4.25-4.25l3.25 3.25l2.5-2.5l5 4.75",
            "M15.25 8.75v0.01",
        ),
    ),
    Camera(
        persistentListOf(
            "M5.5 7.5h2.75l1.5-2.5h4.5l1.5 2.5h2.75a1.5 1.5 0 0 1 1.5 1.5v8.5a1.5 1.5 0 0 1-1.5 1.5h-13a1.5 1.5 0 0 1-1.5-1.5v-8.5a1.5 1.5 0 0 1 1.5-1.5z",
            "M12 9.75a3.25 3.25 0 1 0 0 6.5a3.25 3.25 0 1 0 0-6.5z",
        ),
    ),
    Document(
        persistentListOf(
            "M7 3.75h6.5l4.75 4.75v10.25a1.5 1.5 0 0 1-1.5 1.5h-9.75a1.5 1.5 0 0 1-1.5-1.5v-13.5a1.5 1.5 0 0 1 1.5-1.5z",
            "M13.25 4v4.75h4.75",
            "M9 13h6",
            "M9 16.25h4",
        ),
    ),
    Location(
        persistentListOf(
            "M12 3.75a6.5 6.5 0 0 1 6.5 6.5c0 4.5-6.5 10-6.5 10s-6.5-5.5-6.5-10a6.5 6.5 0 0 1 6.5-6.5z",
            "M12 8a2.25 2.25 0 1 0 0 4.5a2.25 2.25 0 1 0 0-4.5z",
        ),
    ),
    Crosshair(
        persistentListOf(
            "M12 6.5a5.5 5.5 0 1 0 0 11a5.5 5.5 0 1 0 0-11z",
            "M12 3v3.5",
            "M12 17.5v3.5",
            "M3 12h3.5",
            "M17.5 12h3.5",
        ),
    ),
    Poll(
        persistentListOf(
            "M6 19v-6.5",
            "M12 19v-14",
            "M18 19v-9.5",
        ),
    ),
    Checklist(
        persistentListOf(
            "M4 6.75l1.5 1.5l2.75-3",
            "M4 15.25l1.5 1.5l2.75-3",
            "M11.5 7.25h8.5",
            "M11.5 15.75h8.5",
        ),
    ),
    Calendar(
        persistentListOf(
            "M5.75 6h12.5a1.5 1.5 0 0 1 1.5 1.5v10.5a1.5 1.5 0 0 1-1.5 1.5h-12.5a1.5 1.5 0 0 1-1.5-1.5v-10.5a1.5 1.5 0 0 1 1.5-1.5z",
            "M4.25 10h15.5",
            "M8.25 3.75v3.5",
            "M15.75 3.75v3.5",
        ),
    ),
    CalendarCheck(
        persistentListOf(
            "M5.75 6h12.5a1.5 1.5 0 0 1 1.5 1.5v10.5a1.5 1.5 0 0 1-1.5 1.5h-12.5a1.5 1.5 0 0 1-1.5-1.5v-10.5a1.5 1.5 0 0 1 1.5-1.5z",
            "M4.25 10h15.5",
            "M8.25 3.75v3.5",
            "M15.75 3.75v3.5",
            "M9.5 14.5l1.9 1.9l3.4-3.6",
        ),
    ),
    CalendarOff(
        persistentListOf(
            "M5.75 6h12.5a1.5 1.5 0 0 1 1.5 1.5v10.5a1.5 1.5 0 0 1-1.5 1.5h-12.5a1.5 1.5 0 0 1-1.5-1.5v-10.5a1.5 1.5 0 0 1 1.5-1.5z",
            "M4.25 10h15.5",
            "M8.25 3.75v3.5",
            "M15.75 3.75v3.5",
            "M10 13l4 4",
            "M14 13l-4 4",
        ),
    ),
    Music(
        persistentListOf(
            "M9 17.5v-11.5l10-2v11.5",
            "M6.75 15.25a2.25 2.25 0 1 0 0 4.5a2.25 2.25 0 1 0 0-4.5z",
            "M16.75 13.25a2.25 2.25 0 1 0 0 4.5a2.25 2.25 0 1 0 0-4.5z",
        ),
    ),
    Link(
        persistentListOf(
            "M10 14a4 4 0 0 0 5.7 0l3-3a4 4 0 0 0-5.7-5.7l-1 1",
            "M14 10a4 4 0 0 0-5.7 0l-3 3a4 4 0 0 0 5.7 5.7l1-1",
        ),
    ),
    LinkOff(
        persistentListOf(
            "M10 14a4 4 0 0 0 5.7 0l3-3a4 4 0 0 0-5.7-5.7l-1 1",
            "M14 10a4 4 0 0 0-5.7 0l-3 3a4 4 0 0 0 5.7 5.7l1-1",
            "M4 4l16 16",
        ),
    ),
    Wave(
        persistentListOf(
            "M4 10.5v3",
            "M8 7.5v9",
            "M12 4.5v15",
            "M16 7.5v9",
            "M20 10.5v3",
        ),
    ),
    Headphones(
        persistentListOf(
            "M4.5 15v-2.5a7.5 7.5 0 0 1 15 0v2.5",
            "M6 13.75h1.5a1 1 0 0 1 1 1v3.5a1 1 0 0 1-1 1h-1a2 2 0 0 1-2-2v-1.5a2 2 0 0 1 1.5-2z",
            "M18 13.75h-1.5a1 1 0 0 0-1 1v3.5a1 1 0 0 0 1 1h1a2 2 0 0 0 2-2v-1.5a2 2 0 0 0-1.5-2z",
        ),
    ),
    Caption(
        persistentListOf(
            "M5.25 5.75h13.5a1.75 1.75 0 0 1 1.75 1.75v9a1.75 1.75 0 0 1-1.75 1.75h-13.5a1.75 1.75 0 0 1-1.75-1.75v-9a1.75 1.75 0 0 1 1.75-1.75z",
            "M7 11h4",
            "M13.5 11h3.5",
            "M7 14.5h6",
            "M15.5 14.5h1.5",
        ),
    ),
    Palette(
        persistentListOf(
            "M12 3.75a8.25 8.25 0 0 0 0 16.5c1.3 0 1.9-0.9 1.9-1.8c0-1.3-1-1.6-1-2.7c0-0.9 0.75-1.5 1.75-1.5h2.1a3.5 3.5 0 0 0 3.5-3.5c0-4-3.7-7-8.25-7z",
            "M8 11.5v0.01",
            "M10.5 7.75v0.01",
            "M15 8v0.01",
        ),
    ),
    Globe(
        persistentListOf(
            "M12 3.75a8.25 8.25 0 1 0 0 16.5a8.25 8.25 0 1 0 0-16.5z",
            "M3.9 12h16.2",
            "M12 3.75c2.3 2.3 3.4 5 3.4 8.25s-1.1 5.95-3.4 8.25c-2.3-2.3-3.4-5-3.4-8.25s1.1-5.95 3.4-8.25z",
        ),
    ),
    Hash(
        persistentListOf(
            "M9.5 4.5l-1.75 15",
            "M16.25 4.5l-1.75 15",
            "M5 9.25h14.5",
            "M4.5 14.75h14.5",
        ),
    ),
    CallIn(
        persistentListOf(
            "M18 6l-11 11",
            "M7 9.5v7.5h7.5",
        ),
    ),
    CallOut(
        persistentListOf(
            "M6 18l11-11",
            "M9.5 7h7.5v7.5",
        ),
    ),
    CallMissed(
        persistentListOf(
            "M3.75 8.5l7.25 7.25l9-9",
            "M14.5 6.75h5.5v5.5",
        ),
    ),
}
