//! A minimal client for operator-configured hosts: webhooks (the SMS gateway and the moderation service) and a
//! standby's active gateway, over HTTPS,
//! or plain HTTP to a loopback address for a service on the same box: one pooled HTTP/1.1 connection per host, an overall deadline per request, no retries (Go's webhook sender does not retry).

use crate::error::PushError;
use crate::net::{HttpsConnector, client_config};
use bytes::Bytes;
use http::{HeaderName, HeaderValue, Method, Request, Response, Uri};
use http_body_util::Full;
use hyper::body::Incoming;
use hyper_util::client::legacy::Client;
use hyper_util::client::legacy::connect::HttpConnector;
use hyper_util::rt::TokioExecutor;
use rustls::RootCertStore;
use std::sync::Arc;
use std::time::Duration;

/// Checks a webhook URL: `https`, or `http` to a loopback IP address.
pub fn check_webhook_url(url: &str) -> Result<Uri, String> {
    let uri: Uri = url.parse().map_err(|e| format!("webhook url: {e}"))?;
    let host = uri.host().unwrap_or_default().trim_start_matches('[').trim_end_matches(']');
    let loopback = host.parse::<std::net::IpAddr>().is_ok_and(|ip| ip.is_loopback());
    match uri.scheme_str() {
        Some("https") if !host.is_empty() => Ok(uri),
        Some("http") if loopback => Ok(uri),
        _ => Err("webhook url must be https, or http to a loopback address".into()),
    }
}

/// Posts bodies to webhooks.
#[derive(Clone)]
pub struct WebhookClient {
    client: Client<HttpsConnector, Full<Bytes>>,
    loopback: Client<HttpConnector, Full<Bytes>>,
    timeout: Duration,
}

impl WebhookClient {
    /// A client whose requests (connect, TLS, request and response head) finish within `timeout`. Needs a
    /// process-default rustls crypto provider.
    pub fn new(timeout: Duration) -> Result<WebhookClient, PushError> {
        WebhookClient::with_roots(timeout, None)
    }

    /// Like [`WebhookClient::new`], trusting `roots` instead of the public authorities.
    pub fn with_roots(timeout: Duration, roots: Option<Arc<RootCertStore>>) -> Result<WebhookClient, PushError> {
        let cfg = client_config(roots, &[b"http/1.1"])?;
        let client = Client::builder(TokioExecutor::new())
            .pool_max_idle_per_host(1)
            .pool_idle_timeout(Duration::from_secs(30))
            .build(HttpsConnector::new(cfg, timeout));
        let loopback = Client::builder(TokioExecutor::new()).pool_max_idle_per_host(1).build_http();
        Ok(WebhookClient { client, loopback, timeout })
    }

    /// GETs `url` with a bearer token; the response once its head arrived (`timeout` does not cover the body).
    pub async fn get(&self, url: &str, bearer: &str) -> Result<Response<Incoming>, String> {
        let uri = check_webhook_url(url)?;
        let req = Request::get(uri).header(http::header::AUTHORIZATION, format!("Bearer {bearer}"));
        let req = req.body(Full::default()).map_err(|e| e.to_string())?;
        tokio::time::timeout(self.timeout, self.client.request(req))
            .await
            .map_err(|_| "request timed out".to_owned())?
            .map_err(|e| format!("request: {}", std::error::Error::source(&e).map_or(e.to_string(), |s| s.to_string())))
    }

    /// POSTs `body` with `headers`; returns the response status (the body is discarded).
    pub async fn post(&self, url: &str, headers: &[(&'static str, String)], body: Vec<u8>) -> Result<u16, String> {
        let uri = check_webhook_url(url)?;
        let plain = uri.scheme_str() == Some("http");
        let mut req = Request::builder().method(Method::POST).uri(uri);
        for (k, v) in headers {
            let v = HeaderValue::from_str(v).map_err(|e| format!("header {k}: {e}"))?;
            req = req.header(HeaderName::from_static(k), v);
        }
        let req = req.body(Full::new(Bytes::from(body))).map_err(|e| e.to_string())?;
        let sent = if plain { self.loopback.request(req) } else { self.client.request(req) };
        let resp = tokio::time::timeout(self.timeout, sent)
            .await
            .map_err(|_| "webhook timed out".to_owned())?
            .map_err(|e| format!("webhook: {e}"))?;
        Ok(resp.status().as_u16())
    }
}

#[cfg(test)]
mod tests {
    use super::check_webhook_url;

    #[test]
    fn plain_http_is_for_loopback_only() {
        for ok in ["https://sms.example/otp", "http://127.0.0.1:9000/reports", "http://[::1]:9000/"] {
            assert!(check_webhook_url(ok).is_ok(), "{ok}");
        }
        for bad in ["http://sms.example/", "http://10.0.0.5/", "http://localhost/", "ftp://127.0.0.1/", "/otp", ""] {
            assert!(check_webhook_url(bad).is_err(), "{bad}");
        }
    }
}
