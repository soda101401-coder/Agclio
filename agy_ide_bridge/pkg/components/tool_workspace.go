package components

import (
 "context"
 "fmt"
 "io"
 "os"
 "path/filepath"
 "strings"
 "syscall"
)

type contextReader struct { ctx context.Context; r io.Reader }
func (r contextReader) Read(p []byte)(int,error){
 if err:=r.ctx.Err();err!=nil{return 0,err}
 return r.r.Read(p)
}

// Per-tool lock survives independent processes and is released by the kernel
// on kill. Never sweep a generic Store.Stage directory used by Agent installs.
type toolWorkspace struct { root,name,dir string; lock *os.File }

func openToolWorkspace(s Store,name string)(*toolWorkspace,error){
 if !filepath.IsAbs(s.Root)||!knownTool(name){return nil,fmt.Errorf("invalid tool workspace")}
 if err:=os.MkdirAll(s.Root,0700);err!=nil{return nil,err}
 if info,e:=os.Lstat(s.Root);e!=nil||!info.IsDir(){return nil,fmt.Errorf("invalid component root")}
 parent:=filepath.Join(s.Root,".tool-work")
 dir:=filepath.Join(parent,name)
 for _,path:=range []string{parent,dir}{
  if err:=os.Mkdir(path,0700);err!=nil&&!os.IsExist(err){return nil,err}
  if info,e:=os.Lstat(path);e!=nil||!info.IsDir(){return nil,fmt.Errorf("invalid tool cache directory")}
 }
 fd,err:=syscall.Open(filepath.Join(dir,"lock"),syscall.O_CREAT|syscall.O_RDWR|syscall.O_NOFOLLOW|syscall.O_CLOEXEC,0600)
 if err!=nil{return nil,err}
 file:=os.NewFile(uintptr(fd),"tool-lock")
 if err=syscall.Flock(fd,syscall.LOCK_EX|syscall.LOCK_NB);err!=nil{file.Close();return nil,fmt.Errorf("component operation already running: %w",err)}
 w:=&toolWorkspace{s.Root,name,dir,file}
 if err=w.cleanInterrupted();err!=nil{w.close();return nil,err}
 return w,nil
}
func (w *toolWorkspace) close(){w.lock.Close()}
func (w *toolWorkspace) stagePrefix()string{return ".stage-tool-"+w.name+"--"}
func (w *toolWorkspace) cleanInterrupted()error{
 for _,item:=range []struct{dir,prefix string}{{w.root,w.stagePrefix()},{w.dir,".partial-"}}{
  entries,err:=os.ReadDir(item.dir);if err!=nil{return err}
  for _,entry:=range entries{
   if strings.HasPrefix(entry.Name(),item.prefix){
    if err=os.RemoveAll(filepath.Join(item.dir,entry.Name()));err!=nil{return err}
   }
  }
 }
 return nil
}
func (w *toolWorkspace) keepArchives(releases []toolRelease)error{
 keep:=map[string]bool{}
 for _,release:=range releases{keep["archive-"+strings.TrimPrefix(release.sha,"sha1:")]=true}
 entries,err:=os.ReadDir(w.dir);if err!=nil{return err}
 for _,entry:=range entries{
  if strings.HasPrefix(entry.Name(),"archive-")&&!keep[entry.Name()]{
   if err=os.RemoveAll(filepath.Join(w.dir,entry.Name()));err!=nil{return err}
  }
 }
 return nil
}
func (w *toolWorkspace) clearArchives()error{return w.keepArchives(nil)}
