//! Connector accounts, session targets, schedules, and account notices.

use super::super::dsh::localized_text;
use super::super::{obj_bool, obj_str};
use super::{non_empty_str, obj_i64};
use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshConnectorButton {
    pub label: String,
    pub command_kind: String,
    pub operation: Option<String>,
    pub primary: bool,
    pub confirm_title: Option<String>,
    pub confirm_body: Option<String>,
    pub confirm_label: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshConnectorOperation {
    pub id: String,
    pub kind: Option<String>,
    pub phase: Option<String>,
    pub authorization_url: Option<String>,
    pub cancellable: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshConnectorAccount {
    pub key: String,
    pub package_name: String,
    pub phase: String,
    pub status_text: String,
    pub badge: Option<String>,
    pub detail: Option<String>,
    pub buttons: Vec<DshConnectorButton>,
    pub operation: Option<DshConnectorOperation>,
    pub failure_text: Option<String>,
    pub notice_text: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshSessionRefCandidate {
    pub session_id: String,
    pub title: String,
    pub mention: String,
    pub cwd: Option<String>,
    pub same_workspace: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshScheduleEntry {
    pub id: String,
    pub kind: String,
    pub title: String,
    pub prompt: String,
    pub status: String,
    pub summary: String,
    pub scheduled_at: Option<String>,
    pub target_kind: String,
    pub target_session_id: Option<String>,
    pub execution_active: bool,
    pub last_delivered_at: Option<String>,
    pub updated_at: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshScheduleDelivery {
    pub scheduled_at: String,
    pub delivered_at: String,
    pub message_id: String,
    pub target_session_id: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshAccountNotificationAction {
    pub label: String,
    pub is_primary: bool,
    pub target_type: String,
    pub target_url: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshAccountNotification {
    pub id: String,
    pub title: String,
    pub body: String,
    pub created_at: String,
    pub display_until: Option<String>,
    pub actions: Vec<DshAccountNotificationAction>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshAccountProfile {
    pub id: Option<String>,
    pub name: Option<String>,
    pub contact: Option<String>,
    pub avatar_url: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshAccountWallet {
    pub currency: String,
    pub balance: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshAccountBalance {
    pub recharge: Vec<DshAccountWallet>,
    pub bonus: Vec<DshAccountWallet>,
}
pub fn normalize_connector_accounts(element: &Value) -> Vec<DshConnectorAccount> {
    let arr = match element {
        Value::Array(arr) => arr,
        Value::Object(obj) => match obj.get("accounts").and_then(Value::as_array) {
            Some(arr) => arr,
            None => return Vec::new(),
        },
        _ => return Vec::new(),
    };
    arr.iter()
        .filter_map(|item| {
            let acc = item.as_object()?;
            let key = non_empty_str(acc, "key")?;
            let package_name = non_empty_str(acc, "packageName").unwrap_or_else(|| key.clone());
            let display = acc.get("display").and_then(Value::as_object).unwrap_or(acc);
            let buttons = display
                .get("buttons")
                .and_then(Value::as_array)
                .into_iter()
                .flatten()
                .filter_map(|b_el| {
                    let b = b_el.as_object()?;
                    if let Some(cmd) = b.get("command").and_then(Value::as_object) {
                        let kind = obj_str(cmd, "kind")?.to_owned();
                        let confirm = b.get("confirm").and_then(Value::as_object);
                        Some(DshConnectorButton {
                            label: b.get("label").and_then(localized_text).unwrap_or_else(|| kind.clone()),
                            command_kind: kind,
                            operation: obj_str(cmd, "operation").map(str::to_owned),
                            primary: obj_str(b, "variant") == Some("primary"),
                            confirm_title: confirm.and_then(|c| c.get("title")).and_then(localized_text),
                            confirm_body: confirm.and_then(|c| c.get("body")).and_then(localized_text),
                            confirm_label: confirm.and_then(|c| c.get("label")).and_then(localized_text),
                        })
                    } else {
                        let kind = obj_str(b, "commandKind")?.to_owned();
                        Some(DshConnectorButton {
                            label: b.get("label").and_then(localized_text).unwrap_or_else(|| kind.clone()),
                            command_kind: kind,
                            operation: obj_str(b, "operation").map(str::to_owned),
                            primary: obj_bool(b, "primary") == Some(true),
                            confirm_title: obj_str(b, "confirmTitle").map(str::to_owned),
                            confirm_body: obj_str(b, "confirmBody").map(str::to_owned),
                            confirm_label: obj_str(b, "confirmLabel").map(str::to_owned),
                        })
                    }
                })
                .collect();
            let operation = acc.get("operation").and_then(Value::as_object).and_then(|op| {
                let id = obj_str(op, "id")?.to_owned();
                Some(DshConnectorOperation {
                    id,
                    kind: obj_str(op, "kind").map(str::to_owned),
                    phase: obj_str(op, "phase").map(str::to_owned),
                    authorization_url: non_empty_str(op, "authorizationUrl"),
                    cancellable: obj_bool(op, "cancellable") == Some(true),
                })
            });
            let fail_obj = display
                .get("failure")
                .and_then(Value::as_object)
                .or_else(|| acc.get("failure").and_then(Value::as_object));
            let failure_text = fail_obj
                .and_then(|f| f.get("text"))
                .and_then(localized_text)
                .or_else(|| {
                    acc.get("result")
                        .and_then(Value::as_object)
                        .filter(|r| obj_str(r, "outcome") == Some("failed"))
                        .and_then(|r| obj_str(r, "message"))
                        .map(str::to_owned)
                })
                .or_else(|| obj_str(acc, "failureText").map(str::to_owned));
            Some(DshConnectorAccount {
                key,
                package_name,
                phase: obj_str(display, "phase").unwrap_or("disconnected").to_owned(),
                status_text: display
                    .get("status")
                    .and_then(localized_text)
                    .or_else(|| obj_str(acc, "statusText").map(str::to_owned))
                    .unwrap_or_default(),
                badge: display.get("badge").and_then(localized_text),
                detail: display.get("detail").and_then(localized_text),
                buttons,
                operation,
                failure_text,
                notice_text: acc
                    .get("notice")
                    .and_then(localized_text)
                    .or_else(|| obj_str(acc, "noticeText").map(str::to_owned)),
            })
        })
        .collect()
}

pub fn normalize_session_ref_candidates(element: &Value) -> Vec<DshSessionRefCandidate> {
    let Some(arr) = element.as_array() else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|el| {
            let obj = el.as_object()?;
            let session_id = non_empty_str(obj, "sessionId")?;
            let mention =
                non_empty_str(obj, "mention").unwrap_or_else(|| format!("@session:{session_id}"));
            let title = non_empty_str(obj, "title")
                .unwrap_or_else(|| session_id.chars().take(8).collect());
            Some(DshSessionRefCandidate {
                session_id,
                title,
                mention,
                cwd: non_empty_str(obj, "cwd"),
                same_workspace: obj_bool(obj, "sameWorkspace") == Some(true),
            })
        })
        .collect()
}

pub fn normalize_schedule_entry(element: &Value) -> Option<DshScheduleEntry> {
    let obj = element.as_object()?;
    let id = obj_str(obj, "id")?.to_owned();
    let kind = obj_str(obj, "kind").unwrap_or("every").to_owned();
    let target_obj = obj.get("target").and_then(Value::as_object);
    let last_delivery = obj.get("lastDelivery").and_then(Value::as_object);
    let summary = non_empty_str(obj, "summary").unwrap_or_else(|| match kind.as_str() {
        "daily" => format!("每天 {}", obj_str(obj, "time").unwrap_or(""))
            .trim()
            .to_owned(),
        "every" => {
            let sec = obj_i64(obj, "everySeconds")
                .or_else(|| obj_i64(obj, "every_seconds"))
                .unwrap_or(0);
            if sec >= 3600 && sec % 3600 == 0 {
                format!("每 {} 小时", sec / 3600)
            } else if sec >= 60 && sec % 60 == 0 {
                format!("每 {} 分钟", sec / 60)
            } else if sec > 0 {
                format!("每 {sec} 秒")
            } else {
                "周期任务".to_owned()
            }
        }
        "after" => {
            let sec = obj_i64(obj, "afterSeconds")
                .or_else(|| obj_i64(obj, "after_seconds"))
                .unwrap_or(0);
            if sec >= 60 {
                format!("{} 分钟后（单次）", sec / 60)
            } else {
                format!("{sec} 秒后（单次）")
            }
        }
        "at" => format!(
            "定时：{}",
            obj_str(obj, "scheduledAt")
                .or_else(|| obj_str(obj, "at"))
                .unwrap_or("")
        ),
        "cron" => format!("Cron: {}", obj_str(obj, "expression").unwrap_or("")),
        "rrule" => format!("RRule: {}", obj_str(obj, "rrule").unwrap_or("")),
        _ => kind.clone(),
    });
    Some(DshScheduleEntry {
        id,
        kind,
        title: non_empty_str(obj, "title").unwrap_or_else(|| "未命名定时任务".to_owned()),
        prompt: obj_str(obj, "prompt").unwrap_or("").to_owned(),
        status: obj_str(obj, "status").unwrap_or("active").to_owned(),
        summary,
        scheduled_at: obj_str(obj, "scheduledAt").map(str::to_owned),
        target_kind: target_obj
            .and_then(|t| obj_str(t, "kind"))
            .or_else(|| obj_str(obj, "targetKind"))
            .unwrap_or("new")
            .to_owned(),
        target_session_id: target_obj
            .and_then(|t| obj_str(t, "sessionId"))
            .or_else(|| obj_str(obj, "targetSessionId"))
            .map(str::to_owned),
        execution_active: obj_bool(obj, "executionActive") == Some(true),
        last_delivered_at: last_delivery
            .and_then(|d| obj_str(d, "deliveredAt"))
            .or_else(|| obj_str(obj, "lastDeliveredAt"))
            .map(str::to_owned),
        updated_at: obj_str(obj, "updatedAt").map(str::to_owned),
    })
}

pub fn normalize_schedule_catalog(element: &Value) -> Vec<DshScheduleEntry> {
    let arr = match element {
        Value::Array(arr) => arr,
        Value::Object(obj) => match obj
            .get("items")
            .or_else(|| obj.get("tasks"))
            .and_then(Value::as_array)
        {
            Some(arr) => arr,
            None => return Vec::new(),
        },
        _ => return Vec::new(),
    };
    arr.iter().filter_map(normalize_schedule_entry).collect()
}

pub fn normalize_schedule_cleanup_count(element: &Value) -> Option<i64> {
    let obj = element.as_object()?;
    ["deleted", "deletedCount", "count"]
        .into_iter()
        .find_map(|field| obj_i64(obj, field).filter(|&n| n >= 0))
}

pub fn normalize_schedule_history(element: &Value) -> Vec<DshScheduleDelivery> {
    let arr = match element {
        Value::Array(arr) => arr,
        Value::Object(obj) => match obj
            .get("items")
            .or_else(|| obj.get("deliveries"))
            .and_then(Value::as_array)
        {
            Some(arr) => arr,
            None => return Vec::new(),
        },
        _ => return Vec::new(),
    };
    arr.iter()
        .filter_map(|el| {
            let row = el.as_object()?;
            Some(DshScheduleDelivery {
                scheduled_at: obj_str(row, "scheduledAt").unwrap_or("").to_owned(),
                delivered_at: obj_str(row, "deliveredAt").unwrap_or("").to_owned(),
                message_id: obj_str(row, "messageId").unwrap_or("").to_owned(),
                target_session_id: obj_str(row, "targetSessionId").unwrap_or("").to_owned(),
            })
        })
        .collect()
}

pub fn normalize_account_notifications(element: &Value) -> Vec<DshAccountNotification> {
    let arr = match element {
        Value::Array(arr) => arr,
        Value::Object(obj) => match obj.get("notifications").and_then(Value::as_array) {
            Some(arr) => arr,
            None => return Vec::new(),
        },
        _ => return Vec::new(),
    };
    arr.iter()
        .filter_map(|el| {
            let n = el.as_object()?;
            let id = obj_str(n, "id")?.to_owned();
            let actions = n
                .get("actions")
                .and_then(Value::as_array)
                .into_iter()
                .flatten()
                .filter_map(|a_el| {
                    let a = a_el.as_object()?;
                    let label = obj_str(a, "label")?.to_owned();
                    let target = a.get("target").and_then(Value::as_object);
                    Some(DshAccountNotificationAction {
                        label,
                        is_primary: obj_str(a, "style") == Some("primary")
                            || obj_bool(a, "isPrimary") == Some(true),
                        target_type: target
                            .and_then(|t| obj_str(t, "type"))
                            .or_else(|| obj_str(a, "targetType"))
                            .unwrap_or("dismiss")
                            .to_owned(),
                        target_url: target
                            .and_then(|t| obj_str(t, "url"))
                            .or_else(|| obj_str(a, "targetUrl"))
                            .map(str::to_owned),
                    })
                })
                .collect();
            Some(DshAccountNotification {
                id,
                title: obj_str(n, "title").unwrap_or("").to_owned(),
                body: obj_str(n, "body").unwrap_or("").to_owned(),
                created_at: obj_str(n, "createdAt").unwrap_or("").to_owned(),
                display_until: obj_str(n, "displayUntil").map(str::to_owned),
                actions,
            })
        })
        .collect()
}
