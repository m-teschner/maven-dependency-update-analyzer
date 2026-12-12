package main

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"syscall"
)

const platform = "linux-x64"

func executable(name string) string { return name }

func defaultRoot() (string, error) {
	if data := os.Getenv("XDG_DATA_HOME"); filepath.IsAbs(data) {
		return filepath.Join(data, "mdua"), nil
	}
	home, err := os.UserHomeDir()
	return filepath.Join(home, ".local", "share", "mdua"), err
}

func replaceFile(source, target string) error { return os.Rename(source, target) }

func takeLock(file *os.File) error {
	return syscall.Flock(int(file.Fd()), syscall.LOCK_EX|syscall.LOCK_NB)
}

func availableSpace(directory string) (uint64, error) {
	var info syscall.Statfs_t
	if err := syscall.Statfs(directory, &info); err != nil {
		return 0, err
	}
	return info.Bavail * uint64(info.Bsize), nil
}

func (i installation) shortcut(launcher string) error {
	directory := filepath.Join(filepath.Dir(i.root), "applications")
	if err := os.MkdirAll(directory, 0755); err != nil {
		return err
	}
	if strings.ContainsAny(launcher, "\n\r") {
		return fmt.Errorf("ungültiger Pfad für den Menüeintrag")
	}
	quote := strings.NewReplacer(`\`, `\\\\`, `"`, `\\"`, "`", "\\\\`", "$", "\\\\$", "%", "%%")
	command := `"` + quote.Replace(launcher) + `"`
	return writeText(filepath.Join(directory, "de.mdua.Analyzer.desktop"),
		"[Desktop Entry]\nType=Application\nName=Maven Dependency Update Analyzer\nExec="+command+" launch\nTerminal=false\nCategories=Development;\n")
}
