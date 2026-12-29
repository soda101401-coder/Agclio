//! Shared native tool description for workspace Skill authoring, not a catalog.
use serde_json::{json,Value};

pub(crate) fn authored_skill_spec() -> Value {
    json!({"name":"agclio_extension","description":"Manage self-authored workspace Skills. Inspect/install a relative local Skill directory or ZIP (or simple SKILL.md markdown); list/read actual installed workspace Skills. No script execution or replacement of existing Skills.",
        "inputSchema":{"type":"object","properties":{
            "action":{"type":"string","enum":["list","read","inspect","install"]},
            "id":{"type":"string","description":"Installed Skill ID for read"},
            "sourcePath":{"type":"string","description":"Relative Skill directory or ZIP in this workspace"},
            "markdown":{"type":"string","description":"Self-authored SKILL.md text including frontmatter"},
            "paths":{"type":"array","items":{"type":"string"},"description":"Optional selected paths from inspect"}
        },"required":["action"],"additionalProperties":false}})
}
