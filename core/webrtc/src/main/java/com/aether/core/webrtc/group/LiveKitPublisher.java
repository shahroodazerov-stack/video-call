package com.aether.core.webrtc.group;

import io.livekit.android.room.PeerConnectionTransport;
import io.livekit.android.room.Room;
import io.livekit.android.webrtc.peerconnection.RTCThreadUtilsKt;
import kotlin.jvm.functions.Function1;
import livekit.org.webrtc.PeerConnection;

/**
 * The connection a LiveKit room sends over, which LiveKit keeps to itself. Java, because the members are `internal` to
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
}
