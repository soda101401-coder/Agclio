use std::{fs, io, path::Path};

const RETIRED: &str = "0.3.0-rc.2-agclio-exdev1";

// An old test build may still be selected in a guest or present in the shared cache.
// Never recapture it as the upstream npm version, even if its directory was renamed.
pub(in crate::components) fn require_supported(dir: &Path, version: Option<&str>) -> io::Result<()> {
    let generation = dir.ends_with("package")
        && dir
            .parent()
            .and_then(Path::parent)
            .is_some_and(|p| p.ends_with(RETIRED));
    if !generation && !dir.ends_with(RETIRED) && version != Some(RETIRED) {
        match fs::symlink_metadata(dir.join(".agclio-dsh-exdev-preview")) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
            Err(e) => return Err(e),
            Ok(_) => {}
        }
    }
    Err(io::Error::new(
        io::ErrorKind::InvalidData,
        "Retired DSH package; reinstall @deepseek-ai/dsh",
    ))
}
