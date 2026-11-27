package plugins

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"strings"
)

// Repo is a public GitHub repository; Ref is a branch or tag, empty for the default branch.
type Repo struct {
	Owner, Name, Ref string
}

func (r Repo) slug() string { return r.Owner + "/" + r.Name }

// ref is what GitHub URLs accept for this repo; "HEAD" is the default branch on raw, archive and tree URLs.
func (r Repo) ref() string {
	if r.Ref == "" {
		return "HEAD"
	}
	return r.Ref
}

var (
	repoName = `[A-Za-z0-9_.-]+`
	treeURL  = regexp.MustCompile(`^(` + repoName + `)/(` + repoName + `)/tree/(.+)$`)
	plainRef = regexp.MustCompile(`^(` + repoName + `)/(` + repoName + `)(?:@(.+))?$`)
	ghPrefix = regexp.MustCompile(`^(https?://)?(www\.)?github\.com/`)
)

// ParseRepo accepts owner/repo, owner/repo@ref, https://github.com/owner/repo and …/tree/ref URLs.
func ParseRepo(input string) (Repo, error) {
	text := strings.TrimSuffix(strings.TrimSuffix(strings.TrimSpace(input), "/"), ".git")
	text = ghPrefix.ReplaceAllString(text, "")
	m := treeURL.FindStringSubmatch(text)
	if m == nil {
		m = plainRef.FindStringSubmatch(text)
	}
	if m == nil {
		return Repo{}, errors.New("Use owner/repo, owner/repo@branch or a github.com repository URL")
	}
	ref := m[3]
	if ref != "" && (strings.ContainsAny(ref, " \t\n") || !validPath(ref)) {
		return Repo{}, fmt.Errorf("Invalid branch or tag: %s", ref)
	}
	return Repo{m[1], m[2], ref}, nil
}

func validPath(p string) bool {
	for _, part := range strings.Split(p, "/") {
		if part == "" || part == "." || part == ".." {
			return false
		}
	}
	return true
}

func encodePath(p string) string {
	parts := strings.Split(p, "/")
	for i, part := range parts {
		parts[i] = url.PathEscape(part)
	}
	return strings.Join(parts, "/")
}

func (m *Manager) rawURL(r Repo, file string) string {
	return fmt.Sprintf("https://raw.githubusercontent.com/%s/%s/%s/%s", r.Owner, r.Name, encodePath(r.ref()), encodePath(file))
}

func (m *Manager) get(u string) (*http.Response, error) {
	req, err := http.NewRequest(http.MethodGet, u, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("User-Agent", "Agclio")
	return m.client.Do(req)
}

// text returns a small text file, or ok=false if it doesn't exist.
func (m *Manager) text(u string) (string, bool, error) {
	resp, err := m.get(u)
	if err != nil {
		return "", false, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusNotFound {
		return "", false, nil
	}
	if resp.StatusCode != http.StatusOK {
		return "", false, fmt.Errorf("HTTP %d reading %s", resp.StatusCode, path.Base(u))
	}
	data, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20+1))
	if err != nil {
		return "", false, err
	}
	if len(data) > 1<<20 {
		return "", false, fmt.Errorf("%s is too large", path.Base(u))
	}
	return string(data), true, nil
}

type treeEntry struct {
	Path string `json:"path"`
	Type string `json:"type"`
	Size int64  `json:"size"`
}

// tree lists every file in the repository with one GitHub API call.
func (m *Manager) tree(r Repo) ([]treeEntry, error) {
	req, _ := http.NewRequest(http.MethodGet, fmt.Sprintf("https://api.github.com/repos/%s/%s/git/trees/%s?recursive=1", r.Owner, r.Name, encodePath(r.ref())), nil)
	req.Header.Set("User-Agent", "Agclio")
	req.Header.Set("Accept", "application/vnd.github+json")
	resp, err := m.client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	switch {
	case resp.StatusCode == http.StatusForbidden || resp.StatusCode == http.StatusTooManyRequests:
		return nil, errors.New("GitHub API limit reached; try again later")
	case resp.StatusCode == http.StatusNotFound:
		return nil, errors.New("Repository or branch not found (private repositories are not supported)")
	case resp.StatusCode != http.StatusOK:
		return nil, fmt.Errorf("GitHub API HTTP %d", resp.StatusCode)
	}
	var body struct {
		Tree      []treeEntry `json:"tree"`
		Truncated bool        `json:"truncated"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&body); err != nil {
		return nil, err
	}
	if body.Truncated {
		return nil, errors.New("Repository is too large to list")
	}
	var files []treeEntry
	for _, e := range body.Tree {
		if e.Type == "blob" {
			files = append(files, e)
		}
	}
	return files, nil
}

func (m *Manager) downloadFile(u, dest, rel string) error {
	target, err := safeTarget(dest, rel)
	if err != nil {
		return err
	}
	resp, err := m.get(u)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("HTTP %d for %s", resp.StatusCode, rel)
	}
	return writeLimited(resp.Body, target, maxFileBytes)
}

func safeTarget(root, rel string) (string, error) {
	if !validPath(rel) {
		return "", fmt.Errorf("Unsafe file path in repository: %s", rel)
	}
	target := filepath.Join(root, filepath.FromSlash(rel))
	if !strings.HasPrefix(target, filepath.Clean(root)+string(os.PathSeparator)) {
		return "", fmt.Errorf("Unsafe file path in repository: %s", rel)
	}
	return target, os.MkdirAll(filepath.Dir(target), 0o755)
}

func writeLimited(r io.Reader, target string, limit int64) error {
	out, err := os.OpenFile(target, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o644)
	if err != nil {
		return err
	}
	n, err := io.Copy(out, io.LimitReader(r, limit+1))
	if cerr := out.Close(); err == nil {
		err = cerr
	}
	if err == nil && n > limit {
		err = fmt.Errorf("%s is larger than 32 MiB", filepath.Base(target))
	}
	if err != nil {
		os.Remove(target)
	}
	return err
}
