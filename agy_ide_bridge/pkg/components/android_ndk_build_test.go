package components

import (
 "os"
 "path/filepath"
 "strings"
 "testing"
)

func TestNDKBuildAdaptation(t *testing.T){
 stage:=t.TempDir();root:=filepath.Join(stage,ndkBase)
 fixtures:=map[string]string{
  "build/tools/ndk_bin_common.sh":"  arm64) HOST_ARCH=arm64;;\n  HOST_TAG=darwin-x86_64\nfi\n",
  "build/cmake/android.toolchain.cmake":"  set(ANDROID_HOST_TAG linux-x86_64)\n",
  "build/cmake/android-legacy.toolchain.cmake":"  set(ANDROID_HOST_TAG linux-x86_64)\n",
  "build/core/init.mk":"    HOST_ARCH := x86\n    HOST_ARCH64 := x86_64\n    HOST_PYTHON := python\n",
  "ndk-build":"#!/bin/sh\n",
 }
 for name,body:=range fixtures{
  f:=filepath.Join(root,name)
  if err:=os.MkdirAll(filepath.Dir(f),0700);err!=nil{t.Fatal(err)}
  if err:=os.WriteFile(f,[]byte(body),0700);err!=nil{t.Fatal(err)}
 }
 if err:=os.MkdirAll(filepath.Join(stage,ndkGuestToolchain),0700);err!=nil{t.Fatal(err)}
 if err:=adaptNDKBuild(stage);err!=nil{t.Fatal(err)}
 tag,err:=os.Readlink(filepath.Join(root,"toolchains/llvm/prebuilt/linux-x86_64"))
 if err!=nil||tag!="linux-aarch64"{t.Fatalf("%s %v",tag,err)}
 for _,name:=range []string{"build/cmake/android.toolchain.cmake","build/cmake/android-legacy.toolchain.cmake","build/core/init.mk","build/tools/ndk_bin_common.sh"}{
  b,err:=os.ReadFile(filepath.Join(root,name))
  if err!=nil||!strings.Contains(string(b),"aarch64"){t.Fatalf("%s: %v",name,err)}
 }
 if err:=adaptNDKBuild(stage);err==nil{t.Fatal("unexpected repeat patch accepted")}
}
