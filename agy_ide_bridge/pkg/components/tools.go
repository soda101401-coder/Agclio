package components

import (
 "archive/tar"
 "archive/zip"
 "compress/gzip"
 "context"
 "crypto/sha256"
 "crypto/sha512"
 "crypto/sha1"
 "hash"
 "encoding/hex"
 "encoding/json"
 "fmt"
 "io"
 "net/http"
 "os"
 "os/signal"
 "path"
 "path/filepath"
 "regexp"
 "strings"
 "syscall"
 "time"
)

const maxToolArchive = 256 << 20
const maxToolExpanded = 2 << 30
const toolTarget = "linux-arm64"
var nodeVersion = regexp.MustCompile("^v[0-9]+\\.[0-9]+\\.[0-9]+$")
var goVersion = regexp.MustCompile("^go[0-9]+\\.[0-9]+(\\.[0-9]+)?$")
var checksum = regexp.MustCompile("^[a-f0-9]{64}$")
var toolHTTP = &http.Client{Timeout: 20*time.Minute, CheckRedirect: func(req *http.Request, via []*http.Request) error {
 if req.URL.Scheme != "https" || len(via)>=10 { return fmt.Errorf("unsafe redirect") }; return nil
}}

type toolRelease struct { version, url, sha, prefix string }
func toolGet(ctx context.Context, url string, max int64, dst io.Writer) error {
 req,err:=http.NewRequestWithContext(ctx,http.MethodGet,url,nil); if err!=nil{return err}
 resp,err:=toolHTTP.Do(req);if err!=nil{return err};defer resp.Body.Close()
 if resp.StatusCode!=200{return fmt.Errorf("HTTP %d: %s",resp.StatusCode,url)}
 n,err:=io.Copy(dst,io.LimitReader(resp.Body,max+1));if err!=nil{return err}
 if n>max{return fmt.Errorf("download exceeds limit")};return nil
}
func toolText(ctx context.Context,url string)(string,error){
 var b strings.Builder;err:=toolGet(ctx,url,8<<20,&b);return b.String(),err
}
func latestTool(ctx context.Context,name string)(toolRelease,error){
 if name=="codex-acp"{return codexACPRelease(ctx)}
 if cliTool(name){return cliRelease(ctx,name)}
 if versionedTool(name){return resolveToolVersion(ctx,name,"")}
 return githubTool(ctx,name)
}

