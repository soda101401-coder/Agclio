package persistenceowner

import (
	"os"
	"path/filepath"
	"testing"
)

func TestExclusiveOwnershipAndPendingRecovery(t *testing.T) {
	home := t.TempDir()
	first, err := Acquire(home)
	if err != nil {
		t.Fatal(err)
	}
	if second, err := Acquire(home); err == nil {
		second.Close()
		t.Fatal("second owner was admitted")
	}
	first.Close()
	journal := filepath.Join(home, ".antigem_bridge", ".rust-persistence-transaction.json")
	if err := os.WriteFile(journal, []byte("[]"), 0600); err != nil {
		t.Fatal(err)
	}
	if second, err := Acquire(home); err == nil {
		second.Close()
		t.Fatal("legacy owner admitted before transaction recovery")
	}
	if err := os.Remove(journal); err != nil {
		t.Fatal(err)
	}
	last, err := Acquire(home)
	if err != nil {
		t.Fatal(err)
	}
	last.Close()
}
