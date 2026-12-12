package main

import (
	"archive/zip"
	"context"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestMain(m *testing.M) {
	if len(os.Args) > 1 && os.Args[1] == "--enable-native-access=ALL-UNNAMED" {
		var session, version string
		for _, arg := range os.Args[2:] {
			if value, found := strings.CutPrefix(arg, "-Dmdua.install.session="); found {
				session = value
			}
			if value, found := strings.CutPrefix(arg, "-Dmdua.install.version="); found {
				version = value
			}
		}
		if version == os.Getenv("MDUA_TEST_FAIL_VERSION") {
			os.Exit(4)
		}
		if err := writeText(filepath.Join(session, "ready"), version); err != nil {
			os.Exit(5)
		}
		time.Sleep(300 * time.Millisecond)
		os.Exit(0)
	}
	os.Exit(m.Run())
}

func TestActivationPreservesCurrentUntilNewProcessIsReady(t *testing.T) {
	i := installation{root: t.TempDir()}
	for _, version := range []string{"1.0.0", "1.1.0", "1.2.0"} {
		writeFixtureVersion(t, i.root, version)
	}
	current := filepath.Join(i.root, "current-version.txt")
	if err := writeText(current, "1.0.0\n"); err != nil {
		t.Fatal(err)
	}
	if err := i.supervise("1.0.0", "1.1.0", false, true); err != nil {
		t.Fatal(err)
	}
	if active, previous, err := i.versions(); err != nil || active != "1.1.0" || previous != "1.0.0" {
		t.Fatalf("unexpected version pointer after READY: %q, %q, %v", active, previous, err)
	}
	t.Setenv("MDUA_TEST_FAIL_VERSION", "1.2.0")
	if err := i.supervise("1.1.0", "1.2.0", false, true); err != nil {
		t.Fatal(err)
	}
	if active, previous, err := i.versions(); err != nil || active != "1.1.0" || previous != "1.0.0" {
		t.Fatalf("failed candidate changed version pointer: %q, %q, %v", active, previous, err)
	}
}

func writeFixtureVersion(t *testing.T, root, version string) {
	t.Helper()
	classifier := strings.TrimSuffix(platform, "-x64")
	if classifier == "windows" {
		classifier = "win"
	}
	program, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	programBytes, err := os.ReadFile(program)
	if err != nil {
		t.Fatal(err)
	}
	directory := filepath.Join(root, "versions", version)
	files := append(requiredFiles(), ".verified", "lib/javafx-graphics-25.0.5-"+classifier+".jar",
		"maven/boot/plexus-classworlds-2.jar", "maven/lib/maven-core-3.9.15.jar")
	for _, name := range files {
		filename := filepath.Join(directory, filepath.FromSlash(name))
		if err := os.MkdirAll(filepath.Dir(filename), 0700); err != nil {
			t.Fatal(err)
		}
		contents := []byte(version + "\n")
		if strings.HasPrefix(name, "runtime/bin/") {
			contents = programBytes
		}
		if err := os.WriteFile(filename, contents, 0755); err != nil {
			t.Fatal(err)
		}
	}
}

type transportFunc func(*http.Request) (*http.Response, error)

func (transport transportFunc) RoundTrip(request *http.Request) (*http.Response, error) {
	return transport(request)
}

func TestPublicAssetChecksAndCache(t *testing.T) {
	const payload = "release asset"
	name := "mdua-1.10.0-app.zip"
	expected := asset{name, "https://github.com/" + repository + "/releases/download/v1.10.0/" + name,
		fmt.Sprintf("sha256:%x", sha256.Sum256([]byte(payload))), int64(len(payload)), "uploaded"}
	r := release{Tag: "v1.10.0", Assets: []asset{expected}}
	var downloads int
	api := github{"https://api.github.com/repos/" + repository, &http.Client{Transport: transportFunc(func(request *http.Request) (*http.Response, error) {
		if request.Header.Get("Authorization") != "" {
			t.Error("public client sent an authorization header")
		}
		body := payload
		if request.URL.Host == "api.github.com" {
			data, _ := json.Marshal(r)
			body = string(data)
		} else {
			downloads++
		}
		return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(body)), Header: make(http.Header)}, nil
	})}}
	ctx := context.Background()
	result, err := api.find(ctx, "")
	if err != nil || !newer(strings.TrimPrefix(result.Tag, "v"), "1.9.0") {
		t.Fatalf("latest stable release did not compare numerically: %v", err)
	}
	verified, err := result.getAsset(name)
	if err != nil {
		t.Fatal(err)
	}
	i := installation{t.TempDir(), api}
	for range 2 {
		if _, err := i.download(ctx, verified); err != nil {
			t.Fatal(err)
		}
	}
	if downloads != 1 {
		t.Fatalf("verified cached digest was downloaded %d times", downloads)
	}
	verified.Digest = "sha256:" + strings.Repeat("0", 64)
	if _, err := i.download(ctx, verified); err == nil {
		t.Fatal("incorrect digest was accepted")
	}
	r.Assets[0].URL = "https://example.com/other.zip"
	if _, err := r.getAsset(name); err == nil {
		t.Fatal("foreign download URL was accepted")
	}
}

func TestArchiveTraversalIsRejected(t *testing.T) {
	root := t.TempDir()
	source := filepath.Join(root, "bad.zip")
	err := writeZip(source, func(writer *zip.Writer) error {
		for _, file := range []string{manifestName, "app/../../escape"} {
			if _, err := zipFile(writer, file, 0644, strings.NewReader("x")); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := unpack(source, root, "app", "1.0.0"); err == nil {
		t.Fatal("archive traversal entry was accepted")
	}
}

func TestDistributionArchiveCannotEscapeDestination(t *testing.T) {
	root := t.TempDir()
	archive := filepath.Join(root, "distribution.zip")
	err := writeZip(archive, func(writer *zip.Writer) error {
		_, err := zipFile(writer, "distribution/../escape", 0644, strings.NewReader("x"))
		return err
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := expandDistribution(archive, filepath.Join(root, "runtime"), false); err == nil {
		t.Fatal("distribution traversal entry was accepted")
	}
}
