//! Aether wire schema v1: the protobuf messages exchanged between devices and the relay gateway.

#![allow(clippy::all, missing_docs)]

/// `package aether.wire.v1`.
pub mod wire {
    include!(concat!(env!("OUT_DIR"), "/aether.wire.v1.rs"));
}

pub use prost::Message;
pub use wire::*;
