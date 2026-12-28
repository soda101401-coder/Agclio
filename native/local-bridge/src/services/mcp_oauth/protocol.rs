use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::io::Read;
use url::Url;

use super::{
    security::{canonical_origin, ensure_url_network_safe, validate_oauth_url},
    MAX_HTTP_BODY_BYTES,
};

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct DiscoveredOAuthMetadata {
    pub(super) resource: String,
    pub(super) issuer: String,
    pub(super) authorization_endpoint: String,
    pub(super) token_endpoint: String,
    pub(super) registration_endpoint: Option<String>,
    pub(super) revocation_endpoint: Option<String>,
    pub(super) scopes_supported: Vec<String>,
    pub(super) supports_s256: bool,
    pub(super) require_iss_param: bool,
}

#[derive(Deserialize)]
struct ProtectedResourceMetadataDoc {
    #[serde(default)]
    resource: Option<String>,
    #[serde(default)]
    authorization_servers: Vec<String>,
    #[serde(default)]
    scopes_supported: Vec<String>,
}

#[derive(Deserialize)]
struct AuthorizationServerMetadataDoc {
    #[serde(default)]
    issuer: Option<String>,
    #[serde(default)]
    authorization_endpoint: Option<String>,
    #[serde(default)]
    token_endpoint: Option<String>,
    #[serde(default)]
    registration_endpoint: Option<String>,
    #[serde(default)]
    revocation_endpoint: Option<String>,
    #[serde(default)]
    scopes_supported: Vec<String>,
    #[serde(default)]
    code_challenge_methods_supported: Option<Vec<String>>,
    #[serde(default)]
    authorization_response_iss_parameter_supported: Option<bool>,
}

#[derive(Deserialize)]
pub(super) struct DynamicRegistrationResponse {
    pub(super) client_id: String,
    #[serde(default)]
    pub(super) client_secret: Option<String>,
}

#[derive(Deserialize)]
pub(super) struct TokenEndpointResponse {
    pub(super) access_token: String,
    #[serde(default)]
    pub(super) refresh_token: Option<String>,
    #[serde(default)]
    pub(super) token_type: Option<String>,
    #[serde(default)]
    pub(super) expires_in: Option<u64>,
    #[serde(default)]
    pub(super) scope: Option<String>,
}

fn parse_www_authenticate_resource_metadata(header_value: &str) -> Option<String> {
    let key = "resource_metadata=";
    let lower = header_value.to_ascii_lowercase();
    let start = lower.find(key)? + key.len();
    let rest = header_value.get(start..)?.trim_start();
    if let Some(quoted) = rest.strip_prefix('"') {
        let end = quoted.find('"')?;
        let candidate = quoted[..end].trim();
        if !candidate.is_empty() {
            return Some(candidate.to_owned());
        }
    } else {
        let end = rest
            .find(|c: char| c == ',' || c.is_ascii_whitespace())
            .unwrap_or(rest.len());
        let candidate = rest[..end].trim();
        if !candidate.is_empty() {
            return Some(candidate.to_owned());
        }
    }
    None
}

fn protected_resource_metadata_urls(server_url: &Url, hinted: Option<&str>) -> Vec<String> {
    let mut urls = Vec::new();
    if let Some(hint) = hinted {
        if let Ok(valid) = validate_oauth_url(hint, "resource_metadata") {
            urls.push(valid.to_string());
        }
    }
    if let Ok(origin) = canonical_origin(server_url) {
        let path = server_url.path().trim_end_matches('/');
        if !path.is_empty() && path != "/" {
            let path_aware = format!("{origin}/.well-known/oauth-protected-resource{path}");
            if !urls.contains(&path_aware) {
                urls.push(path_aware);
            }
        }
        let root = format!("{origin}/.well-known/oauth-protected-resource");
        if !urls.contains(&root) {
            urls.push(root);
        }
    }
    urls
}

fn authorization_server_metadata_urls(issuer: &Url) -> Vec<String> {
    let mut urls = Vec::new();
    let Ok(origin) = canonical_origin(issuer) else {
        return urls;
    };
    let path = issuer.path().trim_end_matches('/');
    if !path.is_empty() && path != "/" {
        urls.push(format!("{origin}/.well-known/oauth-authorization-server{path}"));
        urls.push(format!("{origin}/.well-known/openid-configuration{path}"));
        urls.push(format!("{origin}{path}/.well-known/openid-configuration"));
    } else {
        urls.push(format!("{origin}/.well-known/oauth-authorization-server"));
        urls.push(format!("{origin}/.well-known/openid-configuration"));
    }
    urls
}

