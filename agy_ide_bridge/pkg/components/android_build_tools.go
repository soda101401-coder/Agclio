package components

import (
 "context"
 "encoding/json"
 "fmt"
 "strings"
)

var androidBuildCommands=[]string{"aapt2","aidl","zipalign","split-select"}

// Keep native and Google Java build-tools on the same SDK revision.
const androidBuildTag="platform-tools-36.0.0"

// Native ARM64 rebuilds from AOSP; these are not Google's full SDK.
// The four assets must be from one release, with all digests present.
func androidBuildReleases(ctx context.Context)([]toolRelease,error){
 const repo="Commit451/android-arm-build-tools"
 body,err:=toolText(ctx,"https://api.github.com/repos/"+repo+"/releases/tags/"+androidBuildTag)
 if err!=nil{return nil,err}
 return parseAndroidBuildReleases(body)
}

func parseAndroidBuildReleases(body string)([]toolRelease,error){
 const prefix="https://github.com/commit451/android-arm-build-tools/releases/download/"
 var release struct{
  Tag string `json:"tag_name"`
  Assets []struct{
   Name,Digest string
   URL string `json:"browser_download_url"`
  }
 }
 if err:=json.Unmarshal([]byte(body),&release);err!=nil{return nil,err}
 if release.Tag!=androidBuildTag{return nil,fmt.Errorf("invalid Android build tools release")}
 var results []toolRelease
 for _,command:=range androidBuildCommands{
  found:=false
  for _,a:=range release.Assets{
   if a.Name!=command{continue}
   sha:=strings.TrimPrefix(a.Digest,"sha256:")
   if a.Digest!="sha256:"+sha||!checksum.MatchString(sha)||
     !strings.HasPrefix(strings.ToLower(a.URL),prefix+strings.ToLower(release.Tag)+"/"){
    return nil,fmt.Errorf("unverified Android tool %s",command)
   }
   results=append(results,toolRelease{release.Tag,a.URL,sha,command})
   found=true
   break
  }
  if !found{return nil,fmt.Errorf("missing ARM64 Android tool %s",command)}
 }
 return results,nil
}
