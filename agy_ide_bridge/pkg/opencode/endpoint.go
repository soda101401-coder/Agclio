package opencode

import (
	"encoding/json"
	"os"
	"path/filepath"
)

// publishEndpoint replaces the private handoff atomically. Callers hold the manager lock.
func (m *Manager) publishEndpoint() error {
	if m.endpointFile == "" {
		return nil
	}
	file, err := os.CreateTemp(filepath.Dir(m.endpointFile), ".opencode-endpoint-*")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	encodeErr := json.NewEncoder(file).Encode(struct {
		Port     int    `json:"port"`
		Password string `json:"password"`
	}{m.port, m.password})
	closeErr := file.Close()
	if encodeErr != nil {
		return encodeErr
	}
	if closeErr != nil {
		return closeErr
	}
	return os.Rename(file.Name(), m.endpointFile)
}

func (m *Manager) clearEndpoint() {
	if m.endpointFile != "" {
		_ = os.Remove(m.endpointFile)
	}
}
