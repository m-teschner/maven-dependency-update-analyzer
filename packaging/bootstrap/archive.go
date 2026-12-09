package main

import (
	"archive/zip"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"strings"
	"time"
)

const manifestName = "package-manifest.json"
const maxManifest = 4 << 20
const maxExpanded = 2 << 30

var archiveSegment = regexp.MustCompile(`^[A-Za-z0-9_+. -]+$`)
var deviceName = regexp.MustCompile(`(?i)^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\.|$)`)

type fileRecord struct {
	Size int64  `json:"size"`
	Hash string `json:"sha256"`
}

type manifest struct {
	Product  string                `json:"product"`
	Protocol int                   `json:"protocol"`
	Kind     string                `json:"kind"`
	Identity string                `json:"identity"`
	Files    map[string]fileRecord `json:"files"`
}

func validArchivePath(name string) bool {
	if name == "." || !fs.ValidPath(name) || len(name) > 240 {
		return false
	}
	for _, part := range strings.Split(name, "/") {
		if !archiveSegment.MatchString(part) || strings.TrimRight(part, ". ") != part || deviceName.MatchString(part) {
			return false
		}
	}
	return true
}

func inComponent(filename, kind string) bool {
	top, _, split := strings.Cut(filename, "/")
	if !split {
		return false
	}
	if kind == "app" {
		return top == "app"
	}
	return top == "runtime" || top == "maven" || top == "lib" || top == "licenses"
}

func unpack(archive, destination, kind, identity string) error {
	reader, err := zip.OpenReader(archive)
	if err != nil {
		return err
	}
	defer reader.Close()
	if len(reader.File) < 2 || len(reader.File) > 20000 {
		return fmt.Errorf("ungültige Anzahl von Archiveinträgen")
	}
	entries := make(map[string]*zip.File)
	seen := make(map[string]bool)
	var expanded uint64
	for _, entry := range reader.File {
		folded := strings.ToLower(entry.Name)
		if !validArchivePath(entry.Name) || seen[folded] || !entry.Mode().IsRegular() || entry.UncompressedSize64 > maxExpanded {
			return fmt.Errorf("ungültiger Archiveintrag %q", entry.Name)
		}
		seen[folded] = true
		expanded += entry.UncompressedSize64
		if expanded > maxExpanded {
			return fmt.Errorf("Archiv überschreitet das Entpacklimit")
		}
		entries[entry.Name] = entry
	}
	for name := range entries {
		for parent := path.Dir(name); parent != "."; parent = path.Dir(parent) {
			if seen[strings.ToLower(parent)] {
				return fmt.Errorf("Datei und Verzeichnis kollidieren: %q", parent)
			}
		}
	}
	metadata := entries[manifestName]
	if metadata == nil || metadata.UncompressedSize64 > maxManifest {
		return fmt.Errorf("Paketmanifest fehlt oder ist zu groß")
	}
	content, err := metadata.Open()
	if err != nil {
		return err
	}
	manifestBytes, err := io.ReadAll(io.LimitReader(content, maxManifest+1))
	content.Close()
	var info manifest
	if err != nil || len(manifestBytes) > maxManifest || json.Unmarshal(manifestBytes, &info) != nil ||
		info.Product != "mdua" || info.Protocol != protocol || info.Kind != kind || info.Identity != identity ||
		len(info.Files) != len(entries)-1 {
		return fmt.Errorf("Paketmanifest passt nicht zum erwarteten Produkt, Protokoll oder Paket")
	}
	delete(entries, manifestName)
	if err := requireSpace(destination, expanded); err != nil {
		return err
	}
	root, err := os.OpenRoot(destination)
	if err != nil {
		return err
	}
	defer root.Close()
	for filename, entry := range entries {
		expected, ok := info.Files[filename]
		if !ok || !inComponent(filename, kind) || expected.Size != int64(entry.UncompressedSize64) || !digestPattern.MatchString(expected.Hash) {
			return fmt.Errorf("Datei stimmt nicht mit dem Manifest überein: %q", filename)
		}
		if err := root.MkdirAll(filepath.FromSlash(path.Dir(filename)), 0755); err != nil {
			return err
		}
		if err := extractFile(root, entry, expected); err != nil {
			return err
		}
	}
	return nil
}

func extractFile(root *os.Root, entry *zip.File, expected fileRecord) error {
	content, err := entry.Open()
	if err != nil {
		return err
	}
	defer content.Close()
	mode := fs.FileMode(0644)
	if entry.Mode().Perm()&0111 != 0 {
		mode = 0755
	}
	file, err := root.OpenFile(filepath.FromSlash(entry.Name), os.O_CREATE|os.O_EXCL|os.O_WRONLY, mode)
	if err != nil {
		return err
	}
	hash := sha256.New()
	count, copyErr := io.Copy(io.MultiWriter(file, hash), io.LimitReader(content, expected.Size+1))
	closeErr := file.Close()
	if copyErr != nil || closeErr != nil || count != expected.Size || hex.EncodeToString(hash.Sum(nil)) != expected.Hash {
		return fmt.Errorf("Dateiprüfung fehlgeschlagen: %q", entry.Name)
	}
	return nil
}

func writeZip(filename string, write func(*zip.Writer) error) error {
	file, err := os.OpenFile(filename, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0644)
	if err != nil {
		return err
	}
	writer := zip.NewWriter(file)
	writeErr := write(writer)
	zipErr := writer.Close()
	fileErr := file.Close()
	for _, err := range []error{writeErr, zipErr, fileErr} {
		if err != nil {
			os.Remove(filename)
			return err
		}
	}
	return nil
}

func zipFile(writer *zip.Writer, filename string, mode fs.FileMode, source io.Reader) (fileRecord, error) {
	header := &zip.FileHeader{Name: filename, Method: zip.Deflate}
	header.SetMode(mode)
	header.SetModTime(time.Date(2000, 1, 1, 0, 0, 0, 0, time.UTC))
	entry, err := writer.CreateHeader(header)
	if err != nil {
		return fileRecord{}, err
	}
	hash := sha256.New()
	count, err := io.Copy(io.MultiWriter(entry, hash), source)
	return fileRecord{count, hex.EncodeToString(hash.Sum(nil))}, err
}