// Each release source is an allowlisted publisher and exact ARM64 asset.
// GitHub's release digest is required; no fallback to unsigned bytes.
type githubSource struct {
 repo, pattern string
}
var githubSources = map[string]githubSource{
 "codex":{"openai/codex", "^codex-package-aarch64-unknown-linux-musl\\.tar\\.gz$"},
 "git":{"desktop/dugite-native", "^dugite-native-v[0-9.]+-[a-f0-9]+-ubuntu-arm64\\.tar\\.gz$"},
 "cmake":{"Kitware/CMake", "^cmake-[0-9.]+-linux-aarch64\\.tar\\.gz$"},
 "ninja":{"ninja-build/ninja", "^ninja-linux-aarch64\\.zip$"},
 "gradle":{"gradle/gradle-distributions", "^gradle-[0-9.]+-bin\\.zip$"},
 "uv":{"astral-sh/uv", "^uv-aarch64-unknown-linux-gnu\\.tar\\.gz$"},
 "bun":{"oven-sh/bun", "^bun-linux-aarch64\\.zip$"},
 "python":{"astral-sh/python-build-standalone", "^cpython-3\\.12\\.[0-9]+\\+[0-9]+-aarch64-unknown-linux-gnu-install_only_stripped\\.tar\\.gz$"},
 "java":{"adoptium/temurin21-binaries", "^OpenJDK21U-jdk_aarch64_linux_hotspot_[0-9._]+\\.tar\\.gz$"},
 "rg":{"BurntSushi/ripgrep", "^ripgrep-[0-9.]+-aarch64-unknown-linux-gnu\\.tar\\.gz$"},
 "jq":{"jqlang/jq", "^jq-linux-arm64$"},
 "fd":{"sharkdp/fd", "^fd-v[0-9.]+-aarch64-unknown-linux-gnu\\.tar\\.gz$"},
}
func knownTool(name string) bool {
 _,ok:=githubSources[name]
 _,sdk:=sdkPackages[name]
 return name=="codex-acp"||cliTool(name)||name=="node"||name=="go"||name=="rust"||name=="android-build-tools"||ok||sdk
}
func githubTool(ctx context.Context,name string)(toolRelease,error){
 source,ok:=githubSources[name];if !ok{return toolRelease{},fmt.Errorf("unknown tool %s",name)}
 body,err:=toolText(ctx,"https://api.github.com/repos/"+source.repo+"/releases/latest");if err!=nil{return toolRelease{},err}
 var release struct {
  Tag string `json:"tag_name"`
  Assets []struct {
   Name string
   Digest string
   URL string `json:"browser_download_url"`
  }
 }
 if err=json.Unmarshal([]byte(body),&release);err!=nil{return toolRelease{},err}
 if !segment.MatchString(release.Tag){return toolRelease{},fmt.Errorf("invalid release tag")}
 re:=regexp.MustCompile(source.pattern)
 for _,a:=range release.Assets{
  sha:=strings.TrimPrefix(a.Digest,"sha256:")
  if !re.MatchString(a.Name)||a.Digest!="sha256:"+sha||!checksum.MatchString(sha)||
    !strings.HasPrefix(strings.ToLower(a.URL),"https://github.com/"+strings.ToLower(source.repo)+"/releases/download/"){continue}
  version:=release.Tag
  prefix:=strings.TrimSuffix(a.Name,".tar.gz")
  switch name{
  case "python":
   version=strings.TrimPrefix(strings.SplitN(a.Name,"-aarch64-",2)[0],"cpython-")
   prefix="python"
  case "java":prefix=release.Tag
  case "bun":prefix="bun-linux-aarch64"
  case "jq","ninja","git":prefix=""
  case "gradle":prefix=strings.TrimSuffix(a.Name,"-bin.zip")
  }
  if !segment.MatchString(version){return toolRelease{},fmt.Errorf("invalid version")}
  return toolRelease{version,a.URL,sha,prefix},nil
 }
 return toolRelease{},fmt.Errorf("no verified ARM64 asset for %s",name)
}