async fn read_limited_text(response: reqwest::Response) -> Result<String, String> {
    let bytes = response
        .bytes()
        .await
        .map_err(|e| format!("Failed reading OAuth response: {e}"))?;
    if bytes.len() > MAX_HTTP_BODY_BYTES {
        return Err("OAuth server response exceeded size limit".to_owned());
    }
    String::from_utf8(bytes.to_vec())
        .map_err(|_| "OAuth server returned non-UTF-8 response".to_owned())
}

async fn fetch_json<T: for<'de> Deserialize<'de>>(
    client: &reqwest::Client,
    url_raw: &str,
) -> Option<T> {
    let parsed = validate_oauth_url(url_raw, "OAuth metadata").ok()?;
    ensure_url_network_safe(&parsed, "OAuth metadata").await.ok()?;
    let resp = client
        .get(parsed.as_str())
        .header(reqwest::header::ACCEPT, "application/json")
        .send()
        .await
        .ok()?;
    if !resp.status().is_success() {
        return None;
    }
    let text = read_limited_text(resp).await.ok()?;
    serde_json::from_str::<T>(&text).ok()
}

pub(super) async fn discover_metadata(
    client: &reqwest::Client,
    server_url_raw: &str,
) -> Result<DiscoveredOAuthMetadata, String> {
    let server_url = validate_oauth_url(server_url_raw, "MCP server")?;
    ensure_url_network_safe(&server_url, "MCP server").await?;
    let mut hinted_prm: Option<String> = None;

    if let Ok(probe) = client
        .get(server_url.as_str())
        .header(reqwest::header::ACCEPT, "application/json")
        .send()
        .await
    {
        for header_val in probe.headers().get_all(reqwest::header::WWW_AUTHENTICATE) {
            if let Ok(text) = header_val.to_str() {
                if let Some(found) = parse_www_authenticate_resource_metadata(text) {
                    hinted_prm = Some(found);
                    break;
                }
            }
        }
    }

    let mut prm: Option<ProtectedResourceMetadataDoc> = None;
    for candidate in protected_resource_metadata_urls(&server_url, hinted_prm.as_deref()) {
        if let Some(doc) = fetch_json::<ProtectedResourceMetadataDoc>(client, &candidate).await {
            prm = Some(doc);
            break;
        }
    }

    let (resource, issuer_url, prm_scopes) = if let Some(doc) = prm {
        let resource = doc
            .resource
            .as_deref()
            .and_then(|r| validate_oauth_url(r, "resource").ok())
            .map(|u| u.to_string())
            .unwrap_or_else(|| server_url.to_string());
        let issuer = doc
            .authorization_servers
            .iter()
            .find_map(|s| validate_oauth_url(s, "authorization server").ok())
            .unwrap_or_else(|| {
                let origin = canonical_origin(&server_url).unwrap_or_else(|_| server_url.to_string());
                Url::parse(&origin).unwrap_or_else(|_| server_url.clone())
            });
        (resource, issuer, doc.scopes_supported)
    } else {
        let origin = canonical_origin(&server_url)?;
        let issuer = Url::parse(&origin).map_err(|_| "Invalid issuer origin".to_owned())?;
        (server_url.to_string(), issuer, Vec::new())
    };

    let mut as_doc: Option<AuthorizationServerMetadataDoc> = None;
    for candidate in authorization_server_metadata_urls(&issuer_url) {
        if let Some(doc) = fetch_json::<AuthorizationServerMetadataDoc>(client, &candidate).await {
            if doc.authorization_endpoint.is_some() && doc.token_endpoint.is_some() {
                as_doc = Some(doc);
                break;
            }
        }
    }

    let doc = as_doc.ok_or_else(|| {
        "Unable to discover OAuth 2.1 authorization server metadata for this MCP server".to_owned()
    })?;

    let auth_endpoint = validate_oauth_url(
        doc.authorization_endpoint.as_deref().unwrap_or_default(),
        "authorization_endpoint",
    )?;
    let token_endpoint = validate_oauth_url(
        doc.token_endpoint.as_deref().unwrap_or_default(),
        "token_endpoint",
    )?;
    let registration_endpoint = match doc.registration_endpoint.as_deref() {
        Some(raw) if !raw.trim().is_empty() => {
            Some(validate_oauth_url(raw, "registration_endpoint")?.to_string())
        }
        _ => None,
    };
    let revocation_endpoint = match doc.revocation_endpoint.as_deref() {
        Some(raw) if !raw.trim().is_empty() => {
            Some(validate_oauth_url(raw, "revocation_endpoint")?.to_string())
        }
        _ => None,
    };

    let resolved_issuer = match doc.issuer.as_deref() {
        Some(raw) if !raw.trim().is_empty() => validate_oauth_url(raw, "issuer")?.to_string(),
        _ => issuer_url.to_string(),
    };

    let supports_s256 = match &doc.code_challenge_methods_supported {
        Some(methods) => methods.iter().any(|m| m.eq_ignore_ascii_case("S256")),
        None => true,
    };
    if !supports_s256 {
        return Err("Authorization server does not support PKCE S256 (required by OAuth 2.1)".to_owned());
    }

    let scopes_supported = if !prm_scopes.is_empty() {
        prm_scopes
    } else {
        doc.scopes_supported
    };

    Ok(DiscoveredOAuthMetadata {
        resource,
        issuer: resolved_issuer.trim_end_matches('/').to_owned(),
        authorization_endpoint: auth_endpoint.to_string(),
        token_endpoint: token_endpoint.to_string(),
        registration_endpoint,
        revocation_endpoint,
        scopes_supported,
        supports_s256,
        require_iss_param: doc
            .authorization_response_iss_parameter_supported
            .unwrap_or(false),
    })
}

