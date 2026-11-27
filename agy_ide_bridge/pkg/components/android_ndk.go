package components

import (
 "archive/zip"
 "context"
 "debug/elf"
 "fmt"
 "io"
 "os"
 "path"
 "path/filepath"
 "strings"
)

const maxNDKArchive int64=1<<30
const ndkRevision="28.2.13676358"
const ndkBase="ndk/"+ndkRevision
const ndkGuestToolchain=ndkBase+"/toolchains/llvm/prebuilt/linux-aarch64"
const ndkDonor="toolchains/llvm/prebuilt/linux-x86_64/"
const ndkHostURL="https://github.com/zhuwanhong/android-sdk-linux-arm64/releases/download/v1.0.0/android-ndk-28.2.13676358-linux-aarch64-ours.tar.gz"
const ndkHostSHA="4c0b810194744c7b542e72a0daf456c0b3eb460b565d83ab032ceb59e5735c39"

func ndkReleases(ctx context.Context)([]toolRelease,error){
 donor,err:=googleSDKRelease(ctx,"android-ndk-28");if err!=nil{return nil,err}
 version:=ndkRevision+"-v1.0.0-build2-"+strings.TrimPrefix(donor.sha,"sha1:")[:12]
 donor.version=version
 donor.prefix="ndk-official"
 return []toolRelease{{version,ndkHostURL,ndkHostSHA,"ndk-arm64"},donor},nil
}

func extractNDKPart(ctx context.Context,rel toolRelease,archive,stage string)error{
 switch rel.prefix{
 case "ndk-arm64":
  return unpackTool(ctx,archive,stage,"")
 case "ndk-official":
  return extractNDKDonor(ctx,archive,stage)
 }
 return fmt.Errorf("unexpected NDK package")
}

// Restore portable build scripts and target data, never donor host tools.
func ndkDonorDestination(name string)(string,bool){
 name=strings.TrimSuffix(name,"/")
 if !strings.HasPrefix(name,"android-ndk-r28c/"){return "",false}
 rel:=strings.TrimPrefix(name,"android-ndk-r28c/")
 if rel==""||path.Clean(rel)!=rel||strings.Contains(rel,"\\")||path.IsAbs(rel){return "",false}
 if rel=="source.properties"||rel=="NOTICE"||rel=="NOTICE.toolchain"||rel=="ndk-build"||
  rel=="meta"||strings.HasPrefix(rel,"meta/")||rel=="build"||strings.HasPrefix(rel,"build/")||
  rel=="sources"||strings.HasPrefix(rel,"sources/"){
  return ndkBase+"/"+rel,true
 }
 if !strings.HasPrefix(rel,ndkDonor){return "",false}
 payload:=strings.TrimPrefix(rel,ndkDonor)
 if payload=="sysroot"||payload=="lib/clang"||strings.HasPrefix(payload,"sysroot/")||strings.HasPrefix(payload,"lib/clang/"){
  return ndkGuestToolchain+"/"+payload,true
 }
 return "",false
}

// mkdir without traversing a symlink from either archive.
func ndkSafeParent(stage,relative string)error{
 cur:=stage
 for _,part:=range strings.Split(path.Dir(relative),"/"){
  cur=filepath.Join(cur,part)
  info,err:=os.Lstat(cur)
  if os.IsNotExist(err){if err=os.Mkdir(cur,0700);err!=nil{return err};continue}
  if err!=nil{return err}
  if !info.IsDir(){return fmt.Errorf("unsafe NDK parent %s",cur)}
 }
 return nil
}

