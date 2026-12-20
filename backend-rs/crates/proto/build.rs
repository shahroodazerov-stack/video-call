//! Compiles ../../../proto/aether_wire.proto (the schema shared with the Android client and the Go gateway) with
//! protox, a pure-Rust protobuf compiler, and generates prost types. `bytes` fields map to `bytes::Bytes` so
//! ciphertext moves between frames without copying.

use std::path::PathBuf;

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let manifest = PathBuf::from(std::env::var("CARGO_MANIFEST_DIR")?);
    let proto_dir = manifest.join("../../../proto");
    let file = proto_dir.join("aether_wire.proto");
    println!("cargo:rerun-if-changed={}", file.display());
    let fds = protox::compile([&file], [&proto_dir])?;
    let mut config = prost_build::Config::new();
    config.bytes(["."]);
    config.compile_fds(fds)?;
    Ok(())
}
