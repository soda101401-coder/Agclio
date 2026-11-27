package components

import (
 "fmt"
 "os"
 "path/filepath"
 "strings"
)

// r28c host-selection adaptation. Fail closed on unexpected upstream text.
type ndkEdit struct { old, replacement string }

func editNDKFile(root,relative string,edits ...ndkEdit)error{
 filename:=filepath.Join(root,relative)
 info,err:=os.Lstat(filename);if err!=nil{return err}
 if !info.Mode().IsRegular()||info.Size()>4<<20{return fmt.Errorf("invalid NDK build script %s",relative)}
 raw,err:=os.ReadFile(filename);if err!=nil{return err}
 body:=string(raw)
 for _,edit:=range edits{
  if strings.Count(body,edit.old)!=1{return fmt.Errorf("NDK r28c adaptation anchor mismatch: %s",relative)}
  body=strings.Replace(body,edit.old,edit.replacement,1)
 }
 return os.WriteFile(filename,[]byte(body),info.Mode().Perm())
}

func adaptNDKBuild(stage string)error{
 root:=filepath.Join(stage,ndkBase)
 if err:=editNDKFile(root,"build/tools/ndk_bin_common.sh",
  ndkEdit{"  arm64) HOST_ARCH=arm64;;","  arm64) HOST_ARCH=arm64;;\n  aarch64) HOST_ARCH=aarch64;;"},
  ndkEdit{"  HOST_TAG=darwin-x86_64\nfi","  HOST_TAG=darwin-x86_64\nfi\n\nif [ \"$HOST_TAG\" = linux-arm64 ]; then\n  HOST_TAG=linux-aarch64\nfi"});err!=nil{return err}
 for _,filename:=range []string{"build/cmake/android.toolchain.cmake","build/cmake/android-legacy.toolchain.cmake"}{
  if err:=editNDKFile(root,filename,
   ndkEdit{"  set(ANDROID_HOST_TAG linux-x86_64)","  if(CMAKE_HOST_SYSTEM_PROCESSOR MATCHES \"^(aarch64|arm64)$\")\n    set(ANDROID_HOST_TAG linux-aarch64)\n  else()\n    set(ANDROID_HOST_TAG linux-x86_64)\n  endif()"});err!=nil{return err}
 }
 if err:=editNDKFile(root,"build/core/init.mk",
  ndkEdit{"    HOST_ARCH := x86\n    HOST_ARCH64 := x86_64","    HOST_ARCH := x86\n    HOST_ARCH64 := x86_64\n    ifeq ($(HOST_OS_BASE),linux)\n        ifneq (,$(filter aarch64 arm64,$(shell uname -m)))\n            HOST_ARCH := aarch64\n            HOST_ARCH64 := aarch64\n        endif\n    endif"},
  ndkEdit{"    HOST_PYTHON := python","    HOST_PYTHON := $(shell command -v python3 2>/dev/null || command -v python 2>/dev/null)\n    ifeq ($(strip $(HOST_PYTHON)),)\n        $(error ndk-build requires Python)\n    endif"});err!=nil{return err}
 if err:=requireExecutable(filepath.Join(root,"ndk-build"));err!=nil{return err}
 // AGP compatibility alias: the only actual host binaries are ARM64.
 return os.Symlink("linux-aarch64",filepath.Join(root,"toolchains/llvm/prebuilt/linux-x86_64"))
}
