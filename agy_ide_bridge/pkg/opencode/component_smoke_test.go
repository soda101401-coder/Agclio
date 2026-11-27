package opencode

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// Opt-in because this downloads the current official release. It uses an
// isolated home and never signs into a provider or sends a model request.
func TestOfficialComponentSmoke(t *testing.T) {
	if os.Getenv("AGCLIO_OPENCODE_OFFICIAL_SMOKE") != "1" {
		t.Skip("set AGCLIO_OPENCODE_OFFICIAL_SMOKE=1 to exercise the official release")
	}
	root := t.TempDir()
	t.Setenv("HOME", root)
	t.Setenv("AGCLIO_COMPONENTS_DIR", filepath.Join(root, "components"))
	t.Setenv("OPENCODE_DISABLE_MODELS_FETCH", "true")
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
	defer cancel()
	manager := NewManager(root, root, "~/.opencode/bin/opencode")
	t.Cleanup(manager.Stop)
	for _, update := range []bool{false, true} {
		job := &installJob{}
		if err := manager.install(ctx, job, update); err != nil {
			t.Fatalf("update=%v: %v\n%s", update, err, job.Log.String())
		}
		if update && !strings.Contains(job.Log.String(), "Reusing verified OpenCode") {
			t.Fatal("the existing component was not reused")
		}
		t.Log(job.Log.String())
	}
	bin, err := manager.ResolveBinary()
	if err != nil || !strings.HasPrefix(bin, filepath.Join(root, "components")+string(os.PathSeparator)) {
		t.Fatalf("resolve active component: %q: %v", bin, err)
	}
	if err := manager.Ensure(ctx); err != nil {
		t.Fatal(err)
	}
	var info map[string]interface{}
	if err := manager.Call(ctx, "GET", "/api/info", nil, &info); err != nil {
		t.Fatal(err)
	}
}
