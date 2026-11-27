package components

import (
 "context"
 "os"
 "path/filepath"
 "testing"
)

func TestStableRustVersion(t *testing.T){
 got,err:=stableRustVersion("[pkg.cargo]\nversion = \"9.9.9\"\n[pkg.rust]\nversion = \"1.92.0 (hash date)\"\n[pkg.rust.target.aarch64-unknown-linux-gnu]\n")
 if err!=nil||got!="1.92.0"{t.Fatalf("%s %v",got,err)}
 if _,err=stableRustVersion("[pkg.rust]\nversion = \"../bad\"");err==nil{t.Fatal("invalid stable version accepted")}
}
func TestRustPayloadMerge(t *testing.T){
 src,dst:=t.TempDir(),t.TempDir()
 for _,path:=range []string{filepath.Join(src,"bin"),filepath.Join(dst,"bin")}{if err:=os.Mkdir(path,0700);err!=nil{t.Fatal(err)}}
 if err:=os.WriteFile(filepath.Join(src,"bin","cargo"),[]byte("cargo"),0700);err!=nil{t.Fatal(err)}
 if err:=os.WriteFile(filepath.Join(dst,"bin","rustc"),[]byte("rustc"),0700);err!=nil{t.Fatal(err)}
 if err:=mergeRustPayload(context.Background(),src,dst);err!=nil{t.Fatal(err)}
 if err:=requireExecutable(filepath.Join(dst,"bin","cargo"));err!=nil{t.Fatal(err)}
 if err:=os.WriteFile(filepath.Join(src,"bin","rustc"),[]byte("other"),0700);err!=nil{t.Fatal(err)}
 if err:=mergeRustPayload(context.Background(),src,dst);err==nil{t.Fatal("overwrote existing component")}
}
