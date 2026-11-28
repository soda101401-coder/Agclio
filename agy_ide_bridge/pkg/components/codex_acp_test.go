package components

import (
    "archive/tar"
    "compress/gzip"
    "context"
    "os"
    "path/filepath"
    "testing"
)

func TestCodexACPSharedBundle(t *testing.T) {
    root:=t.TempDir()
    archive:=filepath.Join(root,"adapter.tgz")
    f,err:=os.Create(archive);if err!=nil{t.Fatal(err)}
    z:=gzip.NewWriter(f); w:=tar.NewWriter(z)
    entries:=map[string]string{
        "package/package.json":`{"name":"@agentclientprotocol/codex-acp","version":"2.12.1","type":"module","bin":{"codex-acp":"dist/index.js"},"dependencies":{"@openai/codex":"^0.172.0"}}`,
        "package/dist/index.js":"console.log('adapter')",
        "package/LICENSE":"Apache-2.0",
        "package/../../escape":"must not extract",
    }
    for path,data:=range entries{
        if err=w.WriteHeader(&tar.Header{Name:path,Mode:0600,Size:int64(len(data)),Typeflag:tar.TypeReg});err!=nil{t.Fatal(err)}
        if _,err=w.Write([]byte(data));err!=nil{t.Fatal(err)}
    }
    if err=w.Close();err!=nil{t.Fatal(err)}
    if err=z.Close();err!=nil{t.Fatal(err)}
    if err=f.Close();err!=nil{t.Fatal(err)}
    stage:=filepath.Join(root,"release")
    if err=extractCodexACP(context.Background(),toolRelease{version:"2.12.1"},archive,stage);err!=nil{t.Fatal(err)}
    bin:=filepath.Join(stage,"bin","codex-acp")
    if err=requireComponent("codex-acp",bin);err!=nil{t.Fatal(err)}
    if _,err=os.Stat(filepath.Join(root,"escape"));!os.IsNotExist(err){t.Fatal("unexpected archive entry extracted")}
    if err=os.Remove(filepath.Join(stage,"lib","index.mjs"));err!=nil{t.Fatal(err)}
    if requireComponent("codex-acp",bin)==nil{t.Fatal("incomplete bundle accepted")}
}
