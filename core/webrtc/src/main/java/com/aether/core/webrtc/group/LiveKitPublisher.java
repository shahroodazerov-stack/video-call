package com.aether.core.webrtc.group;

import io.livekit.android.room.ConnectionState;
import io.livekit.android.room.PeerConnectionTransport;
import io.livekit.android.room.Room;
import io.livekit.android.room.track.Track;
import io.livekit.android.webrtc.peerconnection.RTCThreadUtilsKt;
import kotlin.jvm.functions.Function1;
import livekit.LivekitModels;
import livekit.org.webrtc.PeerConnection;

/**
 * What LiveKit keeps to itself: the connection a room sends over, and how to say what is wanted of a video before it comes. Java, because the members are `internal` to
 * Kotlin alone: the compiler still checks them here, and R8 renames both sides alike.
 */
final class LiveKitPublisher {
    private LiveKitPublisher() {}

    /** Runs [action] on LiveKit's own thread, which it blocks: LiveKit can neither negotiate nor close meanwhile. */
    static void use(Room room, Function1<PeerConnection, kotlin.Unit> action) {
        PeerConnectionTransport transport = room.getEngine$livekit_android_sdk_release().getPublisher$livekit_android_sdk_release();
        if (transport == null) return;
        RTCThreadUtilsKt.executeBlockingOnRTCThread(() -> {
            if (!transport.isClosed()) action.invoke(transport.getPeerConnection$livekit_android_sdk_release());
            return kotlin.Unit.INSTANCE;
        });
    }

    /** Whether LiveKit has its connection to the room: it says nothing to anybody while it first tries to get that back. */
    static boolean isConnected(Room room) {
        return room.getEngine$livekit_android_sdk_release().getConnectionState() == ConnectionState.CONNECTED;
    }

    /** Which layer of the video [sid] the server shall send. LiveKit's own way to say it does nothing until the video is there. */
    static void askFor(Room room, String sid, LivekitModels.VideoQuality quality, Track.Dimensions size) {
        room.getEngine$livekit_android_sdk_release().getClient().sendUpdateTrackSettings(sid, false, size, quality, null);
    }
}
