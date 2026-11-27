package components

import (
 "context"
 "crypto/sha256"
 "encoding/hex"
 "io"
 "os"
 "path/filepath"
 "testing"
)

func TestToolWorkspaceRecoversOnlyOwnInterruptedFiles(t *testing.T){
 s:=Store{Root:t.TempDir()}
 w,err:=openToolWorkspace(s,"node");if err!=nil{t.Fatal(err)}
 stale:=filepath.Join(s.Root,w.stagePrefix()+"stale")
 other:=filepath.Join(s.Root,".stage-other-agent")
 for _,p:=range []string{stale,other}{if err=os.Mkdir(p,0700);err!=nil{t.Fatal(err)}}
 if _,err=openToolWorkspace(s,"node");err==nil{t.Fatal("concurrent installer allowed")}
 partial:=filepath.Join(w.dir,".partial-stale")
 if err=os.WriteFile(partial,[]byte("partial"),0600);err!=nil{t.Fatal(err)}
 w.close()
 w,err=openToolWorkspace(s,"node");if err!=nil{t.Fatal(err)};defer w.close()
 for _,p:=range []string{partial,stale}{if _,err=os.Stat(p);!os.IsNotExist(err){t.Fatal("orphan retained",p)}}
 if _,err=os.Stat(other);err!=nil{t.Fatal("unrelated stage deleted",err)}
}
func TestToolArchiveReuseAndCacheCleanup(t *testing.T){
 w,err:=openToolWorkspace(Store{Root:t.TempDir()},"node");if err!=nil{t.Fatal(err)};defer w.close()
 b:=[]byte("fixture");sum:=sha256.Sum256(b);sha:=hex.EncodeToString(sum[:])
 cache:=filepath.Join(w.dir,"archive-"+sha)
 if err=os.WriteFile(cache,b,0600);err!=nil{t.Fatal(err)}
 called:=false
 err=downloadAndExtract(context.Background(),w,toolRelease{sha:sha,url:"invalid-url"},io.Discard,func(path string)error{called=true;if path!=cache{t.Fatal(path)};return nil})
 if err!=nil||!called{t.Fatalf("cache not reused: %v",err)}
 if err=w.clearArchives();err!=nil{t.Fatal(err)}
 if _,err=os.Stat(cache);!os.IsNotExist(err){t.Fatal("cache retained")}
}
