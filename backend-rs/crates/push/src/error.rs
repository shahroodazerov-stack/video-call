//! Setup errors (configuration, credentials, runtime). Delivery failures are not errors: they are
//! [`crate::Outcome`]s.

/// A push component could not be built.
#[derive(Debug, thiserror::Error)]
pub enum PushError {
    /// No rustls `CryptoProvider` is installed for the process (the server installs one before building transports).
    #[error("no process-default rustls CryptoProvider is installed")]
    NoCryptoProvider,
    /// rustls refused the configuration.
    #[error("tls: {0}")]
    Tls(#[from] rustls::Error),
    /// The service-account file could not be read.
    #[error("read {path}: {source}")]
    Read {
        /// The file.
        path: String,
        /// The I/O error.
        source: std::io::Error,
    },
    /// The service-account JSON is unusable. The message never contains key material.
    #[error("service account: {0}")]
    ServiceAccount(&'static str),
    /// A setting is out of range.
    #[error("invalid setting: {0}")]
    Config(&'static str),
    /// A configured URL is not an absolute `https` URL.
    #[error("{what} must be an absolute https URL")]
    Url {
        /// Which setting.
        what: &'static str,
    },
    /// [`crate::Pusher::new`] was called outside a Tokio runtime.
    #[error("the pusher must be started inside a Tokio runtime")]
    NoRuntime,
}
