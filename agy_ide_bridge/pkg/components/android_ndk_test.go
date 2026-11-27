package components

import (
 "archive/zip"
 "context"
 "os"
 "path/filepath"
 "testing"
)

func TestNDKDonorSelection(t *testing.T){
 for _,name:=range []string{"android-ndk-r28c/source.properties","android-ndk-r28c/ndk-build","android-ndk-r28c/build/core/init.mk","android-ndk-r28c/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include/stdio.h","android-ndk-r28c/toolchains/llvm/prebuilt/linux-x86_64/lib/clang/19/lib/linux/libclang_rt.a"}{
  if _,ok:=ndkDonorDestination(name);!ok{t.Fatal(name)}
 }
 for _,name:=range []string{"android-ndk-r28c/toolchains/llvm/prebuilt/linux-x86_64/bin/clang","android-ndk-r28c/toolchains/llvm/prebuilt/linux-x86_64/lib/../../bin/clang","android-ndk-r28c/shader-tools/linux-x86_64/glslc","android-ndk-r28c/prebuilt/linux-x86_64/bin/make"}{
  if _,ok:=ndkDonorDestination(name);ok{t.Fatal("host file accepted",name)}
 }
}
func TestNDKDonorDoesNotInstallX86Host(t *testing.T){
 dir:=t.TempDir();archive:=filepath.Join(dir,"ndk.zip")
 f,err:=os.Create(archive);if err!=nil{t.Fatal(err)}
 z:=zip.NewWriter(f)
 for _,name:=range []string{"android-ndk-r28c/source.properties","android-ndk-r28c/toolchains/llvm/prebuilt/linux-x86_64/bin/clang","android-ndk-r28c/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include/stdio.h"}{
  w,e:=z.Create(name);if e!=nil{t.Fatal(e)};if _,e=w.Write([]byte("fixture"));e!=nil{t.Fatal(e)}
 }
 if err=z.Close();err!=nil{t.Fatal(err)};if err=f.Close();err!=nil{t.Fatal(err)}
 stage:=filepath.Join(dir,"stage");if err=os.Mkdir(stage,0700);err!=nil{t.Fatal(err)}
 if err=extractNDKDonor(context.Background(),archive,stage);err!=nil{t.Fatal(err)}
 if _,err=os.Stat(filepath.Join(stage,ndkGuestToolchain,"sysroot/usr/include/stdio.h"));err!=nil{t.Fatal(err)}
 if _,err=os.Stat(filepath.Join(stage,ndkGuestToolchain,"bin/clang"));!os.IsNotExist(err){t.Fatal("unexpected host binary")}
}
