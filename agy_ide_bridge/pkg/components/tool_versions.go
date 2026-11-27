package components

import (
 "context"
 "encoding/json"
 "fmt"
 "strings"
)

func versionedTool(name string)bool{return name=="node"||name=="go"}

// Both list and install resolve from the same publisher metadata. The UI
// cannot supply a URL or a digest. Keep a small list of recent releases.
func nodeChoices(body string)([]toolRelease,error){
 var versions []struct{Version string; LTS any; Files []string}
 if err:=json.Unmarshal([]byte(body),&versions);err!=nil{return nil,err}
 var out []toolRelease
 seen:=map[string]bool{}
 for _,v:=range versions{
  if _,ok:=v.LTS.(string);!ok||!nodeVersion.MatchString(v.Version)||seen[v.Version]{continue}
  for _,f:=range v.Files{
   if f!="linux-arm64"{continue}
   prefix:="node-"+v.Version+"-linux-arm64"
   out=append(out,toolRelease{v.Version,"https://nodejs.org/dist/"+v.Version+"/"+prefix+".tar.gz","",prefix})
   seen[v.Version]=true
   break
  }
 }
 return out,nil
}
func goChoices(body string)([]toolRelease,error){
 var versions []struct{Version string;Stable bool;Files []struct{Filename,OS,Arch,Kind,SHA256 string}}
 if err:=json.Unmarshal([]byte(body),&versions);err!=nil{return nil,err}
 var out []toolRelease
 seen:=map[string]bool{}
 for _,v:=range versions{
  if !v.Stable||!goVersion.MatchString(v.Version)||seen[v.Version]{continue}
  for _,f:=range v.Files{
   if f.OS=="linux"&&f.Arch=="arm64"&&f.Kind=="archive"&&f.Filename==v.Version+".linux-arm64.tar.gz"&&checksum.MatchString(f.SHA256){
    out=append(out,toolRelease{v.Version,"https://go.dev/dl/"+f.Filename,f.SHA256,"go"})
    seen[v.Version]=true
    break
   }
  }
 }
 return out,nil
}
func onlineToolVersions(ctx context.Context,name string)([]toolRelease,error){
 var out []toolRelease
 var err error
 switch name{
 case "node":
  body,e:=toolText(ctx,"https://nodejs.org/dist/index.json");if e!=nil{return nil,e}
  out,err=nodeChoices(body)
 case "go":
  body,e:=toolText(ctx,"https://go.dev/dl/?mode=json&include=all");if e!=nil{return nil,e}
  out,err=goChoices(body)
 default:return nil,fmt.Errorf("online version selection is not supported for %s",name)
 }
 if err!=nil{return nil,err}
 if len(out)==0{return nil,fmt.Errorf("no compatible releases for %s",name)}
 if len(out)>20{out=out[:20]}
 return out,nil
}
func resolveToolVersion(ctx context.Context,name,requested string)(toolRelease,error){
 choices,err:=onlineToolVersions(ctx,name);if err!=nil{return toolRelease{},err}
 for _,rel:=range choices{
  if requested!=""&&rel.version!=requested{continue}
  if name=="node"{
   sums,err:=toolText(ctx,"https://nodejs.org/dist/"+rel.version+"/SHASUMS256.txt")
   if err!=nil{return toolRelease{},err}
   for _,line:=range strings.Split(sums,"\n"){
    fields:=strings.Fields(line)
    if len(fields)==2&&fields[1]==rel.prefix+".tar.gz"&&checksum.MatchString(fields[0]){rel.sha=fields[0];break}
   }
   if rel.sha==""{return toolRelease{},fmt.Errorf("Node checksum missing")}
  }
  return rel,nil
 }
 return toolRelease{},fmt.Errorf("requested version is not in the compatible release list")
}
