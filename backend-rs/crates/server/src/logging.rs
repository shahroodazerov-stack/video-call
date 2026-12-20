//! Process logging: one line per event on stderr (journald adds timestamps and the unit name), filtered by
//! `AETHER_LOG` (`info` by default; `warn`, `debug`, or per-crate `info,aether_relay=debug`).
//!
//! No timestamps, no ANSI colour unless stderr is a terminal, no span bookkeeping: the formatter allocates one
//! line buffer per event and nothing per request.

use std::io::IsTerminal;
use tracing_subscriber::filter::{LevelFilter, Targets};
use tracing_subscriber::prelude::*;

/// Installs the global subscriber; returns the filter that was not understood, if any (logged once installed).
pub fn init(spec: &str) -> Option<String> {
    let (targets, bad) = parse(spec);
    let ansi = std::io::stderr().is_terminal();
    let fmt = tracing_subscriber::fmt::layer()
        .with_writer(std::io::stderr)
        .with_ansi(ansi)
        .with_target(true)
        .without_time()
        .compact();
    let _ = tracing_subscriber::registry().with(fmt.with_filter(targets)).try_init();
    bad
}

fn parse(spec: &str) -> (Targets, Option<String>) {
    let spec = if spec.trim().is_empty() { "info" } else { spec.trim() };
    match spec.parse::<Targets>() {
        Ok(t) => (t, None),
        Err(_) => (Targets::new().with_default(LevelFilter::INFO), Some(spec.to_owned())),
    }
}

#[cfg(test)]
mod tests {
    use tracing::Level;

    #[test]
    fn parses_level_and_targets() {
        let (t, bad) = super::parse("warn,aether_relay=debug");
        assert!(bad.is_none());
        assert!(t.would_enable("aether_relay::ws", &Level::DEBUG));
        assert!(!t.would_enable("aether_auth", &Level::INFO));
        let (t, bad) = super::parse("");
        assert!(bad.is_none());
        assert!(t.would_enable("x", &Level::INFO));
        let (_, bad) = super::parse("=nonsense=");
        assert!(bad.is_some());
    }
}
