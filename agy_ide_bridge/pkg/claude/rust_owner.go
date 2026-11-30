package claude

import (
    "net/http"
    "os"
    "path/filepath"
    "strings"
)

// Durable per-UUID ownership. The marker is intentionally independent of the
// in-memory manager and survives a Go restart. Never remove it on socket close.
func (m *Manager) rustOwnerRoot() string {
    return filepath.Join(m.HomeDir, ".claude", "agclio-rust-owned-v1")
}

func (m *Manager) rustHandoffEnabled() bool {
    return os.Getenv("AGCLIO_CLAUDE_HANDOFF") == "1"
}

func (m *Manager) rustOwnsSession(id string) bool {
    if !sessionIDRe.MatchString(id) { return false }
    _, err := os.Lstat(filepath.Join(m.rustOwnerRoot(), strings.ToLower(id)))
    // Treat corrupt marker entries or inspection errors as owned, not as a
    // reason to allow a second writer.
    return !os.IsNotExist(err)
}

func (m *Manager) claimRustSession(w http.ResponseWriter, id string) {
    fail := func(message string) {
        writeJSON(w, http.StatusConflict, map[string]interface{}{"success":false,"error":message})
    }
    if !m.rustHandoffEnabled() || !sessionIDRe.MatchString(id) || id != strings.ToLower(id) {
        fail("Managed Rust handoff unavailable")
        return
    }
    m.ownerMu.Lock()
    defer m.ownerMu.Unlock()
    // Match Write's lock. Existing websocket connections can no longer spawn
    // after publication, including connections attached before this request.
    s := m.Session(id)
    s.mu.Lock()
    defer s.mu.Unlock()
    if s.cmd != nil {
        writeJSON(w, http.StatusOK, map[string]interface{}{"success":true,"owner":"go","reason":"live"})
        return
    }
    if m.rustOwnsSession(id) {
        fail("Session already claimed; inspect existing Rust binding")
        return
    }
    // Explicit app send may transfer a stopped Go session. External TUI
    // writers are outside this manager; the user must not resume the same UUID concurrently.
    entries, err := os.ReadDir(m.ProjectsDir())
    if err != nil && !os.IsNotExist(err) {
        fail("Cannot inspect native Claude project directories")
        return
    }
    matches := 0
    for _, project := range entries {
        if !project.IsDir() { continue }
        info, err := os.Lstat(filepath.Join(m.ProjectsDir(), project.Name(), id+".jsonl"))
        if os.IsNotExist(err) { continue }
        if err != nil || !info.Mode().IsRegular() {
            fail("Invalid native session transcript")
            return
        }
        matches++
    }
    if matches > 1 {
        fail("Ambiguous native session transcript")
        return
    }
    if _, pending := m.rewindPoint(id); pending {
        writeJSON(w, http.StatusOK, map[string]interface{}{"success":true,"owner":"go","reason":"pending_rewind"})
        return
    }
    root := m.rustOwnerRoot()
    if err := os.MkdirAll(root, 0700); err != nil {
        fail("Cannot create Rust ownership directory")
        return
    }
    info, err := os.Lstat(root)
    if err != nil || !info.IsDir() {
        fail("Invalid Rust ownership directory")
        return
    }
    if err := os.Mkdir(filepath.Join(root, id), 0700); err != nil {
        fail("Rust ownership not published")
        return
    }
    dir, err := os.Open(root)
    if err != nil {
        fail("Rust ownership durability unconfirmed")
        return
    }
    err = dir.Sync()
    _ = dir.Close()
    if err != nil {
        fail("Rust ownership durability unconfirmed")
        return
    }
    writeJSON(w, http.StatusOK, map[string]interface{}{"success":true,"owner":"rust","id":id})
}
