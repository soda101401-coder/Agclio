package components

import (
 "encoding/json"
 "strings"
 "testing"
)

func TestAndroidBuildToolsMatchJavaRevision(t *testing.T){
 assets:=[]map[string]string{}
 for _,name:=range androidBuildCommands{
  assets=append(assets,map[string]string{
   "name":name,
   "digest":"sha256:"+strings.Repeat("a",64),
   "browser_download_url":"https://github.com/Commit451/android-arm-build-tools/releases/download/"+androidBuildTag+"/"+name,
  })
 }
 manifest:=func(tag string, assets []map[string]string)string{
  body,err:=json.Marshal(map[string]any{"tag_name":tag,"assets":assets})
  if err!=nil{t.Fatal(err)}
  return string(body)
 }
 releases,err:=parseAndroidBuildReleases(manifest(androidBuildTag,assets))
 if err!=nil||len(releases)!=len(androidBuildCommands){t.Fatalf("%+v %v",releases,err)}
 if _,err=parseAndroidBuildReleases(manifest("platform-tools-37.0.0",assets));err==nil{t.Fatal("mismatched SDK revision accepted")}
 if _,err=parseAndroidBuildReleases(manifest(androidBuildTag,assets[:len(assets)-1]));err==nil{t.Fatal("incomplete native build tools accepted")}
}