// Only portable tools with a verified upstream binary use this path.
// Preserve complete SDK/runtime archives; normalize standalone commands to bin/.
func extractTool(ctx context.Context,name string,rel toolRelease,archive,stage string)error{
 switch name{
 case "codex-acp":
  return extractCodexACP(ctx,rel,archive,stage)
 case "bun","ninja":
  z,err:=zip.OpenReader(archive);if err!=nil{return err};defer z.Close()
  expected:=name
  if name=="bun"{expected=rel.prefix+"/bun"}
  for _,f:=range z.File{
   if f.Name!=expected||!f.Mode().IsRegular(){continue}
   if f.UncompressedSize64>uint64(maxToolExpanded){return fmt.Errorf("zip exceeds limit")}
   in,err:=f.Open();if err!=nil{return err}
   defer in.Close()
   return writeToolBinary(in,stage,name)
  }
  return fmt.Errorf("missing %s executable",name)
 case "gradle":
  return unpackGradle(ctx,archive,stage,rel.prefix)
 case "jq":
  f,err:=os.Open(archive);if err!=nil{return err};defer f.Close()
  return writeToolBinary(f,stage,name)
 default:
  if err:=unpackTool(ctx,archive,stage,rel.prefix);err!=nil{return err}
  if name=="git"{
   // Keep all Git helpers and templates. Never adopt Dugite's Desktop-specific
   // system gitconfig (including credential helper settings) as user config.
   for _,required:=range []string{"libexec/git-core/git-remote-https","share/git-core/templates","ssl/cacert.pem"}{
    if _,err:=os.Stat(filepath.Join(stage,required));err!=nil{return fmt.Errorf("missing Git bundle resource %s: %w",required,err)}
   }
   // Do not modify the upstream file tree; runtime supplies explicit Git paths.
  }
  if name=="rg"||name=="fd"||name=="uv"{
   bin:=filepath.Join(stage,"bin")
   if err:=os.MkdirAll(bin,0700);err!=nil{return err}
   commands:=[]string{name}
   if name=="uv"{commands=append(commands,"uvx")}
   for _,command:=range commands{
    if err:=os.Rename(filepath.Join(stage,command),filepath.Join(bin,command));err!=nil{return err}
   }
  }
  return nil
 }
}
// Gradle's architecture-independent binary distribution retains its lib/bin
// structure. Reject links and traversal rather than unpacking arbitrary ZIPs.
func unpackGradle(ctx context.Context,archive,stage,prefix string)error{
 z,err:=zip.OpenReader(archive);if err!=nil{return err};defer z.Close()
 if len(z.File)>200000{return fmt.Errorf("archive entry limit")}
 seen:=map[string]bool{};var total uint64
 for _,f:=range z.File{
  if err:=ctx.Err();err!=nil{return err}
  name:=strings.TrimSuffix(f.Name,"/")
  if name==prefix&&f.FileInfo().IsDir(){continue}
  if !strings.HasPrefix(name,prefix+"/")||strings.Contains(name,"\\"){return fmt.Errorf("invalid Gradle path")}
  rel:=strings.TrimPrefix(name,prefix+"/")
  if rel==""||rel=="."||path.Clean(rel)!=rel||path.IsAbs(rel)||rel==".."||strings.HasPrefix(rel,"../")||seen[rel]||rel==".agclio-source-sha256"{return fmt.Errorf("invalid Gradle entry")}
  seen[rel]=true;dest:=filepath.Join(stage,filepath.FromSlash(rel))
  if f.FileInfo().IsDir(){if err=os.MkdirAll(dest,0700);err!=nil{return err};continue}
  if !f.Mode().IsRegular()||f.UncompressedSize64>uint64(maxToolExpanded)-total{return fmt.Errorf("invalid Gradle file")}
  total+=f.UncompressedSize64
  if err=os.MkdirAll(filepath.Dir(dest),0700);err!=nil{return err}
  in,err:=f.Open();if err!=nil{return err}
  mode:=os.FileMode(0600);if f.Mode().Perm()&0111!=0||rel=="bin/gradle"{mode=0700}
  out,err:=os.OpenFile(dest,os.O_CREATE|os.O_EXCL|os.O_WRONLY,mode)
  if err!=nil{in.Close();return err}
  n,copyErr:=io.Copy(out,io.LimitReader(in,int64(f.UncompressedSize64)+1))
  closeErr:=out.Close();in.Close()
  if copyErr!=nil{return copyErr};if closeErr!=nil{return closeErr}
  if uint64(n)!=f.UncompressedSize64{return fmt.Errorf("invalid Gradle file size")}
 }
 return nil
}
func writeToolBinary(in io.Reader,stage,name string)error{
 dir:=filepath.Join(stage,"bin");if err:=os.MkdirAll(dir,0700);err!=nil{return err}
 out,err:=os.OpenFile(filepath.Join(dir,name),os.O_CREATE|os.O_EXCL|os.O_WRONLY,0700);if err!=nil{return err}
 n,err:=io.Copy(out,io.LimitReader(in,maxToolExpanded+1));closeErr:=out.Close()
 if err!=nil{return err};if closeErr!=nil{return closeErr}
 if n>maxToolExpanded||n==0{return fmt.Errorf("invalid executable size")};return nil
}

