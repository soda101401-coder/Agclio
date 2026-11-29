package components

import (
	"archive/tar"
	"compress/gzip"
	"context"
	"crypto/sha512"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
)

// The maintained adapter publishes a self-contained ESM bundle. Its only
// external dependency is Codex, supplied through CODEX_PATH by our runtime.
// Reuse the shared Node and Codex instead of installing a second npm tree.
func codexACPRelease(ctx context.Context) (toolRelease, error) {
	raw, err := toolText(ctx, "https://registry.npmjs.org/@agentclientprotocol%2fcodex-acp/latest")
	if err != nil { return toolRelease{}, err }
	var meta struct {
		Name, Version string
		Dist struct { Tarball, Integrity string }
	}
	if err = json.Unmarshal([]byte(raw), &meta); err != nil { return toolRelease{}, err }
	if meta.Name != "@agentclientprotocol/codex-acp" || !segment.MatchString(meta.Version) ||
		!strings.HasPrefix(meta.Dist.Tarball, "https://registry.npmjs.org/@agentclientprotocol/codex-acp/-/") ||
		!strings.HasPrefix(meta.Dist.Integrity, "sha512-") {
		return toolRelease{}, fmt.Errorf("invalid Codex ACP package metadata")
	}
	digest, err := base64.StdEncoding.DecodeString(strings.TrimPrefix(meta.Dist.Integrity, "sha512-"))
	if err != nil || len(digest) != sha512.Size { return toolRelease{}, fmt.Errorf("invalid Codex ACP integrity") }
	return toolRelease{meta.Version, meta.Dist.Tarball, "sha512:"+hex.EncodeToString(digest), ""}, nil
}

const codexACPLauncher = `#!/bin/sh
set -e
if [ -z "${CODEX_PATH:-}" ]; then
    CODEX_PATH=$(command -v codex) || { echo "Install a compatible Codex CLI first." >&2; exit 127; }
    export CODEX_PATH
fi
if ! command -v node >/dev/null 2>&1; then
    echo "Install shared Node.js or a compatible guest Node.js first." >&2
    exit 127
fi
base=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
exec node "$base/lib/index.mjs" "$@"
`

func extractCodexACP(ctx context.Context, rel toolRelease, archive, stage string) error {
	f, err := os.Open(archive); if err != nil { return err }; defer f.Close()
	z, err := gzip.NewReader(f); if err != nil { return err }; defer z.Close()
	r := tar.NewReader(z)
	if err = os.MkdirAll(filepath.Join(stage,"lib"),0700); err != nil { return err }
	seen := map[string]bool{}
	var manifest struct {
		Name, Version, Type string
		Bin map[string]string
		Dependencies map[string]string
	}
	for {
		if err = ctx.Err(); err != nil { return err }
		h,e := r.Next(); if e == io.EOF { break }; if e != nil { return e }
		if h.Name!="package/dist/index.js" && h.Name!="package/package.json" && h.Name!="package/LICENSE" { continue }
		if seen[h.Name] || h.Typeflag!=tar.TypeReg || h.Size<=0 || h.Size>64<<20 {
			return fmt.Errorf("invalid Codex ACP entry")
		}
		seen[h.Name]=true
		if h.Name=="package/package.json" {
			if h.Size>1<<20 { return fmt.Errorf("invalid Codex ACP manifest size") }
			b,e:=io.ReadAll(r); if e!=nil{return e}
			if e=json.Unmarshal(b,&manifest); e!=nil{return e}
			continue
		}
		dest:=filepath.Join(stage,"lib","index.mjs")
		if h.Name=="package/LICENSE" { dest=filepath.Join(stage,"LICENSE") }
		out,e:=os.OpenFile(dest,os.O_CREATE|os.O_EXCL|os.O_WRONLY,0600)
		if e!=nil{return e}
		n,e:=io.Copy(out,contextReader{ctx,r})
		closeErr:=out.Close()
		if e!=nil{return e};if closeErr!=nil{return closeErr};if n!=h.Size{return fmt.Errorf("incomplete adapter bundle")}
	}
	if !seen["package/dist/index.js"] || manifest.Name!="@agentclientprotocol/codex-acp" ||
		manifest.Version!=rel.version || manifest.Type!="module" ||
		manifest.Bin["codex-acp"]!="dist/index.js" || manifest.Dependencies["@openai/codex"]=="" {
		return fmt.Errorf("unsupported Codex ACP package layout")
	}
	if err=os.MkdirAll(filepath.Join(stage,"bin"),0700);err!=nil{return err}
	if err=os.WriteFile(filepath.Join(stage,"lib","codex-version"),[]byte(manifest.Dependencies["@openai/codex"]+"\n"),0600);err!=nil{return err}
	return os.WriteFile(filepath.Join(stage,"bin","codex-acp"),[]byte(codexACPLauncher),0700)
}
