package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

func main() {
	if err := run(os.Args[1:]); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func run(args []string) error {
	command := "install"
	if len(args) > 0 {
		command, args = args[0], args[1:]
	}
	if command == "package" {
		return buildPackages(args)
	}
	if command == "smoke" {
		return smokePackages(args)
	}
	if runtime.GOARCH != "amd64" {
		return fmt.Errorf("diese Anwendung benötigt x64")
	}
	options := flag.NewFlagSet(command, flag.ContinueOnError)
	root := options.String("root", "", "Installationsordner")
	version := options.String("version", "", "vorzubereitende Version")
	noShortcut := options.Bool("no-shortcut", false, "Installation ohne Menüeintrag")
	if err := options.Parse(args); err != nil {
		return err
	}
	if options.NArg() != 0 {
		return fmt.Errorf("unerwartete Argumente")
	}
	if *root == "" {
		var err error
		*root, err = defaultRoot()
		if err != nil {
			return err
		}
	}
	absolute, err := filepath.Abs(*root)
	if err != nil {
		return err
	}
	i := installation{absolute, publicGitHub()}
	if _, err := i.dir(""); err != nil {
		return err
	}
	return i.run(command, *version, *noShortcut)
}

func (i installation) run(command, version string, noShortcut bool) error {
	current, _, err := i.versions()
	if err != nil {
		return err
	}
	ctx := context.Background()
	switch command {
	case "check":
		r, err := i.api.find(ctx, "")
		if err != nil {
			return err
		}
		candidate := strings.TrimPrefix(r.Tag, "v")
		switch {
		case candidate == "":
			fmt.Println("unpublished")
		case newer(candidate, current):
			if _, err := r.getAsset("mdua-" + candidate + "-app.zip"); err != nil {
				return err
			}
			if _, err := r.getAsset("mdua-deps-" + platform + ".zip"); err != nil {
				return err
			}
			fmt.Println(candidate)
		default:
			fmt.Println("current")
		}
		return nil
	case "prepare":
		if !versionPattern.MatchString(version) {
			return fmt.Errorf("-version benötigt eine stabile Versionsnummer")
		}
		r, err := i.api.find(ctx, version)
		if err != nil {
			return err
		}
		return i.prepare(ctx, r)
	case "install", "launch":
		instance, err := lockFile(filepath.Join(i.root, "app.lock"))
		if err != nil {
			return fmt.Errorf("Analyzer läuft bereits oder wird installiert: %w", err)
		}
		defer instance.Close()
		current, _, err = i.versions()
		if err != nil {
			return err
		}
		if command == "install" {
			r, err := i.api.find(ctx, "")
			if err != nil {
				return err
			}
			if r.Tag == "" {
				return fmt.Errorf("kein stabiles Release veröffentlicht")
			}
			candidate := strings.TrimPrefix(r.Tag, "v")
			if newer(candidate, current) {
				if err := i.prepare(ctx, r); err != nil {
					return err
				}
				return i.supervise(current, candidate, true, noShortcut)
			}
			return i.supervise(current, "", true, noShortcut)
		}
		return i.supervise(current, "", false, noShortcut)
	default:
		return fmt.Errorf("unbekannter Befehl %q", command)
	}
}

func lockFile(filename string) (*os.File, error) {
	if info, err := os.Lstat(filename); err == nil && !info.Mode().IsRegular() {
		return nil, fmt.Errorf("ungültige Sperrdatei")
	}
	file, err := os.OpenFile(filename, os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return nil, err
	}
	if err := takeLock(file); err != nil {
		file.Close()
		return nil, err
	}
	return file, nil
}

func (i installation) deployLauncher() error {
	source, err := os.Executable()
	if err != nil {
		return err
	}
	file, err := os.Open(source)
	if err != nil {
		return err
	}
	defer file.Close()
	target := filepath.Join(i.root, executable("mdua"))
	if sourceInfo, err := file.Stat(); err == nil {
		if targetInfo, err := os.Stat(target); err == nil && os.SameFile(sourceInfo, targetInfo) {
			return nil
		}
	}
	return atomicWrite(target, 0755, func(output io.Writer) error {
		_, err := io.Copy(output, file)
		return err
	})
}

func (i installation) supervise(current, candidate string, setup, noShortcut bool) error {
	if setup {
		if err := i.deployLauncher(); err != nil {
			return err
		}
	}
	failedVersion := ""
	for {
		version := current
		if candidate != "" {
			version = candidate
		}
		next, activated, err := i.session(version, current, failedVersion, setup && !noShortcut)
		if err != nil && candidate != "" && current != "" && !activated {
			fmt.Fprintf(os.Stderr, "Update auf %s fehlgeschlagen: %v\n", candidate, err)
			failedVersion = candidate
			candidate, setup = "", false
			continue
		}
		if err != nil || next == "" {
			return err
		}
		current, candidate, failedVersion, setup = version, next, "", false
	}
}

func (i installation) session(version, previous, failedVersion string, shortcut bool) (string, bool, error) {
	if version == "" {
		return "", false, fmt.Errorf("keine installierte Version, bitte das Setup starten")
	}
	directory, err := i.installed(version)
	if err != nil {
		return "", false, err
	}
	sessions, err := i.dir("sessions")
	if err != nil {
		return "", false, err
	}
	session, err := os.MkdirTemp(sessions, "session-")
	if err != nil {
		return "", false, err
	}
	defer os.RemoveAll(session)
	activation := version != previous
	command := i.javaCommand(directory, session, version, failedVersion, activation)
	if err := command.Start(); err != nil {
		return "", false, err
	}
	done := make(chan error, 1)
	go func() { done <- command.Wait() }()
	if activation {
		if err := i.activate(command, done, session, version, previous); err != nil {
			return "", false, err
		}
	}
	if shortcut {
		if err := i.shortcut(filepath.Join(i.root, executable("mdua"))); err != nil {
			fmt.Fprintf(os.Stderr, "Menüeintrag konnte nicht erstellt werden: %v\n", err)
		}
	}
	if err := <-done; err != nil {
		return "", activation, err
	}
	requested, err := readSmall(filepath.Join(session, "request"), 128)
	if errors.Is(err, os.ErrNotExist) {
		return "", activation, nil
	}
	next := strings.TrimSpace(requested)
	if err != nil || !versionPattern.MatchString(next) || !newer(next, version) {
		return "", activation, fmt.Errorf("ungültiger Update-Auftrag")
	}
	return next, activation, nil
}

func (i installation) javaCommand(directory, session, version, failedVersion string, activation bool) *exec.Cmd {
	launcher := "java"
	if runtime.GOOS == "windows" {
		launcher = "javaw"
	}
	classpath := strings.Join([]string{filepath.Join("app", "analyzer.jar"), filepath.Join("lib", "*")},
		string(os.PathListSeparator))
	command := exec.Command(filepath.Join(directory, "runtime", "bin", executable(launcher)),
		"--enable-native-access=ALL-UNNAMED", "-Dmaven.home="+filepath.Join(directory, "maven"),
		"-Dmdua.install.root="+i.root, "-Dmdua.install.session="+session, "-Dmdua.install.version="+version,
		"-Dmdua.install.failedVersion="+failedVersion,
		fmt.Sprintf("-Dmdua.install.activation=%t", activation), fmt.Sprintf("-Dmdua.install.supervisor=%d", os.Getpid()),
		"-cp", classpath, "de.mdua.DesktopLauncher")
	command.Dir = directory
	command.Stderr = os.Stderr
	command.Stdout = os.Stdout
	return command
}

func (i installation) activate(command *exec.Cmd, done <-chan error, session, version, previous string) error {
	deadline := time.NewTimer(45 * time.Second)
	defer deadline.Stop()
	ticker := time.NewTicker(100 * time.Millisecond)
	defer ticker.Stop()
	for {
		select {
		case err := <-done:
			return fmt.Errorf("neue Version hat sich vor READY beendet: %v", err)
		case <-deadline.C:
			stopCandidate(command, done)
			return fmt.Errorf("Zeitlimit für den Start von %s überschritten", version)
		case <-ticker.C:
			if ready, err := readSmall(filepath.Join(session, "ready"), 128); err == nil && ready == version {
				select {
				case err := <-done:
					return fmt.Errorf("neue Version wurde beendet: %v", err)
				default:
				}
				if err := i.commit(version, previous); err != nil {
					stopCandidate(command, done)
					return err
				}
				return nil
			}
		}
	}
}

func stopCandidate(command *exec.Cmd, done <-chan error) {
	_ = command.Process.Kill()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
	}
}

func (i installation) commit(version, previous string) error {
	lock, err := lockFile(filepath.Join(i.root, "installation.lock"))
	if err != nil {
		return err
	}
	defer lock.Close()
	current, _, err := i.versions()
	if err != nil || current != previous {
		return fmt.Errorf("Ausgangsversion hat sich während des Updates geändert")
	}
	if err := writeText(filepath.Join(i.root, "current-version.txt"), version+"\n"+previous+"\n"); err != nil {
		return err
	}
	directory := filepath.Join(i.root, "versions")
	entries, _ := os.ReadDir(directory)
	for _, entry := range entries {
		name := entry.Name()
		if name != version && name != previous && versionPattern.MatchString(name) && newer(version, name) {
			if old, err := i.installed(name); err == nil {
				_ = os.RemoveAll(old)
			}
		}
	}
	return nil
}
