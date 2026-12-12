package main

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"syscall"
	"unsafe"
)

const platform = "windows-x64"

var kernel32 = syscall.NewLazyDLL("kernel32.dll")
var moveFile = kernel32.NewProc("MoveFileExW")
var lockFileEx = kernel32.NewProc("LockFileEx")
var diskSpace = kernel32.NewProc("GetDiskFreeSpaceExW")

func executable(name string) string { return name + ".exe" }

func defaultRoot() (string, error) {
	local := os.Getenv("LOCALAPPDATA")
	if !filepath.IsAbs(local) {
		return "", fmt.Errorf("LOCALAPPDATA fehlt")
	}
	return filepath.Join(local, "MavenDependencyUpdateAnalyzer"), nil
}

func replaceFile(source, target string) error {
	from, err := syscall.UTF16PtrFromString(source)
	if err != nil {
		return err
	}
	to, err := syscall.UTF16PtrFromString(target)
	if err != nil {
		return err
	}
	// MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH
	result, _, err := moveFile.Call(uintptr(unsafe.Pointer(from)), uintptr(unsafe.Pointer(to)), 9)
	if result == 0 {
		return err
	}
	return nil
}

func takeLock(file *os.File) error {
	var offset syscall.Overlapped
	// LOCKFILE_EXCLUSIVE_LOCK | LOCKFILE_FAIL_IMMEDIATELY
	result, _, err := lockFileEx.Call(file.Fd(), 3, 0, 1, 0, uintptr(unsafe.Pointer(&offset)))
	if result == 0 {
		return err
	}
	return nil
}

func availableSpace(directory string) (uint64, error) {
	name, err := syscall.UTF16PtrFromString(directory)
	if err != nil {
		return 0, err
	}
	var available uint64
	result, _, err := diskSpace.Call(uintptr(unsafe.Pointer(name)), uintptr(unsafe.Pointer(&available)), 0, 0)
	if result == 0 {
		return 0, err
	}
	return available, nil
}

func (i installation) shortcut(launcher string) error {
	powershell := filepath.Join(os.Getenv("SystemRoot"), "System32", "WindowsPowerShell", "v1.0", "powershell.exe")
	command := exec.Command(powershell, "-NoProfile", "-NonInteractive", "-Command", `
$shell = New-Object -ComObject WScript.Shell
$shortcut = $shell.CreateShortcut((Join-Path $shell.SpecialFolders.Item('Programs') 'Maven Dependency Update Analyzer.lnk'))
$shortcut.TargetPath = $env:MDUA_MENU_LAUNCHER
$shortcut.Arguments = 'launch'
$shortcut.WindowStyle = 7
$shortcut.Save()`)
	command.Env = append(os.Environ(), "MDUA_MENU_LAUNCHER="+launcher)
	command.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	return command.Run()
}
