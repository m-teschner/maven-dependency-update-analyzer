package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
)

type installation struct {
	root string
	api  github
}

var interruptedVersion = regexp.MustCompile(`^\.installing-[0-9]+$`)
var interruptedFile = regexp.MustCompile(`^\.mdua-[0-9]+$`)

func requireSpace(directory string, bytes uint64) error {
	available, err := availableSpace(directory)
	if err != nil {
		return err
	}
	if available < bytes {
		return fmt.Errorf("nicht genug freier Speicher in %s", directory)
	}
	return nil
}

func (i installation) dir(name string) (string, error) {
	directory := filepath.Join(i.root, name)
	if err := os.MkdirAll(directory, 0700); err != nil {
		return "", err
	}
	info, err := os.Lstat(directory)
	if err != nil {
		return "", err
	}
	if !info.IsDir() || info.Mode().Type() != os.ModeDir {
		return "", fmt.Errorf("ungültiger Installationsordner %q", directory)
	}
	return directory, nil
}

func (i installation) versions() (string, string, error) {
	value, err := readSmall(filepath.Join(i.root, "current-version.txt"), 128)
	if errors.Is(err, os.ErrNotExist) {
		return "", "", nil
	}
	if err != nil {
		return "", "", err
	}
	current, previous, _ := strings.Cut(strings.TrimSpace(value), "\n")
	if !versionPattern.MatchString(current) || (previous != "" && !versionPattern.MatchString(previous)) {
		return "", "", fmt.Errorf("ungültiger Versionszeiger")
	}
	return current, previous, nil
}

func readSmall(filename string, max int64) (string, error) {
	info, err := os.Lstat(filename)
	if err != nil {
		return "", err
	}
	if !info.Mode().IsRegular() || info.Size() > max {
		return "", fmt.Errorf("ungültige Zustandsdatei %q", filename)
	}
	file, err := os.Open(filename)
	if err != nil {
		return "", err
	}
	defer file.Close()
	content, err := io.ReadAll(io.LimitReader(file, max+1))
	if int64(len(content)) > max {
		return "", fmt.Errorf("Zustandsdatei ist zu groß")
	}
	return string(content), err
}

func atomicWrite(destination string, mode os.FileMode, write func(io.Writer) error) error {
	file, err := os.CreateTemp(filepath.Dir(destination), ".mdua-*")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	writeErr := file.Chmod(mode)
	if writeErr == nil {
		writeErr = write(file)
	}
	if writeErr == nil {
		writeErr = file.Sync()
	}
	closeErr := file.Close()
	if writeErr != nil {
		return writeErr
	}
	if closeErr != nil {
		return closeErr
	}
	return replaceFile(file.Name(), destination)
}

func writeText(filename, content string) error {
	return atomicWrite(filename, 0600, func(output io.Writer) error {
		_, err := io.WriteString(output, content)
		return err
	})
}

func requiredFiles() []string {
	files := []string{"app/analyzer.jar", "maven/bin/m2.conf", "maven/conf/settings.xml", "runtime/bin/" + executable("java")}
	if platform == "windows-x64" {
		files = append(files, "runtime/bin/javaw.exe")
	}
	return files
}

func (i installation) installed(version string) (string, error) {
	if !versionPattern.MatchString(version) {
		return "", fmt.Errorf("ungültige installierte Version")
	}
	directory := filepath.Join(i.root, "versions", version)
	info, err := os.Lstat(directory)
	if err != nil || !info.IsDir() || info.Mode().Type() != os.ModeDir {
		return "", fmt.Errorf("Versionsordner %s fehlt oder ist ungültig", version)
	}
	marker, err := readSmall(filepath.Join(directory, ".verified"), 512)
	if err != nil || !strings.HasPrefix(marker, version+"\n") {
		return "", fmt.Errorf("Version %s ist unvollständig", version)
	}
	return directory, validateLayout(directory)
}

func validateLayout(directory string) error {
	for _, name := range requiredFiles() {
		info, err := os.Lstat(filepath.Join(directory, filepath.FromSlash(name)))
		if err != nil || !info.Mode().IsRegular() {
			return fmt.Errorf("erforderliche Datei fehlt: %s", name)
		}
	}
	classifier := strings.TrimSuffix(platform, "-x64")
	if classifier == "windows" {
		classifier = "win"
	}
	for _, pattern := range []string{"lib/javafx-graphics-*-" + classifier + ".jar", "maven/boot/plexus-classworlds-*.jar", "maven/lib/maven-core-3.*.jar"} {
		matches, err := fs.Glob(os.DirFS(directory), pattern)
		if err != nil || len(matches) == 0 {
			return fmt.Errorf("erforderliche Bibliothek fehlt: %s", pattern)
		}
	}
	return nil
}

