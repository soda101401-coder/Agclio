package components

import (
 "archive/tar"
 "compress/gzip"
 "context"
 "crypto/sha256"
 "encoding/hex"
 "encoding/json"
 "fmt"
 "io"
 "net/http"
 "os"
 "os/signal"
 "path"
 "path/filepath"
 "regexp"
 "strings"
 "syscall"
 "time"
)

const maxToolArchive = 256 << 20
const maxToolExpanded = 2 << 30
const toolTarget = "linux-arm64"
var nodeVersion = regexp.MustCompile("^v[0-9]+\\.[0-9]+\\.[0-9]+$")
var goVersion = regexp.MustCompile("^go[0-9]+\\.[0-9]+(\\.[0-9]+)?$")
var checksum = regexp.MustCompile("^[a-f0-9]{64}$")
var toolHTTP = &http.Client{Timeout: 20*time.Minute, CheckRedirect: func(req *http.Request, via []*http.Request) error {
 if req.URL.Scheme != "https" || len(via)>=10 { return fmt.Errorf("unsafe redirect") }; return nil
}}

type toolRelease struct { version, url, sha, prefix string }
func toolGet(ctx context.Context, url string, max int64, dst io.Writer) error {
 req,err:=http.NewRequestWithContext(ctx,http.MethodGet,url,nil); if err!=nil{return err}
 resp,err:=toolHTTP.Do(req);if err!=nil{return err};defer resp.Body.Close()
 if resp.StatusCode!=200{return fmt.Errorf("HTTP %d: %s",resp.StatusCode,url)}
 n,err:=io.Copy(dst,io.LimitReader(resp.Body,max+1));if err!=nil{return err}
 if n>max{return fmt.Errorf("download exceeds limit")};return nil
}
func toolText(ctx context.Context,url string)(string,error){
 var b strings.Builder;err:=toolGet(ctx,url,8<<20,&b);return b.String(),err
}
func latestTool(ctx context.Context,name string)(toolRelease,error){
 switch name{
 case "node":
  body,err:=toolText(ctx,"https://nodejs.org/dist/index.json");if err!=nil{return toolRelease{},err}
  var versions []struct{Version string; LTS any; Files []string}
  if err=json.Unmarshal([]byte(body),&versions);err!=nil{return toolRelease{},err}
  for _,v:=range versions{
   if _,ok:=v.LTS.(string);!ok||!nodeVersion.MatchString(v.Version){continue}
   found:=false;for _,f:=range v.Files{if f=="linux-arm64"{found=true}}
   if !found{continue}
   prefix:="node-"+v.Version+"-linux-arm64";base:="https://nodejs.org/dist/"+v.Version+"/"
   sums,err:=toolText(ctx,base+"SHASUMS256.txt");if err!=nil{return toolRelease{},err}
   for _,line:=range strings.Split(sums,"\n"){
    fields:=strings.Fields(line);if len(fields)==2&&fields[1]==prefix+".tar.gz"&&checksum.MatchString(fields[0]){
     return toolRelease{v.Version,base+fields[1],fields[0],prefix},nil
    }
   };return toolRelease{},fmt.Errorf("Node checksum missing")
  }
 case "go":
  body,err:=toolText(ctx,"https://go.dev/dl/?mode=json");if err!=nil{return toolRelease{},err}
  var versions []struct{Version string;Stable bool;Files []struct{Filename,OS,Arch,Kind,SHA256 string}}
  if err=json.Unmarshal([]byte(body),&versions);err!=nil{return toolRelease{},err}
  for _,v:=range versions{
   if !v.Stable||!goVersion.MatchString(v.Version){continue}
   for _,f:=range v.Files{
    if f.OS=="linux"&&f.Arch=="arm64"&&f.Kind=="archive"&&f.Filename==v.Version+".linux-arm64.tar.gz"&&checksum.MatchString(f.SHA256){
     return toolRelease{v.Version,"https://go.dev/dl/"+f.Filename,f.SHA256,"go"},nil
    }
   }
  }
 };return toolRelease{},fmt.Errorf("no official release for %s",name)
}

