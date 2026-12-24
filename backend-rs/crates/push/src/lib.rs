//! Wake-up pushes for devices without a live relay connection (closes gap G12: the Go gateway stored push endpoints
//! but never sent anything).
//!
//! A push carries no content: it only tells the app "connect and fetch your mailbox". The Android client
//! (`core/sync/.../push/AetherPushServices.kt`) calls `PushWakeHandler.onWake()` for *any* FCM data message and for
//! *any* UnifiedPush message, holds a 3 s wakelock and drains the mailbox over a short-lived socket within the ~20 s
//! a high-priority push grants it.
//!
//! * [`FcmTransport`] — FCM HTTP v1 with a service account (RS256 JWT-bearer grant, cached access token).
//! * [`UnifiedPushTransport`] — RFC 8030-style POST to the client's endpoint URL, SSRF-guarded on every request.
//! * [`Pusher`] — bounded queue, small fixed worker pool, per-device coalescing, jittered retries, and a callback
//!   that clears endpoints the push service reports gone.
//!
//! Wiring (server): install the process-wide rustls `CryptoProvider`, build the transports that are configured,
//! then `Pusher::new(cfg, transports, on_gone, clock)`. The relay calls [`Pusher::wake`] when it stores an envelope
//! for a device that has a push endpoint and no attached session, and [`Pusher::cancel`] when a device attaches.
//! `on_gone` should enqueue `SetPushEndpoint(user, device, None)` (contract 06 §5.6).

mod endpoint;
mod error;
mod fcm;
mod net;
mod pusher;
mod transport;
mod unifiedpush;
mod webhook;

pub use endpoint::{InvalidEndpoint, MAX_PUSH_ADDRESS, PushEndpoint, PushKind};
pub use error::PushError;
pub use fcm::{DEFAULT_FCM_API, DEFAULT_TOKEN_URI, FCM_SCOPE, FcmConfig, FcmTransport, ServiceAccount};
pub use pusher::{OnGone, PushStats, Pusher, PusherConfig, Transports};
pub use transport::{BoxFuture, Outcome, PushTransport};
pub use unifiedpush::{UnifiedPushConfig, UnifiedPushTransport, WAKE_BODY};
pub use webhook::{WebhookClient, check_webhook_url};
