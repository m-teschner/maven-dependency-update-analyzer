package main

import (
	"archive/zip"
	"encoding/json"
	"flag"
	"fmt"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
)

type archiveSource struct {
	name string
	path string
	mode fs.FileMode
}

func buildPackages(args []string) error {
	options := flag.NewFlagSet("package", flag.ContinueOnError)
	version := options.String("version", "", "application version")
	image := options.String("image", "", "staged distribution")
	output := options.String("output", "", "release assets directory")
	goLicense := options.String("go-license", "", "Go runtime license")
	if err := options.Parse(args); err != nil {
		return err
	}
	if options.NArg() != 0 || !versionPattern.MatchString(*version) || *image == "" || *output == "" || *goLicense == "" {
		return fmt.Errorf("version, image, output and Go license are required")
	}
	if err := validateLayout(*image); err != nil {
		return err
	}
	if err := os.MkdirAll(*output, 0755); err != nil {
		return err
	}
	var app, dependencies []archiveSource
	if err := filepath.WalkDir(*image, func(filename string, entry fs.DirEntry, err error) error {
		if err != nil || entry.IsDir() {
			return err
		}
		relative, err := filepath.Rel(*image, filename)
		if err != nil {
			return err
		}
		name := filepath.ToSlash(relative)
		if !validArchivePath(name) {
			return fmt.Errorf("unsupported archive name: %s", name)
		}
		// jlink can deduplicate license notices with internal symlinks.
		resolved, err := filepath.EvalSymlinks(filename)
		if err != nil {
			return err
		}
		resolvedRelative, err := filepath.Rel(*image, resolved)
		if err != nil || !filepath.IsLocal(resolvedRelative) {
			return fmt.Errorf("source link leaves image: %s", filename)
		}
		info, err := os.Stat(resolved)
		if err != nil || !info.Mode().IsRegular() {
			return fmt.Errorf("unsupported source file: %s", filename)
		}
		mode := fs.FileMode(0644)
		if strings.HasPrefix(name, "runtime/bin/") || strings.HasPrefix(name, "maven/bin/mvn") || info.Mode().Perm()&0111 != 0 {
			mode = 0755
		}
		source := archiveSource{name, resolved, mode}
		switch {
		case inComponent(name, "app"):
			app = append(app, source)
		case inComponent(name, "deps"):
			dependencies = append(dependencies, source)
		default:
			return fmt.Errorf("unexpected package component: %s", name)
		}
		return nil
	}); err != nil {
		return err
	}
	if err := componentZip(filepath.Join(*output, "mdua-"+*version+"-app.zip"), "app", *version, app); err != nil {
		return err
	}
	if err := componentZip(filepath.Join(*output, "mdua-deps-"+platform+".zip"), "deps", platform, dependencies); err != nil {
		return err
	}
	return setupZip(filepath.Join(*output, "mdua-setup-"+platform+".zip"), filepath.Join(*image, "app", "LICENSE"), *goLicense)
}

func componentZip(filename, kind, identity string, sources []archiveSource) error {
	return writeZip(filename, func(writer *zip.Writer) error {
		info := manifest{"mdua", protocol, kind, identity, make(map[string]fileRecord)}
		for _, source := range sources {
			file, err := os.Open(source.path)
			if err != nil {
				return err
			}
			record, err := zipFile(writer, source.name, source.mode, file)
			file.Close()
			if err != nil {
				return err
			}
			info.Files[source.name] = record
		}
		data, err := json.Marshal(info)
		if err != nil {
			return err
		}
		_, err = zipFile(writer, manifestName, 0644, strings.NewReader(string(data)))
		return err
	})
}

func setupZip(filename, projectLicense, goLicense string) error {
	return writeZip(filename, func(writer *zip.Writer) error {
		launcher, err := os.Executable()
		if err != nil {
			return err
		}
		file, err := os.Open(launcher)
		if err != nil {
			return err
		}
		defer file.Close()
		if _, err := zipFile(writer, executable("mdua"), 0755, file); err != nil {
			return err
		}
		for _, source := range []archiveSource{
			{"LICENSE", projectLicense, 0644},
			{"GO-LICENSE.txt", goLicense, 0644},
		} {
			license, err := os.Open(source.path)
			if err != nil {
				return err
			}
			_, err = zipFile(writer, source.name, source.mode, license)
			license.Close()
			if err != nil {
				return err
			}
		}
		var help string
		if platform == "windows-x64" {
			help = "ZIP vollständig entpacken und Installieren.cmd öffnen.\r\n"
			script := "@echo off\r\n\"%~dp0mdua.exe\" install\r\nif errorlevel 1 pause\r\n"
			if _, err := zipFile(writer, "Installieren.cmd", 0644, strings.NewReader(script)); err != nil {
				return err
			}
		} else {
			help = "ZIP entpacken. Im entpackten Ordner: chmod +x mdua && ./mdua install\n"
		}
		help += "Für die Installation ist eine Internetverbindung erforderlich.\n"
		_, err = zipFile(writer, "INSTALLATION.txt", 0644, strings.NewReader(help))
		return err
	})
}

func smokePackages(args []string) error {
	options := flag.NewFlagSet("smoke", flag.ContinueOnError)
	version := options.String("version", "", "application version")
	app := options.String("app", "", "application archive")
	dependencies := options.String("deps", "", "dependency archive")
	if err := options.Parse(args); err != nil {
		return err
	}
	if options.NArg() != 0 || !versionPattern.MatchString(*version) || *app == "" || *dependencies == "" {
		return fmt.Errorf("version, app and deps are required")
	}
	directory, err := os.MkdirTemp("", "mdua-package-smoke-")
	if err != nil {
		return err
	}
	defer os.RemoveAll(directory)
	if err := unpack(*app, directory, "app", *version); err != nil {
		return err
	}
	if err := unpack(*dependencies, directory, "deps", platform); err != nil {
		return err
	}
	if err := validateLayout(directory); err != nil {
		return err
	}
	i := installation{root: directory}
	command := i.javaCommand(directory, directory, *version, "", true)
	java := filepath.Join(directory, "runtime", "bin", executable("java"))
	command.Path, command.Args[0] = java, java
	command.Args = append([]string{java, "-Duser.home=" + directory}, command.Args[1:]...)
	command.Args = append(command.Args, "--runtime-check")
	if err := command.Start(); err != nil {
		return fmt.Errorf("JavaFX-Pakettest: %w", err)
	}
	done := make(chan error, 1)
	go func() { done <- command.Wait() }()
	if err := i.activate(command, done, directory, *version, ""); err != nil {
		return fmt.Errorf("JavaFX-Aktivierung: %w", err)
	}
	if err := <-done; err != nil {
		return fmt.Errorf("JavaFX-Pakettest: %w", err)
	}
	maven := filepath.Join(directory, "maven")
	boot, err := fs.Glob(os.DirFS(maven), "boot/plexus-classworlds-*.jar")
	if err != nil || len(boot) != 1 {
		return fmt.Errorf("Maven Classworlds konnte nicht eindeutig geladen werden")
	}
	cli := exec.Command(java, "-Dmaven.home="+maven, "-Dclassworlds.conf="+filepath.Join(maven, "bin", "m2.conf"),
		"-Dmaven.multiModuleProjectDirectory="+directory, "-cp", filepath.Join(maven, filepath.FromSlash(boot[0])),
		"org.codehaus.plexus.classworlds.launcher.Launcher", "--version")
	cli.Dir, cli.Stdout, cli.Stderr = directory, os.Stdout, os.Stderr
	return cli.Run()
}
