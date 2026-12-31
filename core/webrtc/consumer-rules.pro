# Consumer R8 rules for :core:webrtc

# LiveKitSenderKey.kt reads this field by name.
-keepclassmembers class io.livekit.android.e2ee.E2EEManager { java.util.Map frameCryptors; }

# LiveKitSender.kt reads this field by name.
-keepclassmembers class io.livekit.android.room.track.LocalVideoTrack { livekit.org.webrtc.RtpTransceiver transceiver; }

# CallScreenCapturer.kt reads this field by name.
-keepclassmembers class livekit.org.webrtc.ScreenCapturerAndroid { android.hardware.display.VirtualDisplay virtualDisplay; }
