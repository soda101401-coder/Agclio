use axum::{
    body::{Body, HttpBody},
    extract::Request,
    http::{header::CONNECTION, HeaderMap, HeaderName},
    response::Response,
};
use reqwest::{redirect::Policy, Client, Url};
use std::time::Duration;

const HOP_HEADERS: &[&str] = &[
    "connection",
    "keep-alive",
    "proxy-authenticate",
    "proxy-authorization",
    "proxy-connection",
    "te",
    "trailer",
    "transfer-encoding",
    "upgrade",
];

fn strip_hop_headers(headers: &mut HeaderMap) {
    let named: Vec<_> = headers
        .get_all(CONNECTION)
        .iter()
        .filter_map(|value| value.to_str().ok())
        .flat_map(|value| value.split(','))
        .filter_map(|name| HeaderName::from_bytes(name.trim().as_bytes()).ok())
        .collect();
    for name in named {
        headers.remove(name);
    }
    for name in HOP_HEADERS {
        headers.remove(*name);
    }
}

pub(crate) fn loopback_client() -> Result<Client, reqwest::Error> {
    Client::builder()
        .no_proxy()
        .redirect(Policy::none())
        .retry(reqwest::retry::never())
        .connect_timeout(Duration::from_secs(5))
        .build()
}

pub(crate) async fn relay(
    client: &Client,
    request: Request,
    target: Url,
    authenticate: impl FnOnce(reqwest::RequestBuilder) -> reqwest::RequestBuilder,
) -> Result<Response, reqwest::Error> {
    let (mut parts, body) = request.into_parts();
    strip_hop_headers(&mut parts.headers);
    let private: Vec<_> = parts
        .headers
        .keys()
        .filter(|name| {
            name.as_str().starts_with("x-ag") || name.as_str().starts_with("x-forwarded-")
        })
        .cloned()
        .collect();
    for name in private {
        parts.headers.remove(name);
    }
    for name in [
        "host",
        "authorization",
        "cookie",
        "origin",
        "referer",
        "forwarded",
    ] {
        parts.headers.remove(name);
    }
    let outbound = authenticate(client.request(parts.method, target).headers(parts.headers));
    let outbound = if body.is_end_stream() {
        outbound
    } else {
        outbound.body(reqwest::Body::wrap_stream(body.into_data_stream()))
    };
    Ok(stream_response(outbound.send().await?))
}

pub(crate) fn stream_response(response: reqwest::Response) -> Response {
    let status = response.status();
    let mut headers = response.headers().clone();
    strip_hop_headers(&mut headers);
    let mut downstream = Response::new(Body::from_stream(response.bytes_stream()));
    *downstream.status_mut() = status;
    *downstream.headers_mut() = headers;
    downstream
}
