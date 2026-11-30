package hub

import (
	"errors"
	"os"
	"path/filepath"
	"syscall"
)

// AcquireManagedOwner uses the same private file lock as Rust HubManager.
// Only app-managed local launches supply directory; remote Go deployments
// retain their existing behavior. Keep the descriptor for the bridge lifetime,
// including installation monitoring and shutdown of its Hub child.
func AcquireManagedOwner(directory string) (*os.File, error) {
	if !filepath.IsAbs(directory) || filepath.Clean(directory) != directory {
		return nil, errors.New("invalid Hub owner directory")
	}
	real, err := filepath.EvalSymlinks(directory)
	if err != nil || real != directory {
		return nil, errors.New("Hub owner directory is redirected")
	}
	info, err := os.Lstat(directory)
	if err != nil {
		return nil, err
	}
	stat, ok := info.Sys().(*syscall.Stat_t)
	if !ok || !info.IsDir() || info.Mode().Perm()&0077 != 0 || stat.Uid != uint32(os.Geteuid()) {
		return nil, errors.New("Hub owner directory is not private")
	}
	file, err := os.OpenFile(filepath.Join(directory, "hub-owner.lock"),
		os.O_RDWR|os.O_CREATE|syscall.O_NOFOLLOW|syscall.O_CLOEXEC, 0600)
	if err != nil {
		return nil, err
	}
	info, err = file.Stat()
	if err != nil {
		file.Close()
		return nil, err
	}
	stat, ok = info.Sys().(*syscall.Stat_t)
	if !ok || !info.Mode().IsRegular() || info.Mode().Perm()&0077 != 0 ||
		stat.Uid != uint32(os.Geteuid()) || stat.Nlink != 1 {
		file.Close()
		return nil, errors.New("invalid Hub owner lock")
	}
	if err := syscall.Flock(int(file.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		file.Close()
		return nil, errors.New("Hub ownership is already held or cannot be confirmed")
	}
	// A retained private image is a recovery blocker, not a reusable binary.
	// Even if an old Rust host died and released flock, its child tree may
	// not have been reaped. Do not launch Go until this is resolved.
	if _, err := os.Lstat(filepath.Join(directory, "agy-hub")); !os.IsNotExist(err) {
		file.Close()
		return nil, errors.New("Rust Hub recovery is unconfirmed")
	}
	return file, nil
}
