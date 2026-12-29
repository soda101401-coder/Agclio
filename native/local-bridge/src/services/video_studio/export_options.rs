use serde::Deserialize;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct ExportBody {
    #[serde(default)]
    pub(super) version: Option<u32>,
    #[serde(default = "default_resolution")]
    pub(super) resolution: String,
    #[serde(default = "default_true")]
    pub(super) include_srt: bool,
    #[serde(default)]
    pub(super) ai_interpolation: bool,
    #[serde(default)]
    pub(super) wait_seconds: Option<u64>,
}

fn default_resolution() -> String {
    "1080p".to_owned()
}

fn default_true() -> bool {
    true
}
