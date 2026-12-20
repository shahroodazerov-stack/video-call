//! `aether-turn`: the built-in STUN/TURN relay that replaces coturn in an Aether deployment, so one process serves
//! everything.
//!
//! Scope is what WebRTC clients (libwebrtc on Android) use: RFC 8489 STUN Binding (also unauthenticated), and the
//! RFC 8656 TURN subset Allocate / Refresh / CreatePermission / ChannelBind / Send / Data / ChannelData with a UDP
//! relay, reached over UDP, TCP or TLS. Credentials are coturn's `use-auth-secret` REST scheme minted by
//! `GET /v1/calls/turn` (contract 05 §3).
//!
//! ```no_run
//! # async fn demo() -> std::io::Result<()> {
//! use aether_turn::{TurnConfig, TurnServer};
//! let cfg = TurnConfig::new("aether.local", b"shared-secret".to_vec(), "203.0.113.7".parse().unwrap_or(
//!     std::net::IpAddr::V4(std::net::Ipv4Addr::LOCALHOST)));
//! let server = TurnServer::bind(cfg, None, aether_core::Clock::system()).await?;
//! let (_stop, stopped) = tokio::sync::watch::channel(false);
//! server.run(stopped).await;
//! # Ok(()) }
//! ```

mod alloc;
pub mod auth;
mod config;
pub mod pick;
mod server;
pub mod stun;

pub use alloc::{FiveTuple, Transport};
pub use config::TurnConfig;
pub use server::{TurnHandle, TurnServer, TurnStats};
