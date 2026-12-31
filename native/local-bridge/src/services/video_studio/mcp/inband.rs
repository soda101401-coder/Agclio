use super::*;

// In-process MCP transport uses the same tool catalog, mutation and activity
// handlers as HTTP. Use the same structured result at the transport boundary;
// never route through a second listener or serialize an authentication header.
pub(crate) async fn acp_mcp_message(state: &VideoStudioState, method: &str, params: Value) -> Result<Value, Value> {
    let mut result = match method {
        "server/discover" => json!({
            "supportedVersions":["2026-07-28"], "capabilities":{"tools":{}},
            "_meta":{"io.modelcontextprotocol/serverInfo":{"name":"agclio-video","version":"1.0.0"},
                     "io.modelcontextprotocol/instructions":VIDEO_MCP_INSTRUCTIONS},
            "ttlMs":0,"cacheScope":"private"
        }),
        "tools/list" => json!({"tools":tool_definitions(),"ttlMs":0,"cacheScope":"private"}),
        "tools/call" => {
            CALL_START.scope(std::time::Instant::now(),
                dispatch_tool(state, Value::Null, params["name"].as_str().unwrap_or(""),
                    params["arguments"].clone())).await.result
        }
        _ => return Err(json!({"code":-32601,"message":"MCP method not found"})),
    };
    result["resultType"]=json!("complete");
    Ok(result)
}