func (i installation) prepare(ctx context.Context, r release) error {
	lock, err := lockFile(filepath.Join(i.root, "installation.lock"))
	if err != nil {
		return err
	}
	defer lock.Close()
	current, _, err := i.versions()
	if err != nil {
		return err
	}
	version := strings.TrimPrefix(r.Tag, "v")
	if !versionPattern.MatchString(version) || !newer(version, current) {
		return fmt.Errorf("Version %s ist kein Upgrade", version)
	}
	app, err := r.getAsset("mdua-" + version + "-app.zip")
	if err != nil {
		return err
	}
	depsName := "mdua-deps-" + platform + ".zip"
	var deps asset
	for _, candidate := range r.Assets {
		if candidate.Name == depsName {
			deps, err = r.getAsset(depsName)
			if err != nil {
				return err
			}
			break
		}
	}
	versions, err := i.dir("versions")
	if err != nil {
		return err
	}
	if entries, err := os.ReadDir(versions); err == nil {
		for _, entry := range entries {
			if entry.IsDir() && interruptedVersion.MatchString(entry.Name()) {
				_ = os.RemoveAll(filepath.Join(versions, entry.Name()))
			}
		}
	}
	identity := version + "\n" + app.Digest + "\n"
	if deps.Name != "" {
		identity += deps.Digest + "\n"
	}
	destination := filepath.Join(versions, version)
	if marker, err := readSmall(filepath.Join(destination, ".verified"), 512); err == nil && marker == identity {
		_, err = i.installed(version)
		return err
	}
	if _, err := os.Lstat(destination); !errors.Is(err, os.ErrNotExist) {
		return fmt.Errorf("abweichendes vorhandenes Paket für %s", version)
	}
	appFile, err := i.download(ctx, app)
	if err != nil {
		return err
	}
	var depsFile string
	if deps.Name != "" {
		depsFile, err = i.download(ctx, deps)
		if err != nil {
			return err
		}
	}
	staging, err := os.MkdirTemp(versions, ".installing-")
	if err != nil {
		return err
	}
	defer os.RemoveAll(staging)
	if err := unpack(appFile, staging, "app", version); err != nil {
		return err
	}
	if err := i.prepareRuntime(ctx, staging, depsFile); err != nil {
		return err
	}
	if err := writeText(filepath.Join(staging, ".verified"), identity); err != nil {
		return err
	}
	return os.Rename(staging, destination)
}

func (i installation) download(ctx context.Context, expected asset) (string, error) {
	directory, err := i.dir("downloads")
	if err != nil {
		return "", err
	}
	if entries, err := os.ReadDir(directory); err == nil {
		for _, entry := range entries {
			if entry.Type().IsRegular() && interruptedFile.MatchString(entry.Name()) {
				_ = os.Remove(filepath.Join(directory, entry.Name()))
			}
		}
	}
	destination := filepath.Join(directory, strings.TrimPrefix(expected.Digest, "sha256:")+".zip")
	if info, err := os.Lstat(destination); err == nil && info.Mode().IsRegular() && info.Size() == expected.Size {
		file, err := os.Open(destination)
		if err == nil {
			verified := copyAsset(io.Discard, file, expected)
			file.Close()
			if verified == nil {
				return destination, nil
			}
		}
	}
	if err := requireSpace(directory, uint64(expected.Size)); err != nil {
		return "", err
	}
	response, err := i.api.get(ctx, expected.URL, false)
	if err != nil {
		return "", fmt.Errorf("Download von %s fehlgeschlagen", expected.Name)
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return "", responseError(response)
	}
	err = atomicWrite(destination, 0600, func(output io.Writer) error {
		return copyAsset(output, response.Body, expected)
	})
	return destination, err
}

func copyAsset(output io.Writer, input io.Reader, expected asset) error {
	hash := sha256.New()
	n, err := io.Copy(io.MultiWriter(output, hash), io.LimitReader(input, expected.Size+1))
	if err != nil {
		return err
	}
	if n != expected.Size || "sha256:"+hex.EncodeToString(hash.Sum(nil)) != expected.Digest {
		return fmt.Errorf("Größe oder SHA-256 stimmt nicht: %s", expected.Name)
	}
	return nil
}
