// Package components stores verified executable releases independently of
// runtime roots and caller-owned configuration.
package components

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"
)

type Store struct {
	Root string
}

// Target is the publisher's architecture and ABI variant, including required
// instruction-set qualifiers such as baseline.
type Key struct {
	Name, Target, Version string
}

var segment = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9._+-]{0,127}$`)

func (s Store) Path(key Key) (string, error) {
	if !filepath.IsAbs(s.Root) || !segment.MatchString(key.Name) ||
		!segment.MatchString(key.Target) || !segment.MatchString(key.Version) {
		return "", errors.New("invalid component store or release key")
	}
	return filepath.Join(s.Root, key.Name, key.Target, key.Version, entrypoint(key.Name)), nil
}

func entrypoint(name string) string {
	if spec, ok := sdkPackages[name]; ok { return spec.entrypoint }
	switch name {
	case "node", "go", "bun", "rg", "jq", "fd", "cmake", "ninja", "gradle", "uv", "git", "codex", "codex-acp":
		return filepath.Join("bin", name)
	case "rust":
		return filepath.Join("bin", "rustc")
	case "android-build-tools":
		return filepath.Join("bin", "aapt2")
	case "python":
		return filepath.Join("bin", "python3.12")
	case "java":
		return filepath.Join("bin", "java")
	default:
		return name
	}
}

func (s Store) releaseDir(key Key) (string, error) {
	if _, err := s.Path(key); err != nil { return "", err }
	return filepath.Join(s.Root, key.Name, key.Target, key.Version), nil
}

func (s Store) Stage() (string, error) {
	if !filepath.IsAbs(s.Root) {
		return "", errors.New("invalid component store root")
	}
	if err := os.MkdirAll(s.Root, 0700); err != nil {
		return "", err
	}
	return os.MkdirTemp(s.Root, ".stage-")
}

func requireExecutable(path string) error {
	entry, err := os.Lstat(path)
	if err != nil {
		return err
	}
	if !entry.Mode().IsRegular() || entry.Mode().Perm()&0100 == 0 {
		return fmt.Errorf("invalid component executable: %s", path)
	}
	return nil
}

// SDK data packages have a regular-file sentinel instead of an executable.
func requireComponent(name, filename string) error {
	if name=="codex-acp" {
		if err:=requireExecutable(filename);err!=nil{return err}
		root:=filepath.Dir(filepath.Dir(filename))
		for _,rel:=range []string{"lib/index.mjs","lib/codex-version"}{
			p:=filepath.Join(root,rel)
			info,err:=os.Lstat(p);if err!=nil{return err}
			if !info.Mode().IsRegular()||info.Size()==0{return fmt.Errorf("invalid Codex ACP resource: %s",rel)}
		}
		return nil
	}
	if _, ok := sdkPackages[name]; !ok { return requireExecutable(filename) }
	entry, err := os.Lstat(filename)
	if err != nil { return err }
	if !entry.Mode().IsRegular() || entry.Size() == 0 { return fmt.Errorf("invalid SDK resource: %s", filename) }
	return nil
}

func (s Store) Active(name, target string) (string, error) {
	parent, err := s.releaseDir(Key{Name: name, Target: target, Version: "unused"})
	if err != nil {
		return "", err
	}
	active, err := os.ReadFile(filepath.Join(filepath.Dir(parent), "active"))
	if err != nil {
		return "", err
	}
	path, err := s.Path(Key{Name: name, Target: target, Version: strings.TrimSpace(string(active))})
	if err != nil {
		return "", err
	}
	return path, requireComponent(name, path)
}

// Activate changes the version selected for new launches. Existing paths
// stay usable by already-bound sessions.
func (s Store) Activate(key Key) error {
	path, err := s.Path(key)
	if err != nil {
		return err
	}
	if err := requireComponent(key.Name, path); err != nil {
		return err
	}
	release, err := s.releaseDir(key)
	if err != nil { return err }
	parent := filepath.Dir(release)
	index, err := os.CreateTemp(parent, ".active-")
	if err != nil {
		return err
	}
	defer os.Remove(index.Name())
	_, writeErr := index.WriteString(key.Version + "\n")
	if err := errors.Join(writeErr, index.Close()); err != nil {
		return err
	}
	return os.Rename(index.Name(), filepath.Join(parent, "active"))
}

// Publish accepts only a staged release whose executable has been verified by
// the installer. The rename publishes it on the same filesystem as the index.
func (s Store) Publish(key Key, stage string) error {
	path, err := s.Path(key)
	if err != nil {
		return err
	}
	if filepath.Dir(stage) != s.Root || !strings.HasPrefix(filepath.Base(stage), ".stage-") {
		return errors.New("invalid component staging directory")
	}
	if err := requireComponent(key.Name, filepath.Join(stage, entrypoint(key.Name))); err != nil {
		return err
	}
	parent, err := s.releaseDir(key)
	if err != nil { return err }
	if err := os.MkdirAll(filepath.Dir(parent), 0700); err != nil {
		return err
	}
	if err := os.Rename(stage, parent); err != nil {
		if existing := requireComponent(key.Name, path); existing != nil {
			return err
		}
	}
	return s.Activate(key)
}
