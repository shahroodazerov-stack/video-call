# Number-based room

The main launcher is RoomActivity. RoomUi calls the existing AuthPage, AuthTextField, AetherPage, BubblePool, ChatRow, AetherMessageBubble, PersonBubble, CallControlButton and HangUpButton. The account link opens the previous MainActivity. Their servers and identities are independent. The new room does not import old contacts or conversations.

The signed local assets under app/src/main/assets/room supply the media and networking engine. The Android UI receives presentation data through RoomActivity.Bridge. Only same-origin POST /r may reach the network through the WebView. WebRTC may connect peers directly and contact STUN servers. If peer media cannot connect, the same call can exchange encrypted Opus speech and small WebP images via HTTPS. Open the room on both devices for incoming calls. A foreground service helps active calls survive screen-off. Recovery after an app kill or total network loss is not guaranteed.

## Deployment

The deployed Worker uses a D1 binding named DB. Apply drizzle/0000_room.sql once. Set ROOM_CODE and ROOM_PASSWORD as server secrets. Do not put either in the APK or in Git. The Worker exposes GET /health and POST /r. For a replacement deployment, change HOST in RoomActivity.java to the HTTPS origin's hostname. The previous gateway protocol is independent from this Worker. The standard main app builds with the repository's Gradle release instructions and release signing environment variables.

The shared passcode admits any holder. A device key prevents taking an existing display name from another installation. Text and relayed call packets are encrypted by the clients using Web Crypto. The server can see names, membership, routing metadata, public keys and activity. This room does not implement the original gateway's identity verification or ratchet protocol. Keep device data protected. Clearing app data loses the local key and the ability to reclaim the same name.

The OpusScript 0.1.1 module contains static bindings generated for the packaged libopus WebAssembly file. Both licenses are included next to the module. No codec download is required during a call.
