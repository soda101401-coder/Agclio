package codex

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"
)

// The native Cloud CLI shares the manager's binary and credentials. It is a task
// API, not the local app-server thread protocol. No shell or arbitrary flags.
type cloudRequest struct {
	Operation string `json:"operation"`
	TaskID string `json:"task_id"`
	Environment string `json:"environment"`
	Branch string `json:"branch"`
	Prompt string `json:"prompt"`
	Cursor string `json:"cursor"`
	Workspace string `json:"workspace"`
	Attempt int `json:"attempt"`
	Digest string `json:"digest"`
}

type cloudOutput struct {
	Output string `json:"output"`
	ExitCode int `json:"exit_code"`
	Digest string `json:"digest,omitempty"`
}

const cloudOutputLimit = 2 * 1024 * 1024

type boundedCloudBuffer struct {
	buffer bytes.Buffer
	overflow bool
}

func (b *boundedCloudBuffer) Len() int { return b.buffer.Len() }
func (b *boundedCloudBuffer) String() string { return b.buffer.String() }

func (b *boundedCloudBuffer) Write(p []byte) (int, error) {
	remaining := cloudOutputLimit - b.Len()
	if len(p) > remaining {
		b.overflow = true
		prefix := p[:remaining]
		_, _ = b.buffer.Write(prefix)
		return len(p), nil
	}
	return b.buffer.Write(p)
}

func cloudArg(s string, max int) bool {
	return s != "" && len(s) <= max && !strings.HasPrefix(s, "-") &&
		!strings.ContainsAny(s, "\x00\r\n")
}

func (r cloudRequest) args() ([]string, error) {
	if r.Attempt < 0 || r.Attempt > 4 {
		return nil, errors.New("invalid attempt")
	}
	switch r.Operation {
	case "list":
		args := []string{"cloud", "list", "--json", "--limit", "20"}
		if r.Cursor != "" {
			if !cloudArg(r.Cursor, 4096) { return nil, errors.New("invalid cursor") }
			args = append(args, "--cursor", r.Cursor)
		}
		return args, nil
	case "submit":
		if !cloudArg(r.Environment, 512) || strings.TrimSpace(r.Prompt) == "" ||
			len(r.Prompt) > 65536 || strings.ContainsRune(r.Prompt, 0) {
			return nil, errors.New("environment and task prompt required")
		}
		args := []string{"cloud", "exec", "--env", r.Environment, "--attempts", "1"}
		if r.Branch != "" {
			if !cloudArg(r.Branch, 512) { return nil, errors.New("invalid branch") }
			args = append(args, "--branch", r.Branch)
		}
		return append(args, "--", r.Prompt), nil
	case "status", "diff", "apply":
		if !cloudArg(r.TaskID, 512) { return nil, errors.New("invalid task identifier") }
		op := r.Operation
		if op == "apply" { op = "diff" } // apply only the exact, reviewed bytes below
		args := []string{"cloud", op, r.TaskID}
		if op == "diff" && r.Attempt > 0 {
			args = append(args, "--attempt", fmt.Sprint(r.Attempt))
		}
		return args, nil
	default:
		return nil, errors.New("unknown cloud operation")
	}
}

func runCloudCommand(cmd *exec.Cmd) (cloudOutput, error) {
	var stdout, stderr boundedCloudBuffer
	cmd.Stdout, cmd.Stderr = &stdout, &stderr
	err := cmd.Run()
	if stdout.overflow || stderr.overflow { return cloudOutput{}, errors.New("cloud command output exceeded limit") }
	result := cloudOutput{Output: stdout.String()}
	if err == nil { return result, nil }
	var exit *exec.ExitError
	if errors.As(err, &exit) {
		result.ExitCode = exit.ExitCode()
		if strings.TrimSpace(result.Output) == "" { result.Output = stderr.String() }
		return result, nil
	}
	return cloudOutput{}, err
}

func cloudDigest(text string) string {
	sum := sha256.Sum256([]byte(text))
	return hex.EncodeToString(sum[:])
}

func (m *Manager) cloudDirectory(path string) (string, error) {
	if path == "" { return m.HomeDir, nil }
	if !filepath.IsAbs(path) || strings.ContainsRune(path, 0) { return "", errors.New("absolute workspace required") }
	dir, err := filepath.EvalSymlinks(path)
	if err != nil { return "", err }
	info, err := os.Stat(dir)
	if err != nil { return "", err }
	if !info.IsDir() { return "", errors.New("workspace is not a directory") }
	return dir, nil
}

// Use Git's own patch validation and apply the reviewed bytes, not a second
// potentially changed cloud attempt. Require a clean, explicit repository root.
func (m *Manager) applyReviewedCloudPatch(ctx context.Context, dir, patch, digest string) (cloudOutput, error) {
	if patch == "" || cloudDigest(patch) != digest { return cloudOutput{}, errors.New("cloud diff changed; review again") }
	git, err := exec.LookPath("git")
	if err != nil { return cloudOutput{}, errors.New("git not installed") }
	run := func(input string, args ...string) (cloudOutput, error) {
		cmd := m.command(ctx, git, args...)
		cmd.Dir = dir
		cmd.Stdin = strings.NewReader(input)
		return runCloudCommand(cmd)
	}
	root, err := run("", "rev-parse", "--show-toplevel")
	if err != nil { return cloudOutput{}, err }
	if root.ExitCode != 0 || filepath.Clean(strings.TrimSpace(root.Output)) != filepath.Clean(dir) {
		return cloudOutput{}, errors.New("select the root of a local Git repository")
	}
	clean, err := run("", "status", "--porcelain", "--untracked-files=all")
	if err != nil { return cloudOutput{}, err }
	if clean.ExitCode != 0 || strings.TrimSpace(clean.Output) != "" {
		return cloudOutput{}, errors.New("working tree must be clean before applying cloud changes")
	}
	check, err := run(patch, "apply", "--check", "--")
	if err != nil { return cloudOutput{}, err }
	if check.ExitCode != 0 { return check, nil }
	return run(patch, "apply", "--")
}

func (m *Manager) handleCloud(w http.ResponseWriter, r *http.Request) {
	fail := func(message string) {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": message})
	}
	var request cloudRequest
	decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, 128<<10))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&request); err != nil { fail("invalid cloud request"); return }
	args, err := request.args()
	if err != nil { fail(err.Error()); return }
	if request.Operation == "apply" && (request.Workspace == "" || len(request.Digest) != 64 || request.Attempt == 0) {
		fail("review a specific attempt and select a repository first"); return
	}
	dir, err := m.cloudDirectory(request.Workspace)
	if err != nil { fail(err.Error()); return }
	bin, err := m.ResolveBinary()
	if err != nil { fail(err.Error()); return }
	ctx, cancel := context.WithTimeout(r.Context(), 90*time.Second)
	defer cancel()
	cmd := m.command(ctx, bin, args...)
	cmd.Dir = dir
	result, err := runCloudCommand(cmd)
	if ctx.Err() != nil { fail("cloud request interrupted; refresh task history before retrying"); return }
	if err != nil { fail(err.Error()); return }
	if request.Operation == "diff" && result.ExitCode == 0 {
		result.Digest = cloudDigest(result.Output)
	}
	if request.Operation == "apply" && result.ExitCode == 0 {
		result, err = m.applyReviewedCloudPatch(ctx, dir, result.Output, request.Digest)
		if err != nil { fail(err.Error()); return }
		if ctx.Err() != nil { fail("apply interrupted; inspect working tree"); return }
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "result": result})
}