pub(super) fn csprng_bytes(len: usize) -> Result<Vec<u8>, String> {
    let mut buf = vec![0u8; len];
    let mut file = std::fs::File::open("/dev/urandom")
        .map_err(|e| format!("Failed opening /dev/urandom: {e}"))?;
    file.read_exact(&mut buf)
        .map_err(|e| format!("Failed reading random bytes: {e}"))?;
    Ok(buf)
}

pub(super) fn generate_pkce_pair() -> Result<(String, String), String> {
    let verifier = URL_SAFE_NO_PAD.encode(csprng_bytes(32)?);
    let challenge = compute_s256_challenge(&verifier);
    Ok((verifier, challenge))
}

fn compute_s256_challenge(verifier: &str) -> String {
    let digest = Sha256::digest(verifier.as_bytes());
    URL_SAFE_NO_PAD.encode(digest)
}

pub(super) fn build_authorization_url(
    endpoint: &str,
    client_id: &str,
    redirect_uri: &str,
    code_challenge: &str,
    state: &str,
    resource: &str,
    scope: Option<&str>,
) -> Result<String, String> {
    let mut url = validate_oauth_url(endpoint, "authorization_endpoint")?;
    {
        let mut pairs = url.query_pairs_mut();
        pairs.append_pair("response_type", "code");
        pairs.append_pair("client_id", client_id);
        pairs.append_pair("redirect_uri", redirect_uri);
        pairs.append_pair("code_challenge", code_challenge);
        pairs.append_pair("code_challenge_method", "S256");
        pairs.append_pair("state", state);
        pairs.append_pair("resource", resource);
        if let Some(s) = scope.map(str::trim).filter(|s| !s.is_empty()) {
            pairs.append_pair("scope", s);
        }
    }
    Ok(url.to_string())
}

pub(super) async fn register_dynamic_client(
    client: &reqwest::Client,
    registration_endpoint: &str,
    redirect_uri: &str,
    client_name: &str,
) -> Result<DynamicRegistrationResponse, String> {
    let reg_url = validate_oauth_url(registration_endpoint, "registration_endpoint")?;
    ensure_url_network_safe(&reg_url, "registration_endpoint").await?;
    let payload = json!({
        "client_name": client_name,
        "redirect_uris": [redirect_uri],
        "grant_types": ["authorization_code", "refresh_token"],
        "response_types": ["code"],
        "token_endpoint_auth_method": "none"
    });
    let body = serde_json::to_string(&payload)
        .map_err(|e| format!("Failed serializing DCR request: {e}"))?;
    let resp = client
        .post(reg_url.as_str())
        .header(reqwest::header::CONTENT_TYPE, "application/json")
        .header(reqwest::header::ACCEPT, "application/json")
        .body(body)
        .send()
        .await
        .map_err(|e| format!("Dynamic client registration failed: {e}"))?;
    let status = resp.status();
    let text = read_limited_text(resp).await?;
    if !status.is_success() {
        return Err(format!(
            "Dynamic client registration rejected ({status}): {}",
            extract_oauth_error(&text)
        ));
    }
    let parsed: DynamicRegistrationResponse = serde_json::from_str(&text)
        .map_err(|_| "Invalid dynamic client registration response".to_owned())?;
    if parsed.client_id.trim().is_empty() {
        return Err("Dynamic client registration returned empty client_id".to_owned());
    }
    Ok(parsed)
}

fn extract_oauth_error(body: &str) -> String {
    if let Ok(val) = serde_json::from_str::<Value>(body) {
        let code = val.get("error").and_then(Value::as_str).unwrap_or("");
        let desc = val
            .get("error_description")
            .and_then(Value::as_str)
            .unwrap_or("");
        if !code.is_empty() && !desc.is_empty() {
            return format!("{code}: {desc}");
        }
        if !desc.is_empty() {
            return desc.to_owned();
        }
        if !code.is_empty() {
            return code.to_owned();
        }
    }
    let trimmed = body.trim();
    if trimmed.len() > 160 {
        format!("{}...", &trimmed[..160])
    } else if trimmed.is_empty() {
        "unknown OAuth error".to_owned()
    } else {
        trimmed.to_owned()
    }
}

