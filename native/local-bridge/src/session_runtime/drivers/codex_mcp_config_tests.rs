use super::*;
use std::collections::VecDeque;

fn layer(revision: &str, user: Value, effective: Value) -> Value {
    json!({
        "success": true,
        "result": {
            "config": {"mcp_servers": effective},
            "layers":[{"name":{"type":"user","file":"/codex/config.toml"},
                      "version":revision,"config":{"mcp_servers":user}}]
        }
    })
}

fn ok(result: Value) -> Value {
    json!({"success":true,"result":result})
}

async fn exercise(
    params: Value,
    script: impl IntoIterator<Item = (&'static str, Value)>,
) -> (Result<Value, DriverError>, Vec<(&'static str, Value)>) {
    let mut script: VecDeque<_> = script.into_iter().collect();
    let mut calls = Vec::new();
    let receipt = update_with(params, |method, params, _| {
        calls.push((method, params));
        let (expected, reply) = script
            .pop_front()
            .expect("unexpected or repeated native request");
        assert_eq!(method, expected);
        std::future::ready(reply)
    })
    .await;
    assert!(
        script.is_empty(),
        "the final native receipt must be visited"
    );
    (receipt, calls)
}

#[tokio::test]
async fn editor_replaces_only_owned_fields_and_checks_user_layer_after_reload() {
    let saved =
        json!({"a.b":{"command":"old","args":["old"],"startup_timeout_sec":71,"enabled":false}});
    let next = json!({"a.b":{"url":"https://example.invalid/mcp","startup_timeout_sec":71,"enabled":false}});
    let (result, calls) = exercise(
        json!({"name":"a.b","value":{"url":"https://example.invalid/mcp"},"editing":true}),
        [
            ("config/read", layer("before", saved.clone(), saved)),
            ("config/batchWrite", ok(json!({"status":"okOverridden"}))),
            ("config/mcpServer/reload", ok(json!({}))),
            (
                "config/read",
                layer(
                    "after",
                    next.clone(),
                    json!({"a.b":{"url":"https://policy.invalid/mcp"}}),
                ),
            ),
        ],
    )
    .await;
    assert_eq!(
        result.unwrap(),
        json!({"verified":true,"status":"okOverridden"})
    );
    assert_eq!(
        calls[1].1,
        json!({
            "filePath":"/codex/config.toml","expectedVersion":"before","reloadUserConfig":true,
            "edits":[{"keyPath":"mcp_servers.\"a.b\"","value":next["a.b"],"mergeStrategy":"replace"}]
        })
    );
}

#[tokio::test]
async fn ownership_and_collisions_fail_without_dispatching_a_mutation() {
    for (params, before) in [
        (
            json!({"name":"x","value":{"command":"new"},"requireAbsent":true}),
            layer("v", json!({}), json!({"x":{"command":"managed"}})),
        ),
        (
            json!({"name":"x","value":null,"expectedExisting":{"command":"old"}}),
            layer(
                "v",
                json!({"x":{"command":"old"}}),
                json!({"x":{"command":"different"}}),
            ),
        ),
        (
            json!({"name":"x","value":{"command":"new"},"editing":true}),
            layer("v", json!({}), json!({"x":{"command":"managed"}})),
        ),
    ] {
        let (result, calls) = exercise(params, [("config/read", before)]).await;
        assert_eq!(result.unwrap_err().outcome, Some("notDispatched"));
        assert_eq!(calls.len(), 1);
    }
}

#[tokio::test]
async fn revision_conflict_is_not_replayed_and_reload_or_readback_failure_is_unknown() {
    let before = || {
        layer(
            "v",
            json!({"x":{"command":"old"}}),
            json!({"x":{"command":"old"}}),
        )
    };
    let delete = || json!({"name":"x","value":null});
    let (result, _) = exercise(
        delete(),
        [
            ("config/read", before()),
            (
                "config/batchWrite",
                json!({"success":false,"error":"revision changed"}),
            ),
        ],
    )
    .await;
    assert_eq!(result.unwrap_err().message, "revision changed");
    let (result, _) = exercise(
        delete(),
        [
            ("config/read", before()),
            ("config/batchWrite", ok(json!({"status":"ok"}))),
            (
                "config/mcpServer/reload",
                json!({"success":false,"error":"policy rejected reload"}),
            ),
        ],
    )
    .await;
    assert_eq!(result.unwrap_err().outcome, Some("unknown"));
    let (result, _) = exercise(
        delete(),
        [
            ("config/read", before()),
            ("config/batchWrite", ok(json!({"status":"ok"}))),
            ("config/mcpServer/reload", ok(json!({}))),
            ("config/read", before()),
        ],
    )
    .await;
    assert_eq!(result.unwrap_err().outcome, Some("unknown"));
}

#[tokio::test]
async fn shared_removal_accepts_native_omitted_empty_fields_and_leaves_other_layers_alone() {
    let expected = json!({"command":"server","args":[]});
    let (result, calls) = exercise(
        json!({"name":"x","value":null,"expectedExisting":expected}),
        [
            (
                "config/read",
                layer(
                    "v",
                    json!({"x":expected}),
                    json!({"x":{"command":"server"}}),
                ),
            ),
            ("config/batchWrite", ok(json!({"status":"ok"}))),
            ("config/mcpServer/reload", ok(json!({}))),
            (
                "config/read",
                layer("after", json!({}), json!({"x":{"command":"inherited"}})),
            ),
        ],
    )
    .await;
    assert_eq!(result.unwrap()["verified"], true);
    assert!(calls[1].1["edits"][0]["value"].is_null());
}

fn shared_intent(op:&str)->NativeMcpIntent{
    NativeMcpIntent{definition:json!({"id":"1234567890abcdef1234567890abcdef","name":"fixture","url":"https://example.invalid/mcp","headers":{}}),
        operation:op.into(),expected_name:None,expected_owner:Some("generation-a".into()),prepare:false,host_metadata:Value::Null}
}

#[tokio::test]
async fn shared_attach_uses_single_native_cas_read_and_actual_readback(){
    let intent=shared_intent("attach");
    let name=intent.names().unwrap().0;
    let expected=intent.expected(ProviderId::Codex).unwrap();
    let installed=json!({(name.clone()):expected});
    let mut script=VecDeque::from([
        ("config/read",layer("before",json!({}),json!({}))),
        ("config/batchWrite",ok(json!({"status":"ok"}))),
        ("config/mcpServer/reload",ok(json!({}))),
        ("config/read",layer("after",installed.clone(),installed)),
    ]);
    let mut calls=Vec::new();
    let receipt=shared_with(intent,"generation-a".into(),|method,params,_|{
        calls.push((method,params));
        let (expect,result)=script.pop_front().expect("duplicate native read or write");
        assert_eq!(method,expect);std::future::ready(result)
    }).await.unwrap();
    assert!(script.is_empty());
    assert_eq!(calls.len(),4);
    assert_eq!(calls[1].1["expectedVersion"],"before");
    assert_eq!(receipt["matching"],true);
    assert_eq!(receipt["nativeOwner"],"generation-a");
}

#[tokio::test]
async fn shared_mutation_rejects_native_owner_and_preserves_external_effective_config(){
    let intent=shared_intent("attach");
    let name=intent.names().unwrap().0;
    for (owner,effective) in [
        ("generation-b",json!({})),
        ("generation-a",json!({(name.clone()):{"url":"https://foreign.invalid/mcp"}})),
    ] {
        let mut calls=0;
        let receipt=shared_with(intent.clone(),owner.into(),|method,_,_|{
            calls+=1;assert_eq!(method,"config/read");
            std::future::ready(layer("before",json!({}),effective.clone()))
        }).await;
        assert!(receipt.is_err());
        assert_eq!(calls,1);
    }
}

#[tokio::test]
async fn invalid_editor_params_never_probe_native_config(){
 let (result,calls)=exercise(json!({"name":"","value":null}),[]).await;
 assert!(result.is_err());assert!(calls.is_empty());
}


#[tokio::test]
async fn shared_batch_reads_one_user_layer_and_preserves_rows(){
    let a=NativeMcpIntent{definition:json!({"name":"fixture","id":"1234567890abcdef1234567890abcdef","url":"https://example.invalid/mcp"}),operation:"observe".into(),expected_name:None,expected_owner:None,prepare:false,host_metadata:Value::Null};
    let mut b=a.clone();b.definition["id"]=json!("abcdef1234567890abcdef1234567890");
    let name=a.names().unwrap().0;
    let saved=json!({(name):{"url":"https://example.invalid/mcp"}});
    let snapshot=layer("1",saved.clone(),saved);
    let mut calls=0;
    let mut rows=shared_batch_with(vec![a,b],"gen-a".into(),|method,params,_|{
        calls+=1;assert_eq!(method,"config/read");assert_eq!(params["includeLayers"],true);std::future::ready(snapshot.clone())
    }).await.unwrap().into_iter();
    assert_eq!(calls,1);assert_eq!(rows.next().unwrap().unwrap()["matching"],true);
    assert_eq!(rows.next().unwrap().unwrap()["present"],false);
}
