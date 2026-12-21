//! Shared primitives of the Aether Rust gateway.
//!
//! Everything here is dependency-light and allocation-conscious: the gateway is built to run a whole messaging
//! deployment on one small machine (an HP EliteDesk 705 G4 with a Ryzen 5 PRO 2400G and 16 GB of RAM).

pub mod b64;
pub mod clock;
pub mod fuzz;
pub mod hex;
pub mod http;
pub mod netguard;
pub mod rand;
pub mod router;
pub mod token;
pub mod ulid;

pub use clock::Clock;
pub use http::{ApiError, Request, Response};
pub use router::{Params, Router};
pub use token::{Authenticator, Principal, Tokens};
pub use ulid::Ulid;