// Extract into an empty private stage. Defer links until regular entries
// are complete; reject escape paths, duplicate entries and special files.
func unpackTool(ctx context.Context,archive,stage,prefix string)error{
 f,err:=os.Open(archive);if err!=nil{return err};defer f.Close()
 z,err:=gzip.NewReader(f);if err!=nil{return err};defer z.Close()
 tr:=tar.NewReader(z)
 type link struct{file,target string};var links []link
 seen:=map[string]bool{};var total int64
 for n:=0;;n++{
  if err:=ctx.Err();err!=nil{return err}
  h,err:=tr.Next();if err==io.EOF{break};if err!=nil{return err}
  if n>=200000{return fmt.Errorf("archive entry limit")}
  name:=strings.TrimSuffix(h.Name,"/")
  // Dugite is packaged with tar -C DESTINATION ., unlike prefixed SDK bundles.
  name=strings.TrimPrefix(name,"./")
  if (name==prefix||name==".")&&h.Typeflag==tar.TypeDir{continue}
  if strings.Contains(name,"\\"){return fmt.Errorf("invalid archive path %q",name)}
  rel:=name
  if prefix!=""{
   if !strings.HasPrefix(name,prefix+"/"){return fmt.Errorf("invalid archive path %q",name)}
   rel=strings.TrimPrefix(name,prefix+"/")
  }
  if rel==""||rel=="."||path.Clean(rel)!=rel||rel==".."||strings.HasPrefix(rel,"../")||path.IsAbs(rel)||seen[rel]||rel==".agclio-source-sha256"{return fmt.Errorf("invalid archive entry %q",rel)}
  seen[rel]=true;dest:=filepath.Join(stage,filepath.FromSlash(rel))
  if err=os.MkdirAll(filepath.Dir(dest),0700);err!=nil{return err}
  switch h.Typeflag{
  case tar.TypeDir:
   if err=os.MkdirAll(dest,0700);err!=nil{return err}
  case tar.TypeReg,tar.TypeRegA:
   if h.Size<0||h.Size>maxToolExpanded-total{return fmt.Errorf("expanded archive exceeds limit")};total+=h.Size
   mode:=os.FileMode(0600);if h.Mode&0111!=0{mode=0700}
   out,err:=os.OpenFile(dest,os.O_CREATE|os.O_EXCL|os.O_WRONLY,mode);if err!=nil{return err}
   _,copyErr:=io.CopyN(out,tr,h.Size);closeErr:=out.Close();if copyErr!=nil{return copyErr};if closeErr!=nil{return closeErr}
  case tar.TypeSymlink:
   target:=h.Linkname;resolved:=path.Clean(path.Join(path.Dir(rel),target))
   if target==""||path.IsAbs(target)||strings.Contains(target,"\\")||resolved==".."||strings.HasPrefix(resolved,"../"){return fmt.Errorf("unsafe link %q",rel)}
   links=append(links,link{dest,target})
  default:return fmt.Errorf("unsupported entry %s",rel)
  }
 }
 for _,l:=range links{if err=os.Symlink(l.target,l.file);err!=nil{return err}}
 return nil
}
// Report actual bytes for the current archive at a bounded rate. A total
// is not guessed, since some download responses do not advertise a length.
type toolProgress struct {
 out io.Writer
 bytes int64
 last time.Time
}
func (p *toolProgress) Write(b []byte)(int,error){
 p.bytes+=int64(len(b))
 if time.Since(p.last)>=time.Second{
  fmt.Fprintf(p.out,"AGCLIO_DOWNLOAD_BYTES %d\n",p.bytes)
  p.last=time.Now()
 }
 return len(b),nil
}

