//! A minimal HTTPS POST client for operator-configured webhooks (the OTP SMS gateway): one pooled HTTP/1.1
//! connection per host, an overall deadline per request, no retries (Go's webhook sender does not retry).

use crate::error::PushError;
use crate::net::{HttpsConnector, client_config};
use bytes::Bytes;
use http::{HeaderName, HeaderValue, Method, Request, Uri};
use http_body_util::Full;
use hyper_util::client::legacy::Client;
use hyper_util::rt::TokioExecutor;
use std::time::Duration;

/// Posts bodies to HTTPS webhooks.
#[derive(Clone)]
pub struct WebhookClient {
    client: Client<HttpsConnector, Full<Bytes>>,
    timeout: Duration,
}

impl WebhookClient {
    /// A client whose requests (connect, TLS, request and response head) finish within `timeout`. Needs a
    /// process-default rustls crypto provider.
    pub fn new(timeout: Duration) -> Result<WebhookClient, PushError> {
        let cfg = client_config(None, &[b"http/1.1"])?;
        let client = Client::builder(TokioExecutor::new())
            .pool_max_idle_per_host(1)
            .pool_idle_timeout(Duration::from_secs(30))
            .build(HttpsConnector::new(cfg, timeout));
        Ok(WebhookClient { client, timeout })
    }

    /// POSTs `body` with `headers`; returns the response status (the body is discarded).
    pub async fn post(&self, url: &str, headers: &[(&'static str, String)], body: Vec<u8>) -> Result<u16, String> {
        let uri: Uri = url.parse().map_err(|e| format!("webhook url: {e}"))?;
        let mut req = Request::builder().method(Method::POST).uri(uri);
        for (k, v) in headers {
            let v = HeaderValue::from_str(v).map_err(|e| format!("header {k}: {e}"))?;
            req = req.header(HeaderName::from_static(k), v);
        }
        let req = req.body(Full::new(Bytes::from(body))).map_err(|e| e.to_string())?;
        let resp = tokio::time::timeout(self.timeout, self.client.request(req))
            .await
            .map_err(|_| "webhook timed out".to_owned())?
            .map_err(|e| format!("webhook: {e}"))?;
        Ok(resp.status().as_u16())
    }
}
