package opencode

import (
	"errors"
	"os"
	"path/filepath"
	"syscall"
)

// AcquireManagedOwner holds the same lock used by Rust for Termux config
// operations. The managed legacy bridge retains it until its child is stopped.
func AcquireManagedOwner(home string) (*os.File, error) {
	root, err := filepath.EvalSymlinks(home)
	if err != nil {
		return nil, err
	}
	root, err = filepath.Abs(root)
	if err != nil {
		return nil, err
	}
	info, err := os.Lstat(root)
	if err != nil || !info.IsDir() {
		return nil, errors.New("invalid OpenCode HOME")
	}
	stat, ok := info.Sys().(*syscall.Stat_t)
	if !ok || stat.Uid != uint32(os.Geteuid()) {
		return nil, errors.New("invalid OpenCode HOME owner")
	}
	dir := filepath.Join(root, ".antigem_bridge")
	if err := os.Mkdir(dir, 0700); err != nil && !os.IsExist(err) {
		return nil, err
	}
	info, err = os.Lstat(dir)
	if err != nil || !info.IsDir() {
		return nil, errors.New("invalid OpenCode config directory")
	}
	stat, ok = info.Sys().(*syscall.Stat_t)
	if !ok || stat.Uid != uint32(os.Geteuid()) {
		return nil, errors.New("invalid OpenCode config directory owner")
	}
	f, err := os.OpenFile(filepath.Join(dir, ".opencode-owner.lock"),
		os.O_CREATE|os.O_RDWR|syscall.O_NOFOLLOW|syscall.O_CLOEXEC, 0600)
	if err != nil {
		return nil, err
	}
	owned := false
	defer func() {
		if !owned {
			_ = f.Close()
		}
	}()
	info, err = f.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0077 != 0 {
		return nil, errors.New("invalid OpenCode owner lock")
	}
	stat, ok = info.Sys().(*syscall.Stat_t)
	if !ok || stat.Uid != uint32(os.Geteuid()) || stat.Nlink != 1 {
		return nil, errors.New("invalid OpenCode owner lock identity")
	}
	if err := syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		return nil, errors.New("OpenCode config ownership unavailable")
	}
	// Even if flock was released by host death, a native server may still
	// be stopping. Only Rust may retire its durable execution marker.
	if _, err := os.Lstat(filepath.Join(dir, ".opencode-rust-owner.json")); !os.IsNotExist(err) {
		return nil, errors.New("OpenCode Rust service cleanup requires confirmation")
	}
	// Never let Go overwrite an interrupted Rust overlay transaction.
	overlay := filepath.Join(dir, "opencode")
	if info, err := os.Lstat(overlay); err == nil {
		if !info.IsDir() {
			return nil, errors.New("redirected OpenCode overlay")
		}
	} else if !os.IsNotExist(err) {
		return nil, err
	}
	if _, err := os.Lstat(filepath.Join(overlay, ".agclio-config-redo.json")); !os.IsNotExist(err) {
		return nil, errors.New("OpenCode overlay requires Rust recovery")
	}
	owned = true
	return f, nil
}