// Extract into an empty private stage. Defer links until regular entries
// are complete; reject escape paths, duplicate entries and special files.
func unpackTool(ctx context.Context,archive,stage,prefix string)error{
 f,err:=os.Open(archive);if err!=nil{return err};defer f.Close()
 z,err:=gzip.NewReader(f);if err!=nil{return err};defer z.Close()
 tr:=tar.NewReader(z)
 type link struct{file,target string};var links []link
 seen:=map[string]bool{};var total int64
 for n:=0;;n++{
  if err:=ctx.Err();err!=nil{return err}
  h,err:=tr.Next();if err==io.EOF{break};if err!=nil{return err}
  if n>=200000{return fmt.Errorf("archive entry limit")}
  name:=strings.TrimSuffix(h.Name,"/")
  if name==prefix&&h.Typeflag==tar.TypeDir{continue}
  if !strings.HasPrefix(name,prefix+"/")||strings.Contains(name,"\\"){return fmt.Errorf("invalid archive path %q",name)}
  rel:=strings.TrimPrefix(name,prefix+"/")
  if rel==""||rel=="."||path.Clean(rel)!=rel||rel==".."||strings.HasPrefix(rel,"../")||path.IsAbs(rel)||seen[rel]||rel==".agclio-source-sha256"{return fmt.Errorf("invalid archive entry %q",rel)}
  seen[rel]=true;dest:=filepath.Join(stage,filepath.FromSlash(rel))
  if err=os.MkdirAll(filepath.Dir(dest),0700);err!=nil{return err}
  switch h.Typeflag{
  case tar.TypeDir:
   if err=os.MkdirAll(dest,0700);err!=nil{return err}
  case tar.TypeReg,tar.TypeRegA:
   if h.Size<0||h.Size>maxToolExpanded-total{return fmt.Errorf("expanded archive exceeds limit")};total+=h.Size
   mode:=os.FileMode(0600);if h.Mode&0111!=0{mode=0700}
   out,err:=os.OpenFile(dest,os.O_CREATE|os.O_EXCL|os.O_WRONLY,mode);if err!=nil{return err}
   _,copyErr:=io.CopyN(out,tr,h.Size);closeErr:=out.Close();if copyErr!=nil{return copyErr};if closeErr!=nil{return closeErr}
  case tar.TypeSymlink:
   target:=h.Linkname;resolved:=path.Clean(path.Join(path.Dir(rel),target))
   if target==""||path.IsAbs(target)||strings.Contains(target,"\\")||resolved==".."||strings.HasPrefix(resolved,"../"){return fmt.Errorf("unsafe link %q",rel)}
   links=append(links,link{dest,target})
  default:return fmt.Errorf("unsupported entry %s",rel)
  }
 }
 for _,l:=range links{if err=os.Symlink(l.target,l.file);err!=nil{return err}}
 return nil
}
func installTool(ctx context.Context,s Store,name string,log io.Writer)error{
 rel,err:=latestTool(ctx,name);if err!=nil{return err}
 key:=Key{Name:name,Target:toolTarget,Version:rel.version}
 dir,err:=s.releaseDir(key);if err!=nil{return err};bin,err:=s.Path(key);if err!=nil{return err}
 if marker,e:=os.ReadFile(filepath.Join(dir,".agclio-source-sha256"));e==nil&&strings.TrimSpace(string(marker))==rel.sha&&requireExecutable(bin)==nil{
  fmt.Fprintf(log,"Reusing %s %s\n",name,key.Version);return s.Activate(key)
 }
 if _,e:=os.Lstat(dir);!os.IsNotExist(e){return fmt.Errorf("existing unverified release; refusing overwrite")}
 stage,err:=s.Stage();if err!=nil{return err};defer os.RemoveAll(stage)
 file,err:=os.CreateTemp(s.Root,".tool-download-");if err!=nil{return err};defer os.Remove(file.Name())
 hash:=sha256.New();fmt.Fprintf(log,"Downloading %s %s\n",name,key.Version)
 err=toolGet(ctx,rel.url,maxToolArchive,io.MultiWriter(file,hash));closeErr:=file.Close()
 if err!=nil{return err};if closeErr!=nil{return closeErr}
 if hex.EncodeToString(hash.Sum(nil))!=rel.sha{return fmt.Errorf("official SHA-256 mismatch")}
 fmt.Fprintln(log,"Verified; extracting")
 if err=unpackTool(ctx,file.Name(),stage,rel.prefix);err!=nil{return err}
 if err=os.WriteFile(filepath.Join(stage,".agclio-source-sha256"),[]byte(rel.sha+"\n"),0600);err!=nil{return err}
 if err=ctx.Err();err!=nil{return err}
 if err=s.Publish(key,stage);err!=nil{return err}
 fmt.Fprintf(log,"Installed %s %s\n",name,key.Version);return nil
}

// ToolMain is a local installer subcommand, never an HTTP endpoint.
func ToolMain(args []string,stdout,stderr io.Writer)int{
 if len(args)!=2||(args[1]!="node"&&args[1]!="go")||!filepath.IsAbs(args[0]){
  fmt.Fprintln(stderr,"usage: component-tool <absolute-store> <node|go>");return 2
 }
 ctx,cancel:=signal.NotifyContext(context.Background(),os.Interrupt,syscall.SIGTERM);defer cancel()
 if err:=installTool(ctx,Store{Root:args[0]},args[1],stdout);err!=nil{fmt.Fprintln(stderr,err);return 1};return 0
}
