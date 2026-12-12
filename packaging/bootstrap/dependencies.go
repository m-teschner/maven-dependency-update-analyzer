package main

import (
	"archive/tar"
	"archive/zip"
	"compress/gzip"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"strings"
)

const dependencyPlanPath = "app/runtime-downloads.json"
const mavenCentral = "https://repo.maven.apache.org/maven2/"

var javaDownload = regexp.MustCompile(`^https://github\.com/adoptium/temurin25-binaries/releases/download/jdk-[0-9.]+%2B[0-9]+/OpenJDK25U-jre_x64_(linux|windows)_hotspot_[0-9._]+\.(tar\.gz|zip)$`)
var mavenDownload = regexp.MustCompile(`^https://repo\.maven\.apache\.org/maven2/org/apache/maven/apache-maven/[0-9.]+/apache-maven-[0-9.]+-bin\.zip$`)
var mavenLibrary = regexp.MustCompile(`^[A-Za-z0-9_.-]+(/[A-Za-z0-9_.-]+){3,}\.jar$`)

type dependencyPlan struct {
	Java      map[string]distributionDownload `json:"java"`
	Maven     distributionDownload            `json:"maven"`
	Libraries map[string][]library            `json:"libraries"`
}

type distributionDownload struct {
	URL    string `json:"url"`
	Digest string `json:"digest"`
	Size   int64  `json:"size"`
}

func (d distributionDownload) asset() asset {
	return asset{Name: path.Base(d.URL), URL: d.URL, Digest: d.Digest, Size: d.Size}
}

type library struct {
	Path   string `json:"path"`
	Digest string `json:"digest"`
	Size   int64  `json:"size"`
}

func validDownload(download asset) bool {
	hash, found := strings.CutPrefix(download.Digest, "sha256:")
	return found && digestPattern.MatchString(hash) && download.Size > 0 && download.Size <= maxAsset
}

func readDependencyPlan(directory string) (dependencyPlan, error) {
	var plan dependencyPlan
	data, err := readSmall(filepath.Join(directory, filepath.FromSlash(dependencyPlanPath)), maxManifest)
	if err != nil {
		return plan, err
	}
	if err := json.Unmarshal([]byte(data), &plan); err != nil {
		return plan, fmt.Errorf("ungültige Downloadliste: %w", err)
	}
	if !mavenDownload.MatchString(plan.Maven.URL) || !validDownload(plan.Maven.asset()) {
		return plan, fmt.Errorf("ungültiger Maven-Download")
	}
	for _, target := range []struct{ platform, archive, classifier string }{
		{"linux-x64", "linux_hotspot_", "linux"},
		{"windows-x64", "windows_hotspot_", "win"},
	} {
		java := plan.Java[target.platform]
		if !javaDownload.MatchString(java.URL) || !strings.Contains(java.URL, target.archive) || !validDownload(java.asset()) {
			return plan, fmt.Errorf("ungültiger Java-Download für %s", target.platform)
		}
		seen := make(map[string]bool)
		var graphics bool
		libraries := plan.Libraries[target.platform]
		if len(libraries) == 0 || len(libraries) > 1024 {
			return plan, fmt.Errorf("ungültige Anzahl von Bibliotheken für %s", target.platform)
		}
		for _, lib := range libraries {
			name := path.Base(lib.Path)
			key := strings.ToLower(name)
			if !validArchivePath(lib.Path) || !mavenLibrary.MatchString(lib.Path) || seen[key] ||
				!validDownload(asset{Digest: lib.Digest, Size: lib.Size}) {
				return plan, fmt.Errorf("ungültiger Bibliotheksdownload: %s", lib.Path)
			}
			seen[key] = true
			graphics = graphics || (strings.HasPrefix(name, "javafx-graphics-") && strings.HasSuffix(name, "-"+target.classifier+".jar"))
		}
		if !graphics {
			return plan, fmt.Errorf("JavaFX fehlt in der Downloadliste für %s", target.platform)
		}
	}
	return plan, nil
}

func (i installation) prepareRuntime(ctx context.Context, directory, legacyArchive string) error {
	if legacyArchive != "" {
		if err := unpack(legacyArchive, directory, "deps", platform); err != nil {
			return err
		}
		return validateLayout(directory)
	}
	plan, err := readDependencyPlan(directory)
	if err != nil {
		return err
	}
	for _, component := range []struct {
		name     string
		download asset
	}{
		{"runtime", plan.Java[platform].asset()}, {"maven", plan.Maven.asset()},
	} {
		archive, err := i.download(ctx, component.download)
		if err != nil {
			return err
		}
		if err := expandDistribution(archive, filepath.Join(directory, component.name), strings.HasSuffix(component.download.Name, ".tar.gz")); err != nil {
			return fmt.Errorf("%s konnte nicht entpackt werden: %w", component.download.Name, err)
		}
	}
	libraries := filepath.Join(directory, "lib")
	if err := os.Mkdir(libraries, 0755); err != nil {
		return err
	}
	for _, lib := range plan.Libraries[platform] {
		download := asset{Name: path.Base(lib.Path), URL: mavenCentral + lib.Path, Digest: lib.Digest, Size: lib.Size}
		cached, err := i.download(ctx, download)
		if err != nil {
			return err
		}
		if err := atomicWrite(filepath.Join(libraries, download.Name), 0644, func(output io.Writer) error {
			input, err := os.Open(cached)
			if err != nil {
				return err
			}
			defer input.Close()
			return copyAsset(output, input, download)
		}); err != nil {
			return err
		}
	}
	return validateLayout(directory)
}