// Reuse only fully downloaded, checksum-verified archives. An interrupted
// response is never promoted to the cache. Recheck cached bytes before use.
func downloadAndExtract(ctx context.Context,work *toolWorkspace,rel toolRelease,log io.Writer,extract func(string)error)error{
 expected:=archiveDigest(rel.sha)
 if !checksum.MatchString(expected)&&!(strings.HasPrefix(rel.sha,"sha1:")&&sdkSHA1.MatchString(expected))&&!(strings.HasPrefix(rel.sha,"sha512:")&&len(expected)==128&&validHex(expected)){
  return fmt.Errorf("invalid publisher checksum")
 }
 var digest hash.Hash=sha256.New()
 if strings.HasPrefix(rel.sha,"sha1:"){digest=sha1.New()}
 if strings.HasPrefix(rel.sha,"sha512:"){digest=sha512.New()}
 limit:=int64(maxToolArchive)
 if cliTool(work.name){limit=1<<30}
 if rel.prefix=="ndk-arm64"||rel.prefix=="ndk-official"{limit=maxNDKArchive}
 cache:=filepath.Join(work.dir,"archive-"+expected)
 if info,e:=os.Lstat(cache);e==nil{
  if !info.Mode().IsRegular(){return fmt.Errorf("invalid cached archive")}
  valid,e:=verifyToolArchive(ctx,cache,digest,expected,limit)
  if e!=nil{return e}
  if valid{
   fmt.Fprintln(log,"Reusing verified download; extracting")
   return extract(cache)
  }
  if e=os.Remove(cache);e!=nil{return e}
 }else if !os.IsNotExist(e){return e}
 digest.Reset()
 file,err:=os.CreateTemp(work.dir,".partial-");if err!=nil{return err};defer os.Remove(file.Name())
 fmt.Fprintf(log,"Downloading %s\n",rel.url)
 progress:=&toolProgress{out:log}
 err=toolGet(ctx,rel.url,limit,io.MultiWriter(file,digest,progress))
 closeErr:=file.Close()
 if err!=nil{return err};if closeErr!=nil{return closeErr}
 if hex.EncodeToString(digest.Sum(nil))!=expected{return fmt.Errorf("publisher archive checksum mismatch")}
 if err=ctx.Err();err!=nil{return err}
 if err=os.Rename(file.Name(),cache);err!=nil{return err}
 fmt.Fprintf(log,"AGCLIO_DOWNLOAD_BYTES %d\n",progress.bytes)
 fmt.Fprintln(log,"Verified; extracting")
 return extract(cache)
}
func verifyToolArchive(ctx context.Context,filename string,digest hash.Hash,expected string,limit int64)(bool,error){
 file,err:=os.Open(filename);if err!=nil{return false,err};defer file.Close()
 digest.Reset()
 n,err:=io.Copy(digest,io.LimitReader(contextReader{ctx,file},limit+1))
 if err!=nil{return false,err}
 return n<=limit&&hex.EncodeToString(digest.Sum(nil))==expected,nil
}
func installTool(ctx context.Context,s Store,name string,log io.Writer)error{
 return installToolVersion(ctx,s,name,"",log)
}
func installToolVersion(ctx context.Context,s Store,name,requested string,log io.Writer)error{
 work,err:=openToolWorkspace(s,name)
 if err!=nil{return err}
 defer work.close()
 var releases []toolRelease
 if requested!=""{
  var rel toolRelease
  rel,err=resolveToolVersion(ctx,name,requested)
  releases=[]toolRelease{rel}
 }else if name=="rust"{
  releases,err=rustReleases(ctx)
 }else if name=="android-build-tools"{
  releases,err=androidBuildReleases(ctx)
 }else if name=="android-ndk-28"{
  releases,err=ndkReleases(ctx)
 }else if _,ok:=sdkPackages[name];ok{
  var rel toolRelease
  rel,err=googleSDKRelease(ctx,name)
  releases=[]toolRelease{rel}
 }else{
  var rel toolRelease
  rel,err=latestTool(ctx,name)
  releases=[]toolRelease{rel}
 }
 if err!=nil{return err}
 if len(releases)==0{return fmt.Errorf("empty release")}
 if err=work.keepArchives(releases);err!=nil{return err}
 sourceHash:=releases[0].sha
 if len(releases)>1||strings.HasPrefix(sourceHash,"sha1:")||strings.HasPrefix(sourceHash,"sha512:"){
  hash:=sha256.New()
  for _,rel:=range releases{fmt.Fprintln(hash,rel.sha)}
  sourceHash=hex.EncodeToString(hash.Sum(nil))
 }
 key:=Key{Name:name,Target:toolTarget,Version:releases[0].version}
 dir,err:=s.releaseDir(key);if err!=nil{return err};bin,err:=s.Path(key);if err!=nil{return err}
 if marker,e:=os.ReadFile(filepath.Join(dir,".agclio-source-sha256"));e==nil&&strings.TrimSpace(string(marker))==sourceHash&&requireComponent(name,bin)==nil&&(!cliTool(name)||validateCliELF(bin)==nil){
  fmt.Fprintf(log,"Reusing %s %s\n",name,key.Version)
  if err=s.Activate(key);err!=nil{return err}
  if err=work.clearArchives();err!=nil{fmt.Fprintf(log,"Cache cleanup: %v\n",err)}
  return nil
 }
 legacyOpenCode:=false
 if _,e:=os.Lstat(dir);!os.IsNotExist(e){
  // The original OpenCode installer verified npm integrity but did not write the marker.
  // Adopt only after comparison with freshly verified publisher bytes.
  if name=="opencode"&&e==nil&&validateCliELF(bin)==nil{legacyOpenCode=true}else{return fmt.Errorf("existing unverified release; refusing overwrite")}
 }
 stage,err:=os.MkdirTemp(s.Root,work.stagePrefix());if err!=nil{return err};defer os.RemoveAll(stage)
 for _,rel:=range releases{
  err=downloadAndExtract(ctx,work,rel,log,func(archive string)error{
   if cliTool(name){return extractCli(ctx,name,rel,archive,stage)}
   if name=="rust"{return extractRust(ctx,rel,archive,stage)}
   if name=="android-build-tools"{
    f,e:=os.Open(archive);if e!=nil{return e};defer f.Close()
    return writeToolBinary(f,stage,rel.prefix)
   }
   if name=="android-ndk-28"{return extractNDKPart(ctx,rel,archive,stage)}
   if spec,ok:=sdkPackages[name];ok{return extractSDK(ctx,spec,archive,stage)}
   return extractTool(ctx,name,rel,archive,stage)
  })
  if err!=nil{return err}
 }
 if name=="rust"{
  if err=requireExecutable(filepath.Join(stage,"bin","cargo"));err!=nil{return err}
  if info,e:=os.Stat(filepath.Join(stage,"lib","rustlib",rustHost,"lib"));e!=nil||!info.IsDir(){return fmt.Errorf("missing Rust standard library")}
 }
 if name=="android-build-tools"{
  for _,command:=range androidBuildCommands{
   if err=requireExecutable(filepath.Join(stage,"bin",command));err!=nil{return err}
  }
 }
 if name=="android-ndk-28"{
  if err=adaptNDKBuild(stage);err!=nil{return err}
  if err=validateNDK(stage);err!=nil{return err}
 }
 if err=os.WriteFile(filepath.Join(stage,".agclio-source-sha256"),[]byte(sourceHash+"\n"),0600);err!=nil{return err}
 if err=ctx.Err();err!=nil{return err}
 if legacyOpenCode{
  same,e:=sameCliPayload(ctx,bin,filepath.Join(stage,entrypoint(name)));if e!=nil{return e}
  if !same{return fmt.Errorf("existing OpenCode differs from the verified release; refusing overwrite")}
  if err=os.WriteFile(filepath.Join(dir,".agclio-source-sha256"),[]byte(sourceHash+"\n"),0600);err!=nil{return err}
  if err=s.Activate(key);err!=nil{return err}
 }else if err=s.Publish(key,stage);err!=nil{return err}
 fmt.Fprintf(log,"Installed %s %s\n",name,key.Version)
 // Publishing succeeded; cache cleanup is best-effort, not an install failure.
 if err=work.clearArchives();err!=nil{fmt.Fprintf(log,"Cache cleanup: %v\n",err)}
 return nil
}

