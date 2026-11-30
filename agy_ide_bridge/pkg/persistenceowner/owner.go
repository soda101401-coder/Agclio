// Package persistenceowner provides the legacy service's lifetime ownership
// of an existing HOME. It interoperates with the Rust persistence flock.
package persistenceowner

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"syscall"
)

func exists(path string) (bool, error) {
	_, err := os.Lstat(path)
	if os.IsNotExist(err) {
		return false, nil
	}
	return err == nil, err
}

func Acquire(home string) (*os.File, error) {
	if home == "" {
		return nil, errors.New("missing persistence HOME")
	}
	root, err := filepath.EvalSymlinks(home)
	if err != nil {
		return nil, err
	}
	root, err = filepath.Abs(root)
	if err != nil {
		return nil, err
	}
	dir := filepath.Join(root, ".antigem_bridge")
	if err := os.Mkdir(dir, 0700); err != nil && !os.IsExist(err) {
		return nil, err
	}
	fi, err := os.Lstat(dir)
	if err != nil || !fi.IsDir() {
		return nil, errors.New("invalid persistence directory")
	}
	path := filepath.Join(dir, ".rust-persistence.lock")
	f, err := os.OpenFile(path, os.O_CREATE|os.O_RDWR|syscall.O_NOFOLLOW, 0600)
	if err != nil {
		return nil, err
	}
	ok := false
	defer func() {
		if !ok {
			_ = f.Close()
		}
	}()
	fi, err = f.Stat()
	if err != nil || !fi.Mode().IsRegular() {
		return nil, errors.New("invalid persistence lock")
	}
	if err := syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		return nil, fmt.Errorf("persistence HOME already owned: %w", err)
	}
	// Old Go cannot safely replay a partially applied Rust transaction.
	if pending, err := exists(filepath.Join(dir, ".rust-persistence-transaction.json")); err != nil || pending {
		return nil, errors.New("Rust persistence transaction requires recovery")
	}
	projects := filepath.Join(dir, "checkpoints", "projects")
	entries, err := os.ReadDir(projects)
	if err != nil && !os.IsNotExist(err) {
		return nil, err
	}
	for _, entry := range entries {
		if entry.Type()&os.ModeSymlink != 0 {
			return nil, errors.New("redirected checkpoint project")
		}
		if !entry.IsDir() {
			continue
		}
		if pending, err := exists(filepath.Join(projects, entry.Name(), "pending-delete.json")); err != nil || pending {
			return nil, errors.New("Rust checkpoint deletion requires recovery")
		}
	}
	ok = true
	return f, nil
}