func extractNDKDonor(ctx context.Context,archive,stage string)error{
 z,err:=zip.OpenReader(archive);if err!=nil{return err};defer z.Close()
 if len(z.File)>200000{return fmt.Errorf("NDK archive entry limit")}
 type link struct{dest,target string}
 var links []link
 seen:=map[string]bool{}
 var total uint64
 for _,f:=range z.File{
  if err:=ctx.Err();err!=nil{return err}
  rel,ok:=ndkDonorDestination(f.Name);if !ok{continue}
  if seen[rel]{return fmt.Errorf("duplicate NDK entry %s",rel)}
  seen[rel]=true
  if err:=ndkSafeParent(stage,rel);err!=nil{return err}
  dest:=filepath.Join(stage,filepath.FromSlash(rel))
  if f.FileInfo().IsDir(){
   if info,e:=os.Lstat(dest);e==nil{if !info.IsDir(){return fmt.Errorf("NDK directory collision")}}else if os.IsNotExist(e){if e=os.Mkdir(dest,0700);e!=nil{return e}}else{return e}
   continue
  }
  if f.Mode()&os.ModeSymlink!=0{
   if f.UncompressedSize64>4096{return fmt.Errorf("NDK link too long")}
   in,e:=f.Open();if e!=nil{return e};b,e:=io.ReadAll(io.LimitReader(in,4097));in.Close();if e!=nil{return e}
   target:=string(b);resolved:=path.Clean(path.Join(path.Dir(rel),target))
   if target==""||path.IsAbs(target)||strings.Contains(target,"\\")||
    !strings.HasPrefix(resolved,ndkBase+"/"){return fmt.Errorf("unsafe NDK link %s",rel)}
   links=append(links,link{dest,target})
   continue
  }
  if !f.Mode().IsRegular()||f.UncompressedSize64>uint64(maxToolExpanded)-total{return fmt.Errorf("invalid or oversized NDK entry")}
  total+=f.UncompressedSize64
  in,e:=f.Open();if e!=nil{return e}
  mode:=os.FileMode(0600)
  script:=rel==ndkBase+"/ndk-build"||strings.HasPrefix(rel,ndkBase+"/build/")
  if script&&(f.Mode().Perm()&0111!=0||rel==ndkBase+"/ndk-build"){mode=0700}
  out,e:=os.OpenFile(dest,os.O_CREATE|os.O_EXCL|os.O_WRONLY,mode)
  if e!=nil{in.Close();return e}
  n,copyErr:=io.Copy(out,io.LimitReader(in,int64(f.UncompressedSize64)+1))
  closeErr:=out.Close();in.Close()
  if copyErr!=nil{return copyErr};if closeErr!=nil{return closeErr}
  if uint64(n)!=f.UncompressedSize64{return fmt.Errorf("NDK entry size mismatch")}
  if script{
   input,e:=os.Open(dest);if e!=nil{return e}
   var magic [4]byte
   count,e:=io.ReadFull(input,magic[:]);input.Close()
   if e!=nil&&e!=io.EOF&&e!=io.ErrUnexpectedEOF{return e}
   if count==4&&string(magic[:])=="\x7fELF"{return fmt.Errorf("unexpected host ELF in NDK build scripts")}
  }
 }
 for _,l:=range links{if err=os.Symlink(l.target,l.dest);err!=nil{return err}}
 return nil
}

func validateNDK(stage string)error{
 root:=filepath.Join(stage,ndkBase)
 props,err:=os.ReadFile(filepath.Join(root,"source.properties"))
 if err!=nil{return err}
 revisionOK:=false
 for _,line:=range strings.Split(string(props),"\n"){
  key,value,ok:=strings.Cut(line,"=")
  if ok&&strings.TrimSpace(key)=="Pkg.Revision"&&strings.TrimSpace(value)==ndkRevision{revisionOK=true}
 }
 if !revisionOK{return fmt.Errorf("NDK revision mismatch")}
 tc:=filepath.Join(stage,ndkGuestToolchain)
 for _,name:=range []string{"clang","ld.lld"}{
  binary,err:=filepath.EvalSymlinks(filepath.Join(tc,"bin",name))
  if err!=nil||!strings.HasPrefix(binary,tc+string(os.PathSeparator)){return fmt.Errorf("NDK host tool missing or escaped: %s",name)}
  if err=requireExecutable(binary);err!=nil{return err}
  image,err:=elf.Open(binary);if err!=nil{return err}
  machine:=image.Machine;image.Close()
  if machine!=elf.EM_AARCH64{return fmt.Errorf("NDK host tool is not ARM64: %s",name)}
 }
 for _,rel:=range []string{"sysroot/usr/include/stdio.h","sysroot/usr/lib/aarch64-linux-android","lib/clang"}{
  if _,err=os.Stat(filepath.Join(tc,rel));err!=nil{return fmt.Errorf("NDK target data missing: %s",rel)}
 }
 return nil
}
