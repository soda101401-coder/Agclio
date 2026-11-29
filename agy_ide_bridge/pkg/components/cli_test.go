package components

import (
	"context"
	"encoding/binary"
	"os"
	"path/filepath"
	"testing"
)

func fakeCLI(t *testing.T, path string, machine uint16, interpreter string) {
	t.Helper()
	// A minimal little-endian ELF64 program header. Never execute it.
	b:=make([]byte,120+len(interpreter)+1)
	copy(b,[]byte{0x7f,'E','L','F',2,1,1})
	binary.LittleEndian.PutUint16(b[16:],2)
	binary.LittleEndian.PutUint16(b[18:],machine)
	binary.LittleEndian.PutUint32(b[20:],1)
	binary.LittleEndian.PutUint64(b[32:],64)
	binary.LittleEndian.PutUint16(b[52:],64)
	binary.LittleEndian.PutUint16(b[54:],56)
	binary.LittleEndian.PutUint16(b[56:],1)
	if interpreter!="" {
		binary.LittleEndian.PutUint32(b[64:],3)
		binary.LittleEndian.PutUint64(b[72:],120)
		binary.LittleEndian.PutUint64(b[96:],uint64(len(interpreter)+1))
		binary.LittleEndian.PutUint64(b[104:],uint64(len(interpreter)+1))
		copy(b[120:],interpreter)
	}
	if err:=os.WriteFile(path,b,0700);err!=nil{t.Fatal(err)}
}

func TestPortableCLICompatibility(t *testing.T){
	root:=t.TempDir()
	bin:=filepath.Join(root,"agent")
	for _,c:=range []struct{machine uint16; interp string; valid bool}{
		{183,"",true},
		{183,"/lib/ld-linux-aarch64.so.1",true},
		{183,"/system/bin/linker64",false},
		{183,"/lib/ld-musl-aarch64.so.1",false},
		{62,"",false},
	}{
		fakeCLI(t,bin,c.machine,c.interp)
		if got:=validateCliELF(bin)==nil;got!=c.valid{t.Errorf("machine=%d interp=%q valid=%v want=%v",c.machine,c.interp,got,c.valid)}
	}
}

func TestLegacyCLIAdoptionRequiresIdenticalBytes(t *testing.T){
	root:=t.TempDir()
	a,b:=filepath.Join(root,"a"),filepath.Join(root,"b")
	fakeCLI(t,a,183,"")
	fakeCLI(t,b,183,"")
	if same,err:=sameCliPayload(context.Background(),a,b);err!=nil||!same{t.Fatalf("same=%v err=%v",same,err)}
	fakeCLI(t,b,183,"/lib/ld-linux-aarch64.so.1")
	if same,err:=sameCliPayload(context.Background(),a,b);err!=nil||same{t.Fatalf("same=%v err=%v",same,err)}
}

func TestCodexManagedEntrypointKeepsBundleLayout(t *testing.T){
	store:=Store{Root:t.TempDir()}
	key:=Key{Name:"codex",Target:toolTarget,Version:"rust-v1.0.0"}
	stage,err:=store.Stage();if err!=nil{t.Fatal(err)}
	if err=os.Mkdir(filepath.Join(stage,"bin"),0700);err!=nil{t.Fatal(err)}
	fakeCLI(t,filepath.Join(stage,"bin","codex"),183,"")
	if err=store.Publish(key,stage);err!=nil{t.Fatal(err)}
	active,err:=store.Active("codex",toolTarget);if err!=nil{t.Fatal(err)}
	if active!=filepath.Join(store.Root,"codex",toolTarget,key.Version,"bin","codex"){t.Fatal(active)}
}
