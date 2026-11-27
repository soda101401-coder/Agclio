package components

import (
 "strings"
 "testing"
)

func TestOfficialSDKManifest(t *testing.T){
 spec:=sdkPackages["android-platform-36"]
 manifest:="<sdk-repository><remotePackage path=\"platforms;android-36\"><uses-license ref=\"android-sdk-license\"/><channelRef ref=\"channel-0\"/><archives><archive><complete><size>100</size><checksum type=\"sha1\">"+strings.Repeat("a",40)+"</checksum><url>platform-36_r02.zip</url></complete></archive></archives></remotePackage></sdk-repository>"
 rel,err:=parseGoogleSDKRelease(manifest,spec)
 if err!=nil||rel.url!=sdkRepository+"platform-36_r02.zip"||rel.sha!="sha1:"+strings.Repeat("a",40){t.Fatalf("%+v %v",rel,err)}
 for _,bad:=range []string{strings.Replace(manifest,"platform-36_r02.zip","https://evil.invalid/platform-36_r02.zip",1),strings.Replace(manifest,"android-sdk-license","other",1),strings.Replace(manifest,"channel-0","channel-3",1)}{
  if _,err=parseGoogleSDKRelease(bad,spec);err==nil{t.Fatal("accepted invalid SDK metadata")}
 }
}