// ToolMain is a local installer subcommand, never an HTTP endpoint.
func ToolMain(args []string,stdout,stderr io.Writer)int{
 if len(args)<2||len(args)>3||!knownTool(args[1])||!filepath.IsAbs(args[0]){
  fmt.Fprintln(stderr,"usage: component-tool <absolute-store> <tool> [--accept-android-sdk-license|--clear-cache|--list-versions|--version=VERSION]");return 2
 }
 if len(args)==3&&args[2]=="--clear-cache"{
  work,err:=openToolWorkspace(Store{Root:args[0]},args[1])
  if err==nil{defer work.close();err=work.clearArchives()}
  if err!=nil{fmt.Fprintln(stderr,err);return 1}
  fmt.Fprintln(stdout,"Download cache cleared");return 0
 }
 ctx,cancel:=signal.NotifyContext(context.Background(),os.Interrupt,syscall.SIGTERM);defer cancel()
 if len(args)==3&&args[2]=="--list-versions"{
  choices,err:=onlineToolVersions(ctx,args[1])
  if err!=nil{fmt.Fprintln(stderr,err);return 1}
  for _,choice:=range choices{fmt.Fprintln(stdout,"AGCLIO_TOOL_VERSION "+choice.version)}
  return 0
 }
 if len(args)==3&&strings.HasPrefix(args[2],"--version="){
  version:=strings.TrimPrefix(args[2],"--version=")
  if !versionedTool(args[1])||!segment.MatchString(version){fmt.Fprintln(stderr,"invalid or unsupported tool version");return 2}
  if err:=installToolVersion(ctx,Store{Root:args[0]},args[1],version,stdout);err!=nil{fmt.Fprintln(stderr,err);return 1}
  return 0
 }
 _,sdk:=sdkPackages[args[1]]
 if (sdk&&(len(args)!=3||args[2]!="--accept-android-sdk-license"))||(!sdk&&len(args)!=2){
  fmt.Fprintln(stderr,"explicit Android SDK license acceptance required for Google packages");return 2
 }
 if err:=installTool(ctx,Store{Root:args[0]},args[1],stdout);err!=nil{fmt.Fprintln(stderr,err);return 1};return 0
}
