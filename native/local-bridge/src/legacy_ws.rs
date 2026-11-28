use crate::{legacy_go::LegacyGo, loopback_proxy::stream_response};
use axum::{
    body::Body,
    extract::{Request, State},
    http::{
        header::{CONNECTION, UPGRADE},
        HeaderMap, HeaderValue, Method, StatusCode,
    },
    response::{IntoResponse, Response},
};
use hyper_util::rt::TokioIo;
use std::time::Duration;

const REQUEST_HEADERS: &[&str] = &[
    "sec-websocket-key",
    "sec-websocket-version",
    "sec-websocket-protocol",
    "sec-websocket-extensions",
];
const RESPONSE_HEADERS: &[&str] = &[
    "sec-websocket-accept",
    "sec-websocket-protocol",
    "sec-websocket-extensions",
];
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(5);

fn websocket_upgrade(headers: &HeaderMap) -> bool {
    headers
        .get(UPGRADE)
        .is_some_and(|value| value.as_bytes().eq_ignore_ascii_case(b"websocket"))
        && headers
            .get_all(CONNECTION)
            .iter()
            .filter_map(|value| value.to_str().ok())
            .flat_map(|value| value.split(','))
            .any(|part| part.trim().eq_ignore_ascii_case("upgrade"))
}

pub(crate) async fn forward(State(go): State<LegacyGo>, mut request: Request) -> Response {
    if request.method() != Method::GET
        || !websocket_upgrade(request.headers())
        || !request.headers().contains_key("sec-websocket-key")
        || request.headers().get("sec-websocket-version") != Some(&HeaderValue::from_static("13"))
    {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let Some(target) = go.target(&request) else {
        return StatusCode::BAD_REQUEST.into_response();
    };

    let mut outbound = go
        .client
        .get(target)
        .header(CONNECTION, "Upgrade")
        .header(UPGRADE, "websocket")
        .header(go.header, "1");
    for &header in REQUEST_HEADERS {
        for value in request.headers().get_all(header) {
            outbound = outbound.header(header, value);
        }
    }

    let Ok(Ok(upstream)) = tokio::time::timeout(HANDSHAKE_TIMEOUT, outbound.send()).await else {
        return StatusCode::BAD_GATEWAY.into_response();
    };
    if upstream.status() != StatusCode::SWITCHING_PROTOCOLS {
        return stream_response(upstream);
    }
    if !websocket_upgrade(upstream.headers())
        || !upstream.headers().contains_key("sec-websocket-accept")
    {
        return StatusCode::BAD_GATEWAY.into_response();
    }
    let mut response = Response::new(Body::empty());
    *response.status_mut() = StatusCode::SWITCHING_PROTOCOLS;
    response
        .headers_mut()
        .insert(CONNECTION, HeaderValue::from_static("Upgrade"));
    response
        .headers_mut()
        .insert(UPGRADE, HeaderValue::from_static("websocket"));
    for &header in RESPONSE_HEADERS {
        for value in upstream.headers().get_all(header) {
            response.headers_mut().append(header, value.clone());
        }
    }

    let Ok(Ok(mut upstream)) = tokio::time::timeout(HANDSHAKE_TIMEOUT, upstream.upgrade()).await
    else {
        return StatusCode::BAD_GATEWAY.into_response();
    };
    let client = hyper::upgrade::on(&mut request);
    tokio::spawn(async move {
        if let Ok(Ok(client)) = tokio::time::timeout(HANDSHAKE_TIMEOUT, client).await {
            let mut client = TokioIo::new(client);
            // Preserve control, binary and fragmented frames without interpreting Agent events.
            let _ = tokio::io::copy_bidirectional(&mut client, &mut upstream).await;
        }
    });
    response
}