fn encode_form_body(params: &[(&str, &str)]) -> String {
    let mut encoder = url::form_urlencoded::Serializer::new(String::new());
    for (k, v) in params {
        encoder.append_pair(k, v);
    }
    encoder.finish()
}

pub(super) async fn post_token_form(
    client: &reqwest::Client,
    token_endpoint: &str,
    params: &[(&str, &str)],
) -> Result<TokenEndpointResponse, String> {
    let token_url = validate_oauth_url(token_endpoint, "token_endpoint")?;
    ensure_url_network_safe(&token_url, "token_endpoint").await?;
    let resp = client
        .post(token_url.as_str())
        .header(
            reqwest::header::CONTENT_TYPE,
            "application/x-www-form-urlencoded",
        )
        .header(reqwest::header::ACCEPT, "application/json")
        .body(encode_form_body(params))
        .send()
        .await
        .map_err(|e| format!("Token request failed: {e}"))?;
    let status = resp.status();
    let text = read_limited_text(resp).await?;
    if !status.is_success() {
        return Err(format!(
            "Token endpoint error ({status}): {}",
            extract_oauth_error(&text)
        ));
    }
    let parsed: TokenEndpointResponse = serde_json::from_str(&text)
        .map_err(|_| "Invalid JSON from OAuth token endpoint".to_owned())?;
    if parsed.access_token.trim().is_empty() {
        return Err("Token endpoint returned empty access_token".to_owned());
    }
    Ok(parsed)
}

/// RFC 7009 OAuth 2.0 Token Revocation.
pub(super) async fn revoke_token(
    client: &reqwest::Client,
    revocation_endpoint: &str,
    token: &str,
    token_type_hint: Option<&str>,
    client_id: &str,
    client_secret: Option<&str>,
) -> Result<(), String> {
    let revoke_url = validate_oauth_url(revocation_endpoint, "revocation_endpoint")?;
    ensure_url_network_safe(&revoke_url, "revocation_endpoint").await?;
    let mut params: Vec<(&str, &str)> = vec![("token", token), ("client_id", client_id)];
    if let Some(hint) = token_type_hint.map(str::trim).filter(|s| !s.is_empty()) {
        params.push(("token_type_hint", hint));
    }
    if let Some(secret) = client_secret.map(str::trim).filter(|s| !s.is_empty()) {
        params.push(("client_secret", secret));
    }
    let resp = client
        .post(revoke_url.as_str())
        .header(
            reqwest::header::CONTENT_TYPE,
            "application/x-www-form-urlencoded",
        )
        .body(encode_form_body(&params))
        .send()
        .await
        .map_err(|e| format!("Token revocation request failed: {e}"))?;
    if resp.status().is_success() {
        Ok(())
    } else {
        let status = resp.status();
        let text = read_limited_text(resp).await.unwrap_or_default();
        Err(format!(
            "Token revocation rejected ({status}): {}",
            extract_oauth_error(&text)
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_rfc9728_www_authenticate_resource_metadata() {
        let header = r#"Bearer realm="mcp", resource_metadata="https://mcp.example.com/.well-known/oauth-protected-resource/v1""#;
        assert_eq!(
            parse_www_authenticate_resource_metadata(header).as_deref(),
            Some("https://mcp.example.com/.well-known/oauth-protected-resource/v1")
        );
    }

    #[test]
    fn builds_path_aware_and_root_discovery_urls() {
        let server = Url::parse("https://mcp.example.com/api/v1/mcp").unwrap();
        let prm = protected_resource_metadata_urls(&server, None);
        assert_eq!(
            prm,
            vec![
                "https://mcp.example.com/.well-known/oauth-protected-resource/api/v1/mcp",
                "https://mcp.example.com/.well-known/oauth-protected-resource",
            ]
        );

        let issuer = Url::parse("https://auth.example.com/tenant1").unwrap();
        let as_urls = authorization_server_metadata_urls(&issuer);
        assert_eq!(
            as_urls,
            vec![
                "https://auth.example.com/.well-known/oauth-authorization-server/tenant1",
                "https://auth.example.com/.well-known/openid-configuration/tenant1",
                "https://auth.example.com/tenant1/.well-known/openid-configuration",
            ]
        );
    }

    #[test]
    fn computes_rfc7636_s256_challenge_vector() {
        let verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
        assert_eq!(
            compute_s256_challenge(verifier),
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        );
    }

}
