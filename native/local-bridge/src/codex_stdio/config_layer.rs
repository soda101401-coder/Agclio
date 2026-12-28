//! Identify the unique, unprofiled user configuration from an app-server receipt.

use serde_json::Value;

pub(crate) struct UserLayer<'a> {
    pub(crate) file: &'a str,
    pub(crate) version: &'a str,
    pub(crate) config: &'a Value,
}

pub(crate) fn user_layer(response: &Value) -> Option<UserLayer<'_>> {
    let mut layers = response["result"]["layers"]
        .as_array()?
        .iter()
        .filter(|layer| {
            let name = &layer["name"];
            name["type"] == "user"
                && name["profile"].is_null()
                && layer["disabledReason"]
                    .as_str()
                    .is_none_or(|reason| reason.trim().is_empty())
        });
    let layer = layers.next()?;
    if layers.next().is_some() {
        return None;
    }
    Some(UserLayer {
        file: layer["name"]["file"].as_str()?,
        version: layer["version"].as_str()?,
        config: &layer["config"],
    })
}
