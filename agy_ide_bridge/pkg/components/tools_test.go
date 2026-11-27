package components
import("os";"path/filepath";"testing")
func TestBundleStore(t *testing.T){
 s:=Store{Root:t.TempDir()}
 k:=Key{Name:"node",Target:"linux-arm64",Version:"v1.2.3"}
 d,e:=s.Stage();if e!=nil{t.Fatal(e)}
 if e=os.Mkdir(filepath.Join(d,"bin"),0700);e!=nil{t.Fatal(e)}
 if e=os.WriteFile(filepath.Join(d,"bin","node"),[]byte("binary"),0700);e!=nil{t.Fatal(e)}
 if e=s.Publish(k,d);e!=nil{t.Fatal(e)}
 p,e:=s.Active(k.Name,k.Target);if e!=nil||p!=filepath.Join(s.Root,"node","linux-arm64","v1.2.3","bin","node"){t.Fatalf("%s %v",p,e)}
}
