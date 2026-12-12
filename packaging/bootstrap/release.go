package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"
)

const repository = "m-teschner/maven-dependency-update-analyzer"
const maxAsset = 512 << 20
const protocol = 1

var versionPattern = regexp.MustCompile(`^(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})$`)
var digestPattern = regexp.MustCompile(`^[0-9a-f]{64}$`)

type release struct {
	Tag        string  `json:"tag_name"`
	Draft      bool    `json:"draft"`
	Prerelease bool    `json:"prerelease"`
	Assets     []asset `json:"assets"`
}

type asset struct {
	Name   string `json:"name"`
	URL    string `json:"browser_download_url"`
	Digest string `json:"digest"`
	Size   int64  `json:"size"`
	State  string `json:"state"`
}

type github struct {
	base   string
	client *http.Client
}

func publicGitHub() github {
	return github{"https://api.github.com/repos/" + repository, &http.Client{
		Timeout: 5 * time.Minute,
		CheckRedirect: func(request *http.Request, via []*http.Request) error {
			if len(via) > 3 || !assetHost(request.URL) || via[0].URL.Hostname() != "github.com" {
				return fmt.Errorf("unzulässige GitHub-Weiterleitung")
			}
			return nil
		},
	}}
}

func assetHost(address *url.URL) bool {
	if address.Scheme != "https" || address.User != nil || address.Fragment != "" ||
		(address.Port() != "" && address.Port() != "443") {
		return false
	}
	switch address.Hostname() {
	case "release-assets.githubusercontent.com", "objects.githubusercontent.com", "github-releases.githubusercontent.com":
		return true
	default:
		return false
	}
}

func (g github) get(ctx context.Context, address string, api bool) (*http.Response, error) {
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, address, nil)
	if err != nil {
		return nil, err
	}
	request.Header.Set("User-Agent", "MavenDependencyUpdateAnalyzer")
	if api {
		request.Header.Set("Accept", "application/vnd.github+json")
		request.Header.Set("X-GitHub-Api-Version", "2026-03-10")
	}
	return g.client.Do(request)
}

func (g github) find(ctx context.Context, version string) (release, error) {
	var result release
	suffix := "/latest"
	if version != "" {
		if !versionPattern.MatchString(version) {
			return result, fmt.Errorf("ungültige Version %q", version)
		}
		suffix = "/tags/v" + version
	}
	ctx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	response, err := g.get(ctx, g.base+"/releases"+suffix, true)
	if err != nil {
		return result, err
	}
	defer response.Body.Close()
	if response.StatusCode == http.StatusNotFound && version == "" {
		repo, err := g.get(ctx, g.base, true)
		if err != nil {
			return result, err
		}
		defer repo.Body.Close()
		if repo.StatusCode == http.StatusOK {
			return result, nil
		}
		return result, responseError(repo)
	}
	if response.StatusCode != http.StatusOK {
		return result, responseError(response)
	}
	if err := json.NewDecoder(io.LimitReader(response.Body, 2<<20)).Decode(&result); err != nil {
		return result, err
	}
	discovered, tagged := strings.CutPrefix(result.Tag, "v")
	if !tagged || !versionPattern.MatchString(discovered) || result.Draft || result.Prerelease ||
		(version != "" && version != discovered) {
		return result, fmt.Errorf("ungültiges stabiles GitHub-Release")
	}
	return result, nil
}

func responseError(response *http.Response) error {
	if delay := response.Header.Get("Retry-After"); delay != "" {
		return fmt.Errorf("GitHub HTTP %d (Retry-After %s)", response.StatusCode, delay)
	}
	if response.Header.Get("X-RateLimit-Remaining") == "0" {
		if reset, err := strconv.ParseInt(response.Header.Get("X-RateLimit-Reset"), 10, 64); err == nil {
			return fmt.Errorf("GitHub-Anfragelimit bis %s", time.Unix(reset, 0).Local().Format(time.RFC3339))
		}
	}
	return fmt.Errorf("GitHub HTTP %d", response.StatusCode)
}

func (r release) getAsset(name string) (asset, error) {
	var match asset
	for _, candidate := range r.Assets {
		if candidate.Name != name {
			continue
		}
		expected := "https://github.com/" + repository + "/releases/download/" + r.Tag + "/" + name
		if match.Name != "" || candidate.URL != expected || candidate.State != "uploaded" ||
			candidate.Size <= 0 || candidate.Size > maxAsset || !strings.HasPrefix(candidate.Digest, "sha256:") ||
			!digestPattern.MatchString(strings.TrimPrefix(candidate.Digest, "sha256:")) {
			return asset{}, fmt.Errorf("ungültiges Release-Asset %s", name)
		}
		match = candidate
	}
	if match.Name == "" {
		return asset{}, fmt.Errorf("Release-Asset %s fehlt", name)
	}
	return match, nil
}

func newer(candidate, installed string) bool {
	if candidate == "" {
		return false
	}
	if installed == "" {
		return true
	}
	a, b := strings.Split(candidate, "."), strings.Split(installed, ".")
	for i, part := range a {
		x, _ := strconv.Atoi(part)
		y, _ := strconv.Atoi(b[i])
		if x != y {
			return x > y
		}
	}
	return false
}
