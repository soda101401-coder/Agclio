package components

import (
 "archive/zip"
 "bytes"
 "context"
 "os"
 "path/filepath"
 "testing"
)

func TestPortableCatalogAndLayout(t *testing.T) {
 for _,name:=range []string{"node","go","python","java","bun","rg","jq","fd","uv","cmake","ninja","gradle","git","rust","android-build-tools"} {
  if !knownTool(name){t.Fatal(name)}
  if filepath.Dir(entrypoint(name))!="bin"{t.Fatal(entrypoint(name))}
 }
 if knownTool("unknown")||knownTool("../node"){t.Fatal("unsupported source accepted")}
}
func TestBunZipIgnoresUnrelatedEntries(t *testing.T){
 root:=t.TempDir()
 file,err:=os.Create(filepath.Join(root,"bun.zip"));if err!=nil{t.Fatal(err)}
 z:=zip.NewWriter(file)
 for _,name:=range []string{"../../escape","bun-linux-aarch64/bun"}{
  w,e:=z.Create(name);if e!=nil{t.Fatal(e)};if _,e=w.Write([]byte("fixture"));e!=nil{t.Fatal(e)}
 }
 if err=z.Close();err!=nil{t.Fatal(err)};if err=file.Close();err!=nil{t.Fatal(err)}
 stage:=filepath.Join(root,"stage");if err=os.Mkdir(stage,0700);err!=nil{t.Fatal(err)}
 if err=extractTool(context.Background(),"bun",toolRelease{prefix:"bun-linux-aarch64"},file.Name(),stage);err!=nil{t.Fatal(err)}
 b,err:=os.ReadFile(filepath.Join(stage,"bin","bun"));if err!=nil||!bytes.Equal(b,[]byte("fixture")){t.Fatalf("%s %v",b,err)}
 if _,err=os.Stat(filepath.Join(root,"escape"));!os.IsNotExist(err){t.Fatal("unexpected file")}
}
