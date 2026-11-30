package claude

import (
	"context"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestSandboxBoundaryRejectsSuccessfulNoop(t *testing.T) {
	path := filepath.Join(t.TempDir(), "bwrap")
	if err := os.WriteFile(path, []byte("#!/bin/sh\nexit 0\n"), 0700); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	if err := checkSandboxBoundary(ctx, path); err == nil {
		t.Fatal("helper exit zero without boundary evidence was accepted")
	}
}
