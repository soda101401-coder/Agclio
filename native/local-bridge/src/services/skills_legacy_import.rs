use super::*;

fn copy_legacy_tree(source: &Path, target: &Path) -> io::Result<()> {
    let meta = fs::symlink_metadata(source)?;
    if meta.file_type().is_symlink() {
        symlink(fs::read_link(source)?, target)?;
    } else if meta.is_dir() {
        fs::create_dir(target)?;
        for entry in fs::read_dir(source)? {
            let entry = entry?;
            copy_legacy_tree(&entry.path(), &target.join(entry.file_name()))?;
        }
    } else if meta.is_file() {
        let mut input = OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(source)?;
        if !input.metadata()?.is_file() { return Err(invalid("Legacy skills changed during import")); }
        let mut output = OpenOptions::new().write(true).create_new(true).open(target)?;
        io::copy(&mut input, &mut output)?;
        output.set_permissions(meta.permissions())?;
        output.sync_all()?;
    } else { return Err(invalid("Unsupported native skill filesystem entry")); }
    Ok(())
}
pub(super) fn exists_entry(path: &Path) -> io::Result<bool> {
    match fs::symlink_metadata(path) {
        Ok(_) => Ok(true),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(e),
    }
}
fn same_legacy_tree(left: &Path, right: &Path) -> io::Result<bool> {
    let l = fs::symlink_metadata(left)?;
    let r = fs::symlink_metadata(right)?;
    if l.file_type().is_symlink() && r.file_type().is_symlink() {
        return Ok(fs::read_link(left)? == fs::read_link(right)?);
    }
    if l.is_dir() && r.is_dir() {
        let a = fs::read_dir(left)?.map(|e| e.map(|e| e.file_name())).collect::<io::Result<std::collections::BTreeSet<_>>>()?;
        let b = fs::read_dir(right)?.map(|e| e.map(|e| e.file_name())).collect::<io::Result<std::collections::BTreeSet<_>>>()?;
        if a != b { return Ok(false); }
        for item in a { if !same_legacy_tree(&left.join(&item), &right.join(&item))? { return Ok(false); } }
        return Ok(true);
    }
    if !l.is_file() || !r.is_file() || l.len() != r.len() { return Ok(false); }
    let open = |p: &Path| OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(p);
    let (mut a, mut b) = (open(left)?, open(right)?);
    let mut x = [0u8; 8192]; let mut y = [0u8; 8192];
    let mut remaining = l.len();
    while remaining > 0 {
        let n = remaining.min(x.len() as u64) as usize;
        a.read_exact(&mut x[..n])?; b.read_exact(&mut y[..n])?;
        if x[..n] != y[..n] { return Ok(false); }
        remaining -= n as u64;
    }
    Ok(a.read(&mut x[..1])? == 0 && b.read(&mut y[..1])? == 0)
}
pub(super) fn import_default_skills(old: &Layout, new: &Layout, container: &str) -> io::Result<()> {
    let marker_dir = checked_dir(&new.home, &Path::new("runtime-skills").join(container), true)?;
    let marker = marker_dir.join(".managed-skills-import-v3");
    if exists_entry(&marker)? { return Ok(()); }
    archive::recover(old, "shared")?;
    archive::recover(new, "shared")?;
    let destination = dir(new, "shared", true)?;
    let legacy = dir(old, "shared", false)?;
    if !exists_entry(&legacy)? {
        OpenOptions::new().write(true).create_new(true).open(marker)?.sync_all()?;
        return Ok(());
    }
    for entry in fs::read_dir(&legacy)? {
        let entry = entry?;
        let Some(id) = entry.file_name().to_str().map(str::to_owned) else { continue; };
        if !valid_id(&id) || !entry.file_type()?.is_dir() ||
            !fs::symlink_metadata(entry.path().join("SKILL.md")).is_ok_and(|m| m.is_file()) { continue; }
        let target = destination.join(&id);
        if exists_entry(&target)? {
            if !same_legacy_tree(&entry.path(), &target)? {
                return Err(invalid("Conflicting legacy and profile skill; existing data preserved"));
            }
        } else {
            let stage = tempfile::tempdir_in(&destination)?;
            let staged = stage.path().join("skill");
            copy_legacy_tree(&entry.path(), &staged)?;
            if !same_legacy_tree(&entry.path(), &staged)? { return Err(invalid("Legacy skill copy verification failed")); }
            archive::publish(&staged, &target, false)?;
        }
        for agent in AGENTS {
            if !owned_link(old, agent, &id)? { continue; }
            let old_link = dir(old, agent, false)?.join(&id);
            let native = dir(new, agent, true)?;
            let link = native.join(&id);
            if owned_link(new, agent, &id)? { continue; }
            if exists_entry(&link)? {
                // Only rebase an exact copy of our former managed link. Never
                // remove or replace an unrelated native skill or user symlink.
                if !fs::symlink_metadata(&link)?.file_type().is_symlink() || fs::read_link(&link)? != fs::read_link(&old_link)? {
                    return Err(invalid("Conflicting private native skill; existing data preserved"));
                }
                let stage = tempfile::tempdir_in(&native)?;
                let staged = stage.path().join("link");
                symlink(guest_path(new,"shared")?.join(&id), &staged)?;
                archive::publish(&staged, &link, true)?;
            } else { assign(new, agent, &id, true)?; }
        }
    }
    OpenOptions::new().write(true).create_new(true).open(marker)?.sync_all()?;
    Ok(())
}
