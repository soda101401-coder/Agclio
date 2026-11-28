package components

import (
	"archive/tar"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"crypto/sha512"
	"debug/elf"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/url"
	"os"
	"path/filepath"
	"strings"
)

// These are publisher-verified portable payloads. The Android process only
// downloads and validates ELF metadata; the selected runtime executes them.
func cliTool(name string) bool {
	switch name {
	case "opencode", "claude", "codex", "agy":
		return true
	default:
		return false
	}
}

func cliRelease(ctx context.Context, name string) (toolRelease, error) {
	switch name {
	case "agy":
		const manifestURL = "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/linux_arm64.json"
		raw,err:=toolText(ctx,manifestURL);if err!=nil{return toolRelease{},err}
		var manifest struct { Version, URL, SHA512 string }
		if err=json.Unmarshal([]byte(raw),&manifest);err!=nil{return toolRelease{},err}
		parsed,err:=url.Parse(manifest.URL)
		if err!=nil||parsed.Scheme!="https"||parsed.Host==""||parsed.User!=nil||
			!segment.MatchString(manifest.Version)||len(manifest.SHA512)!=128||!validHex(manifest.SHA512){
			return toolRelease{},fmt.Errorf("invalid AGY publisher manifest")
		}
		return toolRelease{manifest.Version,manifest.URL,"sha512:"+manifest.SHA512,""},nil
	case "codex":
		// Preserve the complete official standalone package, including rg,
		// bubblewrap, metadata and any additional helper binaries.
		return githubTool(ctx, name)
	case "claude":
		const base = "https://downloads.claude.ai/claude-code-releases"
		raw, err := toolText(ctx, base+"/latest")
		if err != nil { return toolRelease{}, err }
		version := strings.TrimSpace(raw)
		if !segment.MatchString(version) { return toolRelease{}, fmt.Errorf("invalid Claude release") }
		raw, err = toolText(ctx, base+"/"+version+"/manifest.json")
		if err != nil { return toolRelease{}, err }
		var manifest struct {
			Platforms map[string]struct { Checksum string `json:"checksum"` } `json:"platforms"`
		}
		if err = json.Unmarshal([]byte(raw), &manifest); err != nil { return toolRelease{}, err }
		sha := manifest.Platforms[toolTarget].Checksum
		if !checksum.MatchString(sha) { return toolRelease{}, fmt.Errorf("missing Claude publisher checksum") }
		return toolRelease{version, base+"/"+version+"/"+toolTarget+"/claude", sha, ""}, nil
	case "opencode":
		raw, err := toolText(ctx, "https://opencode.ai/update/api/latest/cli/npm")
		if err != nil { return toolRelease{}, err }
		var latest struct {
			Version string `json:"version"`
			Package string `json:"package"`
			Metadata struct { Package string `json:"package"` } `json:"metadata"`
		}
		if err = json.Unmarshal([]byte(raw), &latest); err != nil { return toolRelease{}, err }
		pkg := latest.Metadata.Package
		if pkg == "" { pkg = latest.Package }
		if pkg == "" { pkg = "@opencode/cli" }
		if !segment.MatchString(latest.Version) || pkg != "@opencode/cli" {
			return toolRelease{}, fmt.Errorf("invalid OpenCode release metadata")
		}
		pkg += "-"+toolTarget
		raw, err = toolText(ctx, "https://registry.npmjs.org/"+url.PathEscape(pkg)+"/"+latest.Version)
		if err != nil { return toolRelease{}, err }
		var meta struct {
			Dist struct { Tarball string `json:"tarball"`; Integrity string `json:"integrity"` } `json:"dist"`
		}
		if err = json.Unmarshal([]byte(raw), &meta); err != nil { return toolRelease{}, err }
		digest, err := base64.StdEncoding.DecodeString(strings.TrimPrefix(meta.Dist.Integrity,"sha512-"))
		if err != nil || !strings.HasPrefix(meta.Dist.Integrity,"sha512-") || len(digest) != sha512.Size ||
			!strings.HasPrefix(meta.Dist.Tarball,"https://registry.npmjs.org/") {
			return toolRelease{}, fmt.Errorf("missing verified OpenCode release")
		}
		return toolRelease{latest.Version,meta.Dist.Tarball,"sha512:"+hex.EncodeToString(digest),""},nil
	default:
		return toolRelease{}, fmt.Errorf("unknown CLI %s", name)
	}
}

