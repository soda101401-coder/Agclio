// Package plugins provides Agent Skills management (/api/agent-skills/) and GitHub repository
// download helpers shared across Claude Code, Codex, OpenCode, and Antigravity.
package plugins

import (
	"encoding/json"
	"net/http"
	"regexp"
	"time"
)

const (
	sourceFile   = ".antigem-source.json"
	maxEntries   = 2000
	maxFileBytes = 32 << 20
	maxTotal     = 128 << 20
)

var folderPattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`)

// Manager holds the shared HTTP client used by AgentSkills GitHub fetches.
type Manager struct {
	client *http.Client
}

func NewManager(_ string) *Manager {
	return &Manager{
		client: &http.Client{Timeout: 2 * time.Minute},
	}
}

func writeJSON(w http.ResponseWriter, code int, v interface{}) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}
