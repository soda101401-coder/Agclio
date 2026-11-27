package components

import (
 "context"
 "fmt"
 "os"
 "path/filepath"
 "regexp"
 "strings"
)

const rustHost="aarch64-unknown-linux-gnu"
var rustVersion=regexp.MustCompile("^([0-9]+\\.[0-9]+\\.[0-9]+)($| )")

// Read only the version in the official stable manifest. The package URLs
// are constructed under static.rust-lang.org, not taken from the manifest.
func stableRustVersion(manifest string)(string,error){
 inRust:=false
 for _,line:=range strings.Split(manifest,"\n"){
  line=strings.TrimSpace(line)
  if strings.HasPrefix(line,"["){inRust=line=="[pkg.rust]";continue}
  if !inRust{continue}
  key,value,ok:=strings.Cut(line,"=")
  if !ok||strings.TrimSpace(key)!="version"{continue}
  value=strings.TrimSpace(value)
  if len(value)<2||value[0]!='"'||value[len(value)-1]!='"'{break}
  match:=rustVersion.FindStringSubmatch(value[1:len(value)-1])
  if len(match)==3{return match[1],nil}
  break
 }
 return "",fmt.Errorf("official stable Rust version not found")
}
func rustReleases(ctx context.Context)([]toolRelease,error){
 const base="https://static.rust-lang.org/dist/"
 manifest,err:=toolText(ctx,base+"channel-rust-stable.toml");if err!=nil{return nil,err}
 version,err:=stableRustVersion(manifest);if err!=nil{return nil,err}
 var releases []toolRelease
 for _,component:=range []string{"rustc","cargo","rust-std"}{
  prefix:=component+"-"+version+"-"+rustHost
  file:=prefix+".tar.gz"
  body,err:=toolText(ctx,base+file+".sha256");if err!=nil{return nil,err}
  fields:=strings.Fields(body)
  if len(fields)==0||!checksum.MatchString(fields[0]){return nil,fmt.Errorf("Rust checksum missing for %s",component)}
  if len(fields)>1&&strings.TrimPrefix(fields[1],"*")!=file{return nil,fmt.Errorf("Rust checksum filename mismatch")}
  releases=append(releases,toolRelease{version,base+file,fields[0],prefix})
 }
 return releases,nil
}

// Rust installer archives contain a single component directory plus metadata.
// Extract into an isolated temporary directory, then merge only its payload;
// never execute the publisher's install.sh or install into a guest rootfs.
func extractRust(ctx context.Context,rel toolRelease,archive,stage string)error{
 component:=""
 for _,name:=range []string{"rustc","cargo","rust-std"}{
  if rel.prefix==name+"-"+rel.version+"-"+rustHost{component=name;break}
 }
 if component==""{return fmt.Errorf("unexpected Rust archive")}
 if component=="rust-std"{component+="-"+rustHost}
 temp,err:=os.MkdirTemp(filepath.Dir(stage),".rust-payload-");if err!=nil{return err};defer os.RemoveAll(temp)
 if err=unpackTool(ctx,archive,temp,rel.prefix);err!=nil{return err}
 payload:=filepath.Join(temp,component)
 info,err:=os.Lstat(payload);if err!=nil||!info.IsDir(){return fmt.Errorf("missing Rust component %s",component)}
 return mergeRustPayload(ctx,payload,stage)
}
func mergeRustPayload(ctx context.Context,src,dst string)error{
 entries,err:=os.ReadDir(src);if err!=nil{return err}
 for _,entry:=range entries{
  if err:=ctx.Err();err!=nil{return err}
  if entry.Name()=="manifest.in"&&src!=""{
   // Only a component-root manifest is expected; nested names are not used.
   continue
  }
  if entry.Name()==".agclio-source-sha256"{return fmt.Errorf("reserved Rust entry")}
  from,to:=filepath.Join(src,entry.Name()),filepath.Join(dst,entry.Name())
  info,e:=os.Lstat(to)
  if entry.IsDir(){
   if os.IsNotExist(e){if e=os.Mkdir(to,0700);e!=nil{return e}}else if e!=nil||!info.IsDir(){return fmt.Errorf("Rust directory collision: %s",to)}
   if e=mergeRustPayload(ctx,from,to);e!=nil{return e}
  }else{
   if !os.IsNotExist(e){return fmt.Errorf("Rust file collision: %s",to)}
   if e=os.Rename(from,to);e!=nil{return e}
  }
 }
 return nil
}
