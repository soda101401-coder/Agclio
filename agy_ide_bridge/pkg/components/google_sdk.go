package components

import (
 "archive/zip"
 "context"
 "encoding/xml"
 "fmt"
 "io"
 "os"
 "path"
 "path/filepath"
 "regexp"
 "strconv"
 "strings"
)

const sdkRepository="https://dl.google.com/android/repository/"
type sdkPackage struct {
 packageID, directory, entrypoint, filenamePattern string
 javaOnly bool
}

// Data packages remain independently versioned. A full SDK root is composed
// by the runtime later; do not execute or advertise an x86 host tool.
var sdkPackages=map[string]sdkPackage{
 "android-ndk-28":{"ndk;28.2.13676358","ndk/28.2.13676358","ndk/28.2.13676358/source.properties","^android-ndk-r28c-linux\\.zip$",true},
 "android-platform-36":{"platforms;android-36","platforms/android-36","platforms/android-36/android.jar","^platform-36_r[0-9]+\\.zip$",false},
 "android-platform-37-1":{"platforms;android-37.1","platforms/android-37.1","platforms/android-37.1/android.jar","^platform-37\\.1_r[0-9]+\\.zip$",false},
 "android-java-tools":{"build-tools;36.0.0","build-tools/36.0.0","build-tools/36.0.0/lib/d8.jar","^build-tools_r36(?:\\.0\\.0)?_linux\\.zip$",true},
}
var sdkSHA1=regexp.MustCompile("^[a-f0-9]{40}$")

func googleSDKRelease(ctx context.Context,name string)(toolRelease,error){
 body,err:=toolText(ctx,sdkRepository+"repository2-3.xml")
 if err!=nil{return toolRelease{},err}
 return parseGoogleSDKRelease(body,sdkPackages[name])
}
func parseGoogleSDKRelease(body string,spec sdkPackage)(toolRelease,error){
 var repo struct{
  Packages []struct{
   Path string `xml:"path,attr"`
   License struct{Ref string `xml:"ref,attr"`} `xml:"uses-license"`
   Channel struct{Ref string `xml:"ref,attr"`} `xml:"channelRef"`
   Archives []struct{
    OS string `xml:"host-os"`
    Arch string `xml:"host-arch"`
    Complete struct{
     URL string `xml:"url"`
     Size int64 `xml:"size"`
     Sum struct{
      Type string `xml:"type,attr"`
      Value string `xml:",chardata"`
     } `xml:"checksum"`
    } `xml:"complete"`
   } `xml:"archives>archive"`
  } `xml:"remotePackage"`
 }
 if err:=xml.Unmarshal([]byte(body),&repo);err!=nil{return toolRelease{},err}
 for _,pkg:=range repo.Packages{
  if pkg.Path!=spec.packageID||pkg.License.Ref!="android-sdk-license"||pkg.Channel.Ref!="channel-0"{continue}
  for _,a:=range pkg.Archives{
   if spec.javaOnly{
    if a.OS!="linux"||(a.Arch!=""&&a.Arch!="x64"&&a.Arch!="x86_64"){continue}
   }else if a.OS!=""||a.Arch!=""{continue}
   f:=a.Complete.URL
   sum:=strings.TrimSpace(a.Complete.Sum.Value)
   limit:=int64(maxToolArchive)
   if strings.HasPrefix(spec.packageID,"ndk;"){limit=maxNDKArchive}
   if !regexp.MustCompile(spec.filenamePattern).MatchString(f)||a.Complete.Size<=0||a.Complete.Size>limit||
     a.Complete.Sum.Type!="sha1"||!sdkSHA1.MatchString(sum){continue}
   // The official filename distinguishes platform revisions; build-tools
   // can keep its filename, so include the publisher digest in the key.
   version:=strings.TrimSuffix(f,".zip")+"-"+sum[:12]
   return toolRelease{version,sdkRepository+f,"sha1:"+sum,""},nil
  }
 }
 return toolRelease{},fmt.Errorf("no verified stable Google SDK package for %s",spec.packageID)
}

func extractSDK(ctx context.Context,spec sdkPackage,archive,stage string)error{
 z,err:=zip.OpenReader(archive);if err!=nil{return err};defer z.Close()
 if len(z.File)>200000{return fmt.Errorf("SDK archive entry limit")}
 // Locate the single package root using the expected sentinel.
 sentinel:="android.jar"
 if spec.javaOnly{sentinel="lib/d8.jar"}
 prefix:=""
 for _,f:=range z.File{
  if f.Mode().IsRegular()&&strings.HasSuffix(f.Name,"/"+sentinel){
   root:=strings.TrimSuffix(f.Name,"/"+sentinel)
   if root==""||strings.Contains(root,"/")||root=="."||root==".."||strings.Contains(root,"\\"){continue}
   if prefix!=""&&prefix!=root{return fmt.Errorf("ambiguous SDK archive root")}
   prefix=root
  }
 }
 if prefix==""{return fmt.Errorf("SDK package sentinel missing")}
 destRoot:=filepath.Join(stage,filepath.FromSlash(spec.directory))
 if err=os.MkdirAll(destRoot,0700);err!=nil{return err}
 // The existing bounded ZIP handler preserves Java SDK files. For the
 // build-tools package copy only Java resources/scripts; no x86 ELF.
 if !spec.javaOnly{return unpackGradle(ctx,archive,destRoot,prefix)}
 allowed:=map[string]bool{
  "d8":true,"apksigner":true,"lib/d8.jar":true,"lib/apksigner.jar":true,
  "core-lambda-stubs.jar":true,"NOTICE.txt":true,"source.properties":true,
 }
 seen:=map[string]bool{}
 var total uint64
 for _,f:=range z.File{
  if err:=ctx.Err();err!=nil{return err}
  if !strings.HasPrefix(f.Name,prefix+"/"){continue}
  rel:=strings.TrimPrefix(f.Name,prefix+"/")
  if !allowed[rel]{continue}
  if seen[rel]||path.Clean(rel)!=rel||!f.Mode().IsRegular()||f.UncompressedSize64>uint64(maxToolExpanded)-total{return fmt.Errorf("invalid SDK Java entry")}
  seen[rel]=true;total+=f.UncompressedSize64
  dest:=filepath.Join(destRoot,filepath.FromSlash(rel))
  if err=os.MkdirAll(filepath.Dir(dest),0700);err!=nil{return err}
  in,e:=f.Open();if e!=nil{return e}
  mode:=os.FileMode(0600);if rel=="d8"||rel=="apksigner"{mode=0700}
  out,e:=os.OpenFile(dest,os.O_CREATE|os.O_EXCL|os.O_WRONLY,mode)
  if e!=nil{in.Close();return e}
  n,copyErr:=io.Copy(out,io.LimitReader(in,int64(f.UncompressedSize64)+1))
  closeErr:=out.Close();in.Close()
  if copyErr!=nil{return copyErr};if closeErr!=nil{return closeErr}
  if uint64(n)!=f.UncompressedSize64{return fmt.Errorf("SDK Java entry size mismatch: %s",strconv.FormatInt(n,10))}
 }
 for _,required:=range []string{"d8","apksigner","lib/d8.jar","lib/apksigner.jar","core-lambda-stubs.jar"}{
  if !seen[required]{return fmt.Errorf("SDK Java resource missing: %s",required)}
 }
 return nil
}
