//! The short commands from the former phone CLI, parsed inside the owner's turn.
//! No shell, environment token, temporary screenshot or separate listener.
use serde_json::{Value, json};

pub(super) const HELP: &str = "Use argv strings: display status|start|stop, tree [--filter text] [--since token] [--profile hybrid|siblings|important], status, apps [filter], launch package|name, tap id|x y [--long|--double], type text [--id id] [--append] [--submit], scroll direction [--id id], swipe x1 y1 x2 y2 [--ms n], key name, wait text [--gone] [--ms n], shot [--width n] [--region x y w h], batch JSON [--snapshot token] [--final], drag JSON, annotate JSON, functions [package], execute JSON. For tap/type/scroll/swipe/launch/key use --expect text to verify without a tree, --final to require fresh IDs, or --no-tree for dispatch only. Use action=call for full schemas.";

fn number(s: &str) -> Option<i32> {
    s.parse::<i32>().ok().filter(|v| *v >= 0)
}

fn object(s: &str) -> Option<Value> {
    serde_json::from_str::<Value>(s).ok().filter(Value::is_object)
}

pub(super) fn parse(argv: &Value) -> Option<(&'static str, Value)> {
    let argv = argv.as_array()?.iter().map(Value::as_str).collect::<Option<Vec<_>>>()?;
    let (&cmd, rest) = argv.split_first()?;
    let mut args = json!({});
    let mut tail = rest;
    let tool = match (cmd, rest) {
        ("display", [action]) if matches!(*action, "start" | "stop" | "status") =>
            return Some(("android_display", json!({"action":action}))),
        ("status", []) => "android_get_status",
        ("tree", _) => {
            args["compact"] = json!(true);
            "android_get_ui_tree"
        }
        ("tap", [x, y, options @ ..]) if number(x).is_some() => {
            args = json!({"x":number(x)?, "y":number(y)?});
            tail = options;
            "android_tap"
        }
        ("tap", [id, options @ ..]) if !id.is_empty() && !id.starts_with('-') && number(id).is_none() => {
            args["element_id"] = json!(id);
            tail = options;
            "android_tap"
        }
        ("type" | "wait" | "scroll", [value, options @ ..]) => {
            tail = options;
            if cmd == "scroll" {
                args["direction"] = json!(value);
                "android_scroll"
            } else {
                args["text"] = json!(value);
                if cmd == "type" { "android_type_text" } else { "android_wait_for" }
            }
        }
        ("swipe", [x1, y1, x2, y2, options @ ..]) => {
            args = json!({"x1":number(x1)?, "y1":number(y1)?, "x2":number(x2)?, "y2":number(y2)?});
            tail = options;
            "android_swipe"
        }
        ("shot", _) => "android_screenshot",
        ("batch", [raw, options @ ..]) => {
            let value: Value = serde_json::from_str(raw).ok()?;
            args = if value.is_array() { json!({"steps":value}) } else if value.is_object() { value } else { return None };
            tail = options;
            "android_batch"
        }
        ("key", [key, options @ ..]) => {
            args["key"] = json!(key);
            tail = options;
            "android_press_key"
        }
        ("apps", []) => "android_list_apps",
        ("apps", [q]) => return Some(("android_list_apps", json!({"filter":q}))),
        ("launch", [target, options @ ..]) => {
            args[if target.contains('.') { "package" } else { "name" }] = json!(target);
            tail = options;
            "android_launch_app"
        }
        ("drag", [raw]) => return Some(("android_drag", object(raw)?)),
        ("annotate", [raw]) => return Some(("android_annotate", object(raw)?)),
        ("functions", []) => "app_functions_list",
        ("functions", [pkg]) => return Some(("app_functions_list", json!({"package_name":pkg}))),
        ("execute", [raw]) => return Some(("app_functions_execute", object(raw)?)),
        _ => return None,
    };
    let mut flags = tail.iter().copied();
    while let Some(flag) = flags.next() {
        let (key, value) = match (cmd, flag) {
            ("tree", "--filter") => ("filter", json!(flags.next()?)),
            ("tree", "--profile") => match flags.next()? {
                mode @ ("hybrid" | "siblings" | "important") => ("tree_profile", json!(mode)),
                _ => return None,
            },
            ("tree", "--since") => ("since_snapshot", json!(flags.next()?)),
            ("tap", "--long") if !args["double_tap"].is_boolean() => ("long_press", json!(true)),
            ("tap", "--double") if !args["long_press"].is_boolean() => ("double_tap", json!(true)),
            ("type" | "scroll", "--id") => ("element_id", json!(flags.next()?)),
            ("type", "--append") => ("append", json!(true)),
            ("type", "--submit") => ("submit", json!(true)),
            ("wait", "--gone") => ("gone", json!(true)),
            ("wait", "--ms") => ("timeout_ms", json!(number(flags.next()?)?)),
            ("swipe", "--ms") => ("duration_ms", json!(number(flags.next()?)?)),
            ("shot", "--width") => ("max_width", json!(number(flags.next()?)?)),
            ("shot", "--region") => {
                let mut rect = [0; 4];
                for pixel in &mut rect {
                    *pixel = number(flags.next()?)?;
                }
                ("region", json!(rect))
            }
            ("batch", "--snapshot") => ("snapshot", json!(flags.next()?)),
            ("tap" | "type" | "scroll" | "swipe" | "launch" | "key", "--expect") => {
                let text = flags.next()?;
                if text.trim().is_empty() { return None; }
                ("expected_text", json!(text))
            }
            ("tap" | "type" | "scroll" | "swipe" | "launch" | "key" | "batch", "--final" | "--no-tree") =>
                ("include_final_snapshot", json!(flag == "--final")),
            _ => return None,
        };
        if args.get(key).is_some() || (key == "element_id" && value.as_str()?.trim().is_empty()) {
            return None;
        }
        args[key] = value;
    }
    if cmd == "batch" && (args["snapshot"].as_str()?.trim().is_empty()
        || !(1..=20).contains(&args["steps"].as_array()?.len())) {
        return None;
    }
    Some((tool, args))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn local_arguments_preserve_display_targets_and_literals() {
        assert_eq!(parse(&json!(["tap", "bg42e5", "--double"])),
            Some(("android_tap", json!({"element_id":"bg42e5","double_tap":true}))));
        assert_eq!(parse(&json!(["type", "a b $c", "--id", "e9", "--append"])),
            Some(("android_type_text", json!({"text":"a b $c","element_id":"e9","append":true}))));
        assert_eq!(parse(&json!(["shot","--region","7","8","300","200"])),
            Some(("android_screenshot", json!({"region":[7,8,300,200]}))));
    }

    #[test]
    fn request_only_the_feedback_needed() {
        assert_eq!(parse(&json!(["launch","org.example","--expect","Ready"])),
            Some(("android_launch_app",json!({"package":"org.example","expected_text":"Ready"}))));
        assert_eq!(parse(&json!(["swipe","8","9","8","1","--ms","90","--no-tree"])),
            Some(("android_swipe",json!({"x1":8,"y1":9,"x2":8,"y2":1,"duration_ms":90,"include_final_snapshot":false}))));
        assert!(parse(&json!(["tap","e9","--final","--no-tree"])).is_none());
        assert!(parse(&json!(["scroll","down","--expect"," "])).is_none());
        assert!(parse(&json!(["tree","--no-tree"])).is_none());
    }

    #[test]
    fn display_commands_are_explicit_and_never_toggle() {
        for action in ["start", "stop", "status"] {
            assert_eq!(parse(&json!(["display",action])), Some(("android_display", json!({"action":action}))));
        }
        assert!(parse(&json!(["display","toggle"])).is_none());
        assert!(parse(&json!(["display"])).is_none());
    }

    #[test]
    fn tree_profile_is_explicit_and_preserves_incremental_arguments() {
        assert_eq!(parse(&json!(["tree"])), Some(("android_get_ui_tree", json!({"compact":true}))));
        for mode in ["hybrid", "siblings", "important"] {
            assert_eq!(parse(&json!(["tree","--profile",mode,"--since","s1"])),
                Some(("android_get_ui_tree",json!({"compact":true,"tree_profile":mode,"since_snapshot":"s1"}))));
        }
        assert!(parse(&json!(["tree","--profile","unknown"])).is_none());
        assert!(parse(&json!(["tree","--profile","siblings","--profile","hybrid"])).is_none());
    }

    #[test]
    fn one_batch_uses_the_supplied_snapshot() {
        let steps = json!([{"tool":"android_tap","args":{"element_id":"e2"}}]);
        assert_eq!(parse(&json!(["batch",steps.to_string(),"--snapshot","s1","--final"])),
            Some(("android_batch",json!({"steps":steps,"snapshot":"s1","include_final_snapshot":true}))));
    }

    #[test]
    fn malformed_arguments_never_downgrade_to_other_actions() {
        for bad in [
            json!(["tap","12"]), json!(["tap","e2","--double","--long"]),
            json!(["type","hello","--id",""]), json!(["swipe","0","1","2",3]),
            json!(["batch","[]","--snapshot","s"]), json!(["batch","[{}]"]),
            json!(["live"]), json!(["shell","input"]), json!(["shot","--out","foo"]),
        ] {
            assert!(parse(&bad).is_none());
        }
    }
}