func extractCli(ctx context.Context, name string, rel toolRelease, archive, stage string) error {
	switch name {
	case "codex":
		if err := unpackTool(ctx,archive,stage,""); err != nil { return err }
		raw,err := os.ReadFile(filepath.Join(stage,"codex-package.json"))
		if err != nil { return err }
		var metadata struct { Version, Target, Entrypoint string }
		if err = json.Unmarshal(raw,&metadata); err != nil { return err }
		if metadata.Version != strings.TrimPrefix(rel.version,"rust-v") ||
			metadata.Target != "aarch64-unknown-linux-musl" || metadata.Entrypoint != "bin/codex" {
			return fmt.Errorf("invalid Codex standalone package metadata")
		}
		for _, path := range []string{"codex-path/rg","codex-resources/bwrap"} {
			if err = requireExecutable(filepath.Join(stage,path)); err != nil { return err }
		}
	case "claude":
		in,err:=os.Open(archive);if err!=nil{return err};defer in.Close()
		if err=writeCliBinary(ctx,in,filepath.Join(stage,name),maxToolExpanded);err!=nil{return err}
	case "opencode", "agy":
		entry := "package/bin/opencode"
		if name=="agy"{entry="antigravity"}
		in,err:=os.Open(archive);if err!=nil{return err};defer in.Close()
		z,err:=gzip.NewReader(in);if err!=nil{return err};defer z.Close()
		tr:=tar.NewReader(z)
		found:=false
		for {
			if err=ctx.Err();err!=nil{return err}
			h,e:=tr.Next();if e==io.EOF{break};if e!=nil{return e}
			if strings.TrimPrefix(h.Name,"./")!=entry{continue}
			if found||h.Typeflag!=tar.TypeReg||h.Size<=0||h.Size>maxToolExpanded{return fmt.Errorf("invalid %s executable",name)}
			if e=writeCliBinary(ctx,tr,filepath.Join(stage,name),h.Size);e!=nil{return e}
			found=true
		}
		if !found{return fmt.Errorf("missing %s executable",name)}
	}
	return validateCliELF(filepath.Join(stage,entrypoint(name)))
}

func writeCliBinary(ctx context.Context,in io.Reader,dest string,max int64)error{
	out,err:=os.OpenFile(dest,os.O_CREATE|os.O_EXCL|os.O_WRONLY,0700)
	if err!=nil{return err}
	n,err:=io.Copy(out,io.LimitReader(contextReader{ctx,in},max+1))
	closeErr:=out.Close()
	if err!=nil{return err};if closeErr!=nil{return closeErr}
	if n<=0||n>max{return fmt.Errorf("invalid CLI executable size")}
	return nil
}

// Never execute a Linux payload under the Android installer merely to verify it.
func validateCliELF(path string)error{
	if err:=requireExecutable(path);err!=nil{return err}
	f,err:=elf.Open(path);if err!=nil{return err};defer f.Close()
	if f.Class!=elf.ELFCLASS64||f.Data!=elf.ELFDATA2LSB||f.Machine!=elf.EM_AARCH64||
		(f.Type!=elf.ET_EXEC&&f.Type!=elf.ET_DYN){return fmt.Errorf("incompatible CLI ELF")}
	for _,p:=range f.Progs{
		if p.Type!=elf.PT_INTERP{continue}
		if p.Filesz<2||p.Filesz>4096{return fmt.Errorf("invalid CLI interpreter")}
		b,err:=io.ReadAll(p.Open());if err!=nil{return err}
		if len(b)==0||b[len(b)-1]!=0||!strings.Contains(string(b),"ld-linux"){
			return fmt.Errorf("CLI is not compatible with glibc Linux")
		}
	}
	return nil
}

func archiveDigest(value string) string {
	return strings.TrimPrefix(strings.TrimPrefix(value,"sha1:"),"sha512:")
}

func validHex(value string) bool {
	_,err:=hex.DecodeString(value)
	return err==nil&&value==strings.ToLower(value)
}

func sameCliPayload(ctx context.Context,a,b string)(bool,error){
	sum:=func(path string)(string,error){
		f,err:=os.Open(path);if err!=nil{return "",err};defer f.Close()
		h:=sha256.New()
		if _,err=io.Copy(h,contextReader{ctx,f});err!=nil{return "",err}
		return hex.EncodeToString(h.Sum(nil)),nil
	}
	x,err:=sum(a);if err!=nil{return false,err}
	y,err:=sum(b);return x==y,err
}