type distributionEntry struct {
	name, link string
	mode       fs.FileMode
	size       int64
}

func expandDistribution(archive, destination string, tarball bool) error {
	if err := os.Mkdir(destination, 0755); err != nil {
		return err
	}
	root, err := os.OpenRoot(destination)
	if err != nil {
		return err
	}
	defer root.Close()
	var top string
	var expanded int64
	var entries int
	links := make(map[string]string)
	writeEntry := func(entry distributionEntry, input io.Reader) error {
		name := strings.TrimSuffix(entry.name, "/")
		entries++
		if !validArchivePath(name) || entry.size < 0 || entry.size > maxExpanded-expanded || entries > 20000 {
			return fmt.Errorf("ungültiger Distributionseintrag: %q", name)
		}
		expanded += entry.size
		parent, filename, child := strings.Cut(name, "/")
		if top == "" {
			top = parent
		}
		if top != parent || (!child && !entry.mode.IsDir()) {
			return fmt.Errorf("Distribution hat kein gemeinsames Hauptverzeichnis")
		}
		if !child {
			return nil
		}
		local := filepath.FromSlash(filename)
		if entry.mode.IsDir() {
			return root.MkdirAll(local, 0755)
		}
		if err := root.MkdirAll(filepath.Dir(local), 0755); err != nil {
			return err
		}
		if entry.mode&fs.ModeSymlink != 0 && tarball {
			target := path.Clean(path.Join(path.Dir(filename), entry.link))
			if path.IsAbs(entry.link) || !validArchivePath(target) || links[local] != "" {
				return fmt.Errorf("ungültiges Linkziel in der Java-Laufzeit: %q", entry.link)
			}
			links[local] = entry.link
			return nil
		}
		if !entry.mode.IsRegular() {
			return fmt.Errorf("unzulässiger Distributionseintrag: %q", name)
		}
		mode := fs.FileMode(0644)
		if entry.mode.Perm()&0111 != 0 || strings.HasPrefix(filename, "bin/") {
			mode = 0755
		}
		output, err := root.OpenFile(local, os.O_WRONLY|os.O_CREATE|os.O_EXCL, mode)
		if err != nil {
			return err
		}
		copied, err := io.Copy(output, io.LimitReader(input, entry.size+1))
		closeErr := output.Close()
		if err != nil {
			return err
		}
		if copied != entry.size {
			return fmt.Errorf("abweichende Dateigröße: %q", name)
		}
		return closeErr
	}
	if tarball {
		if err := readTarDistribution(archive, writeEntry); err != nil {
			return err
		}
	} else if err := readZipDistribution(archive, writeEntry); err != nil {
		return err
	}
	for local, target := range links {
		if err := root.Symlink(target, local); err != nil {
			return err
		}
	}
	for local := range links {
		if _, err := root.Stat(local); err != nil {
			return err
		}
	}
	return nil
}

func readTarDistribution(archive string, write func(distributionEntry, io.Reader) error) error {
	file, err := os.Open(archive)
	if err != nil {
		return err
	}
	defer file.Close()
	gz, err := gzip.NewReader(file)
	if err != nil {
		return err
	}
	defer gz.Close()
	reader := tar.NewReader(gz)
	for {
		entry, err := reader.Next()
		if err == io.EOF {
			return nil
		}
		if err != nil {
			return err
		}
		if err := write(distributionEntry{entry.Name, entry.Linkname, entry.FileInfo().Mode(), entry.Size}, reader); err != nil {
			return err
		}
	}
}

func readZipDistribution(archive string, write func(distributionEntry, io.Reader) error) error {
	reader, err := zip.OpenReader(archive)
	if err != nil {
		return err
	}
	defer reader.Close()
	for _, entry := range reader.File {
		if entry.UncompressedSize64 > maxExpanded {
			return fmt.Errorf("Distributionseintrag ist zu groß: %q", entry.Name)
		}
		file, err := entry.Open()
		if err != nil {
			return err
		}
		err = write(distributionEntry{entry.Name, "", entry.Mode(), int64(entry.UncompressedSize64)}, file)
		file.Close()
		if err != nil {
			return err
		}
	}
	return nil
}
