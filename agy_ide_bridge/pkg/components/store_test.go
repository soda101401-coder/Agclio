package components

import (
	"os"
	"path/filepath"
	"testing"
)

func TestPublishAndSwitchWithoutChangingOldExecutable(t *testing.T) {
	store := Store{Root: t.TempDir()}
	first := Key{Name: "opencode", Target: "linux-arm64", Version: "1.2.3"}
	next := Key{Name: first.Name, Target: first.Target, Version: "1.2.4"}
	paths := make([]string, 0, 2)
	for _, key := range []Key{first, next} {
		dir, err := store.Stage()
		if err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(dir, key.Name), []byte(key.Version), 0700); err != nil {
			t.Fatal(err)
		}
		if err := store.Publish(key, dir); err != nil {
			t.Fatal(err)
		}
		active, err := store.Active(key.Name, key.Target)
		if err != nil {
			t.Fatal(err)
		}
		paths = append(paths, active)
	}
	for index, key := range []Key{first, next} {
		got, err := os.ReadFile(paths[index])
		if err != nil || string(got) != key.Version {
			t.Fatalf("version %s: %q, %v", key.Version, got, err)
		}
	}
	if _, err := store.Active(first.Name, "linux-arm64-musl"); !os.IsNotExist(err) {
		t.Fatalf("ABI mismatch should miss the active index, got %v", err)
	}
}

func TestBadVersionsCannotEscapeStore(t *testing.T) {
	store := Store{Root: t.TempDir()}
	if _, err := store.Path(Key{Name: "opencode", Target: "linux-arm64", Version: "../other"}); err == nil {
		t.Fatal("expected invalid key")
	}
}
