"""Install, update and supervise the Analyzer using the Python standard library."""

import argparse
from contextlib import contextmanager
from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path
import platform
import posixpath
import re
import shutil
import ssl
import stat
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile


REPOSITORY = "m-teschner/maven-dependency-update-analyzer"
REPOSITORY_API = f"https://api.github.com/repos/{REPOSITORY}"
MAVEN_CENTRAL = "https://repo.maven.apache.org/maven2/"
VERSION = re.compile(r"(0|[1-9][0-9]{0,8})(\.(0|[1-9][0-9]{0,8})){2}")
SHA256 = re.compile(r"[0-9a-f]{64}")
MAX_DOWNLOAD = 512 * 1024**2
MAX_EXPANDED = 2 * 1024**3
MAX_MANIFEST = 4 * 1024**2
MANIFEST = "package-manifest.json"
WINDOWS = sys.platform == "win32"
PLATFORM = "windows-x64" if WINDOWS else "linux-x64"
WRAPPER = "mdua.ps1" if WINDOWS else "mdua.sh"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def valid_version(value):
    return isinstance(value, str) and VERSION.fullmatch(value) is not None


def newer(candidate, current):
    return bool(candidate) and (not current or tuple(map(int, candidate.split("."))) > tuple(map(int, current.split("."))))


def valid_archive_path(name):
    return 0 < len(name) <= 240 and all(
        re.fullmatch(r"[A-Za-z0-9_+. -]+", part) and part == part.rstrip(". ")
        and not re.fullmatch(r"(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\..*)?", part)
        for part in name.split("/")
    )


def is_link(info):
    return stat.S_ISLNK(info.st_mode) or bool(getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT)


def read_small(path, limit):
    info = path.lstat()
    require(stat.S_ISREG(info.st_mode) and not is_link(info), f"Ungültige Datei {path}")
    with path.open("rb") as source:
        data = source.read(limit + 1)
    require(len(data) <= limit, f"Datei ist zu groß: {path}")
    return data


@contextmanager
def atomic_file(path, mode=0o600):
    handle, name = tempfile.mkstemp(prefix=".mdua-", dir=path.parent)
    temporary = Path(name)
    try:
        with os.fdopen(handle, "wb") as output:
            yield output
            output.flush()
            os.fsync(output.fileno())
        temporary.chmod(mode)
        os.replace(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)


def write_text(path, value):
    with atomic_file(path) as output:
        output.write(value.encode("utf-8"))


@contextmanager
def lock(path):
    if path.exists() or path.is_symlink():
        info = path.lstat()
        require(stat.S_ISREG(info.st_mode) and not is_link(info), f"Ungültige Sperrdatei {path}")
    with path.open("a+b") as handle:
        handle.seek(0)
        try:
            if WINDOWS:
                import msvcrt

                msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl

                fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as error:
            raise ValueError("Analyzer läuft bereits oder eine Installation ist in Bearbeitung.") from error
        yield


class ReleaseRedirects(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, new_url):
        target = urllib.parse.urlsplit(new_url)
        allowed = {"release-assets.githubusercontent.com", "objects.githubusercontent.com",
                   "github-releases.githubusercontent.com"}
        if (not getattr(request, "release_download", False) or target.scheme != "https"
                or target.hostname not in allowed or target.username is not None or target.fragment
                or target.port not in (None, 443)):
            raise ValueError("Unzulässige Download-Weiterleitung.")
        redirected = super().redirect_request(request, response, code, message, headers, new_url)
        if redirected is not None:
            redirected.release_download = True
        return redirected


HTTP = urllib.request.build_opener(ReleaseRedirects(), urllib.request.HTTPSHandler(context=ssl.create_default_context()))


def request(url, api=False):
    call = urllib.request.Request(url, headers={"User-Agent": "MavenDependencyUpdateAnalyzer"})
    call.release_download = urllib.parse.urlsplit(url).hostname == "github.com"
    if api:
        call.add_header("Accept", "application/vnd.github+json")
        call.add_header("X-GitHub-Api-Version", "2026-03-10")
    return HTTP.open(call, timeout=30)


def find_release(version=""):
    require(not version or valid_version(version), "Eine stabile Versionsnummer ist erforderlich.")
    suffix = f"/tags/v{version}" if version else "/latest"
    try:
        with request(f"{REPOSITORY_API}/releases{suffix}", api=True) as response:
            data = response.read(MAX_MANIFEST + 1)
    except urllib.error.HTTPError as error:
        error.close()
        if error.code == 404 and not version:
            with request(REPOSITORY_API, api=True):
                return None
        raise
    require(len(data) <= MAX_MANIFEST, "GitHub-Releaseinformationen sind zu groß.")
    release = json.loads(data)
    require(isinstance(release, dict), "Ungültige GitHub-Releaseinformationen.")
    tag = release.get("tag_name", "")
    require(isinstance(tag, str) and tag.startswith("v") and valid_version(tag[1:])
            and (not version or version == tag[1:]) and release.get("draft") is False
            and release.get("prerelease") is False and isinstance(release.get("assets"), list),
            "Ungültiges stabiles GitHub-Release.")
    return release


@dataclass(frozen=True)
class Download:
    name: str
    url: str
    size: int
    digest: str

    def __post_init__(self):
        require(type(self.size) is int and 0 < self.size <= MAX_DOWNLOAD
                and isinstance(self.digest, str) and self.digest.startswith("sha256:")
                and SHA256.fullmatch(self.digest[7:]), f"Ungültige Download-Metadaten: {self.name}")


def release_asset(release, name, optional=False):
    matches = [item for item in release["assets"] if isinstance(item, dict) and item.get("name") == name]
    if optional and not matches:
        return None
    require(len(matches) == 1, f"Release-Datei fehlt oder ist mehrdeutig: {name}")
    item = matches[0]
    url = f"https://github.com/{REPOSITORY}/releases/download/{release['tag_name']}/{name}"
    require(item.get("browser_download_url") == url and item.get("state") == "uploaded",
            f"Ungültige GitHub-Release-Datei: {name}")
    return Download(name, url, item.get("size"), item.get("digest"))


def copy_checked(source, output, size, label, expected_hash=None):
    digest = hashlib.sha256()
    remaining = size
    while remaining:
        chunk = source.read(min(remaining, 1024**2))
        require(chunk, f"Datei ist unvollständig: {label}")
        output.write(chunk)
        if expected_hash is not None:
            digest.update(chunk)
        remaining -= len(chunk)
    require(not source.read(1) and (expected_hash is None or digest.hexdigest() == expected_hash),
            f"Größe oder SHA-256 stimmt nicht: {label}")


def unpack_component(archive, directory, kind, identity):
    with zipfile.ZipFile(archive) as package:
        entries = package.infolist()
        require(2 <= len(entries) <= 20_000 and sum(entry.file_size for entry in entries) <= MAX_EXPANDED,
                "Paket überschreitet das Entpacklimit.")
        names = {entry.filename.lower() for entry in entries}
        require(len(names) == len(entries), "Mehrdeutige Pfade im Paket.")
        for entry in entries:
            require(valid_archive_path(entry.filename) and stat.S_IFMT(entry.external_attr >> 16) in (0, stat.S_IFREG)
                    and not entry.is_dir(), f"Ungültiger Archiveintrag: {entry.filename}")
        metadata = package.getinfo(MANIFEST)
        require(metadata.file_size <= MAX_MANIFEST, "Paketmanifest ist zu groß.")
        manifest = json.loads(package.read(metadata))
        expected_names = {entry.filename for entry in entries if entry.filename != MANIFEST}
        require(isinstance(manifest, dict) and manifest.get("product") == "mdua" and manifest.get("protocol") == 1
                and manifest.get("kind") == kind and manifest.get("identity") == identity
                and isinstance(manifest.get("files"), dict) and set(manifest["files"]) == expected_names,
                "Paketmanifest passt nicht zum erwarteten Paket.")
        require(shutil.disk_usage(directory).free >= sum(entry.file_size for entry in entries),
                "Nicht genug freier Speicher zum Entpacken.")
        allowed = {"app"} if kind == "app" else {"runtime", "maven", "lib", "licenses"}
        for name in sorted(expected_names):
            record = manifest["files"][name]
            entry = package.getinfo(name)
            prefix, separator, _ = name.partition("/")
            require(isinstance(record, dict), f"Ungültiger Paketeintrag: {name}")
            digest = record.get("sha256", "")
            require(separator and prefix in allowed and record.get("size") == entry.file_size
                    and isinstance(digest, str) and SHA256.fullmatch(digest), f"Ungültiger Paketeintrag: {name}")
            target = directory / name
            target.parent.mkdir(parents=True, exist_ok=True)
            with package.open(entry) as source, target.open("xb") as output:
                copy_checked(source, output, entry.file_size, name, digest)
            if (entry.external_attr >> 16) & 0o111:
                target.chmod(0o755)


def read_distribution(archive, tarball):
    if tarball:
        with tarfile.open(archive, "r|gz") as package:
            for entry in package:
                kind = "file" if entry.isfile() else "dir" if entry.isdir() else "link" if entry.issym() else "invalid"
                source = package.extractfile(entry) if kind == "file" else None
                yield entry.name, kind, entry.size, entry.mode, entry.linkname, source
    else:
        with zipfile.ZipFile(archive) as package:
            for entry in package.infolist():
                mode = entry.external_attr >> 16
                kind = "dir" if entry.is_dir() else "file" if stat.S_IFMT(mode) in (0, stat.S_IFREG) else "invalid"
                with package.open(entry) as source:
                    yield entry.filename, kind, entry.file_size, mode, "", source


def unpack_distribution(archive, directory, tarball):
    directory.mkdir()
    top = ""
    total = 0
    links = {}
    for count, (name, kind, size, mode, target, source) in enumerate(read_distribution(archive, tarball), 1):
        name = name.removesuffix("/")
        total += size
        require(valid_archive_path(name) and 0 <= size and total <= MAX_EXPANDED and count <= 20_000,
                f"Ungültiger Distributionseintrag: {name}")
        parent, separator, relative = name.partition("/")
        top = top or parent
        require(top == parent and (separator or kind == "dir"), "Distribution hat kein gemeinsames Hauptverzeichnis.")
        if not relative:
            continue
        target_path = directory / relative
        if kind == "dir":
            target_path.mkdir(parents=True, exist_ok=True)
        elif kind == "link" and tarball and not WINDOWS:
            normalized = posixpath.normpath(posixpath.join(posixpath.dirname(relative), target))
            require(not target.startswith("/") and "\\" not in target and valid_archive_path(normalized)
                    and target_path not in links, f"Ungültiges Linkziel: {target}")
            links[target_path] = target
        else:
            require(kind == "file", f"Unzulässiger Distributionseintrag: {name}")
            target_path.parent.mkdir(parents=True, exist_ok=True)
            with source, target_path.open("xb") as output:
                copy_checked(source, output, size, name)
            if mode & 0o111 or relative.startswith("bin/"):
                target_path.chmod(0o755)
    # Create links after all regular entries have been written into the staging directory.
    for target_path, target in links.items():
        target_path.parent.mkdir(parents=True, exist_ok=True)
        target_path.symlink_to(target)
    for target_path in links:
        require(target_path.resolve(strict=True).is_relative_to(directory.resolve()),
                f"Linkziel liegt außerhalb der Distribution: {target_path}")


def runtime_downloads(directory):
    plan = json.loads(read_small(directory / "app/runtime-downloads.json", MAX_MANIFEST))
    java = plan["java"][PLATFORM]
    maven = plan["maven"]
    target = "windows" if WINDOWS else "linux"
    extension = r"zip" if WINDOWS else r"tar\.gz"
    java_url = (r"https://github\.com/adoptium/temurin25-binaries/releases/download/jdk-[0-9.]+%2B[0-9]+/"
                rf"OpenJDK25U-jre_x64_{target}_hotspot_[0-9._]+\.{extension}")
    maven_url = (r"https://repo\.maven\.apache\.org/maven2/org/apache/maven/apache-maven/"
                 r"[0-9.]+/apache-maven-[0-9.]+-bin\.zip")
    distributions = []
    for name, metadata, pattern in (("runtime", java, java_url), ("maven", maven, maven_url)):
        require(isinstance(metadata, dict), f"Ungültige Download-Metadaten für {name}")
        url = metadata.get("url", "")
        require(isinstance(url, str) and re.fullmatch(pattern, url), f"Ungültige Downloadquelle für {name}")
        distributions.append((name, Download(posixpath.basename(url), url, metadata.get("size"), metadata.get("digest"))))
    libraries = plan["libraries"][PLATFORM]
    require(isinstance(libraries, list) and 0 < len(libraries) <= 1024, "Ungültige Anzahl von Bibliotheken.")
    downloads = []
    seen = set()
    for entry in libraries:
        require(isinstance(entry, dict), "Ungültige Metadaten einer Bibliothek.")
        path = entry.get("path", "")
        require(isinstance(path, str) and valid_archive_path(path)
                and re.fullmatch(r"[A-Za-z0-9_.+-]+(/[A-Za-z0-9_.+-]+){3,}\.jar", path),
                f"Ungültiger Bibliothekspfad: {path}")
        name = posixpath.basename(path)
        require(name.lower() not in seen, f"Bibliothek ist mehrdeutig: {name}")
        seen.add(name.lower())
        downloads.append(Download(name, MAVEN_CENTRAL + path, entry.get("size"), entry.get("digest")))
    return distributions, downloads


def validate_layout(directory):
    names = ["app/analyzer.jar", "maven/bin/m2.conf", "maven/conf/settings.xml",
             "runtime/bin/java.exe" if WINDOWS else "runtime/bin/java"]
    if WINDOWS:
        names.append("runtime/bin/javaw.exe")
    classifier = "win" if WINDOWS else "linux"
    for name in names:
        require((directory / name).is_file(), f"Erforderliche Datei fehlt: {name}")
    for pattern in (f"lib/javafx-graphics-*-{classifier}.jar", "maven/boot/plexus-classworlds-*.jar", "maven/lib/maven-core-3.*.jar"):
        require(any(directory.glob(pattern)), f"Erforderliche Bibliothek fehlt: {pattern}")


def default_root():
    if WINDOWS:
        return Path(os.environ["LOCALAPPDATA"]) / "MavenDependencyUpdateAnalyzer"
    data = Path(os.environ.get("XDG_DATA_HOME", ""))
    return (data if data.is_absolute() else Path.home() / ".local/share") / "mdua"


def windows_powershell():
    return str(Path(os.environ["SystemRoot"]) / "System32/WindowsPowerShell/v1.0/powershell.exe")


class Installation:
    def __init__(self, root):
        self.root = root.resolve()
        self.root.mkdir(parents=True, exist_ok=True)

    def directory(self, name):
        directory = self.root / name
        directory.mkdir(mode=0o700, exist_ok=True)
        info = directory.lstat()
        require(stat.S_ISDIR(info.st_mode) and not is_link(info), f"Ungültiger Installationsordner: {directory}")
        return directory

    def versions(self):
        try:
            text = read_small(self.root / "current-version.txt", 128).decode("utf-8").strip()
        except FileNotFoundError:
            return "", ""
        current, _, previous = text.partition("\n")
        require(valid_version(current) and (not previous or valid_version(previous)), "Ungültiger Versionszeiger.")
        return current, previous

    def installed(self, version):
        require(valid_version(version), "Keine installierte Version, bitte das Setup starten.")
        directory = self.directory("versions") / version
        info = directory.lstat()
        require(stat.S_ISDIR(info.st_mode) and not is_link(info), f"Ungültiger Versionsordner: {version}")
        marker = read_small(directory / ".verified", 512)
        require(marker.startswith(f"{version}\n".encode("utf-8")), f"Version {version} ist unvollständig.")
        validate_layout(directory)
        return directory

    def download(self, expected):
        directory = self.directory("downloads")
        digest = expected.digest[7:]
        destination = directory / f"{digest}.zip"
        try:
            info = destination.lstat()
            if stat.S_ISREG(info.st_mode) and not is_link(info) and info.st_size == expected.size:
                with destination.open("rb") as source:
                    cached_digest = hashlib.sha256()
                    for chunk in iter(lambda: source.read(1024**2), b""):
                        cached_digest.update(chunk)
                if cached_digest.hexdigest() == digest:
                    return destination
        except FileNotFoundError:
            pass
        require(shutil.disk_usage(directory).free >= expected.size, "Nicht genug freier Speicher für den Download.")
        try:
            with request(expected.url) as source, atomic_file(destination) as output:
                copy_checked(source, output, expected.size, expected.name, digest)
        except (OSError, ValueError) as error:
            raise ValueError(f"Download von {expected.name} fehlgeschlagen: {error}") from error
        return destination

    def load_runtime(self, directory, legacy=None):
        if legacy:
            unpack_component(legacy, directory, "deps", PLATFORM)
        else:
            distributions, libraries = runtime_downloads(directory)
            for name, download in distributions:
                unpack_distribution(self.download(download), directory / name, download.name.endswith(".tar.gz"))
            lib = directory / "lib"
            lib.mkdir()
            for download in libraries:
                cached = self.download(download)
                with cached.open("rb") as source, (lib / download.name).open("xb") as output:
                    copy_checked(source, output, download.size, download.name, download.digest[7:])
        validate_layout(directory)

    def prepare(self, release):
        with lock(self.root / "installation.lock"):
            current, _ = self.versions()
            version = release["tag_name"][1:]
            require(newer(version, current), f"Version {version} ist kein Upgrade.")
            app = release_asset(release, f"mdua-{version}-app.zip")
            legacy = release_asset(release, f"mdua-deps-{PLATFORM}.zip", optional=True)
            versions = self.directory("versions")
            for entry in versions.glob(".installing-*"):
                info = entry.lstat()
                if (re.fullmatch(r"\.installing-(?:[0-9]+|[a-z0-9_]{8})", entry.name)
                        and stat.S_ISDIR(info.st_mode) and not is_link(info)):
                    shutil.rmtree(entry)
            for entry in self.directory("downloads").glob(".mdua-*"):
                info = entry.lstat()
                if (re.fullmatch(r"\.mdua-(?:[0-9]+|[a-z0-9_]{8})", entry.name)
                        and stat.S_ISREG(info.st_mode) and not is_link(info)):
                    entry.unlink()
            marker = f"{version}\n{app.digest}\n"
            if legacy:
                marker += f"{legacy.digest}\n"
            destination = versions / version
            if destination.exists() or destination.is_symlink():
                self.installed(version)
                require(read_small(destination / ".verified", 512) == marker.encode("utf-8"),
                        f"Abweichendes vorhandenes Paket für {version}")
                return
            staging = Path(tempfile.mkdtemp(prefix=".installing-", dir=versions))
            try:
                unpack_component(self.download(app), staging, "app", version)
                self.load_runtime(staging, self.download(legacy) if legacy else None)
                write_text(staging / ".verified", marker)
                staging.rename(destination)
            finally:
                if staging.exists():
                    shutil.rmtree(staging)

    def commit(self, version, previous):
        with lock(self.root / "installation.lock"):
            current, _ = self.versions()
            require(current == previous, "Ausgangsversion hat sich während des Updates geändert.")
            write_text(self.root / "current-version.txt", f"{version}\n{previous}\n")
            for entry in self.directory("versions").iterdir():
                if valid_version(entry.name) and entry.name not in (version, previous) and newer(version, entry.name):
                    try:
                        self.installed(entry.name)
                        shutil.rmtree(entry)
                    except (OSError, ValueError):
                        pass

    def deploy_launcher(self):
        source = Path(__file__).resolve().parent
        for name in ("bootstrap.py", WRAPPER):
            destination = self.root / name
            if source != self.root:
                with (source / name).open("rb") as script, atomic_file(destination, 0o755) as output:
                    shutil.copyfileobj(script, output)

    def shortcut(self):
        launcher = self.root / WRAPPER
        if WINDOWS:
            shell_path = windows_powershell()
            arguments = subprocess.list2cmdline(["-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(launcher),
                                                "launch", "-Root", str(self.root)])
            environment = dict(os.environ, MDUA_SHELL=shell_path, MDUA_SHELL_ARGUMENTS=arguments)
            command = """
$ErrorActionPreference = 'Stop'
$shell = New-Object -ComObject WScript.Shell
$shortcut = $shell.CreateShortcut((Join-Path $shell.SpecialFolders.Item('Programs') 'Maven Dependency Update Analyzer.lnk'))
$shortcut.TargetPath = $env:MDUA_SHELL
$shortcut.Arguments = $env:MDUA_SHELL_ARGUMENTS
$shortcut.WindowStyle = 7
$shortcut.Save()
"""
            subprocess.run([shell_path, "-NoProfile", "-NonInteractive", "-Command", command], env=environment,
                           creationflags=subprocess.CREATE_NO_WINDOW, check=True)
        else:
            data = default_root().parent
            directory = data / "applications"
            directory.mkdir(parents=True, exist_ok=True)

            def desktop_argument(value):
                require("\n" not in value and "\r" not in value, "Ungültiger Pfad für den Menüeintrag.")
                for source, target in (("\\", "\\\\\\\\"), ('"', '\\\\"'), ("`", "\\\\`"), ("$", "\\\\$"), ("%", "%%")):
                    value = value.replace(source, target)
                return f'"{value}"'

            command = f"/bin/sh {desktop_argument(str(launcher))} launch -root {desktop_argument(str(self.root))}"
            write_text(directory / "de.mdua.Analyzer.desktop", "[Desktop Entry]\nType=Application\n"
                       f"Name=Maven Dependency Update Analyzer\nExec={command}\nTerminal=false\nCategories=Development;\n")

    def java_command(self, directory, session, version, failed, activation, smoke=False):
        executable = "java" if not WINDOWS else "java.exe" if smoke else "javaw.exe"
        java = directory / "runtime/bin" / executable
        arguments = [str(java), "--enable-native-access=ALL-UNNAMED", f"-Dmaven.home={directory / 'maven'}",
                     f"-Dmdua.install.root={self.root}", f"-Dmdua.install.session={session}",
                     f"-Dmdua.install.version={version}", f"-Dmdua.install.failedVersion={failed}",
                     f"-Dmdua.install.activation={str(activation).lower()}", f"-Dmdua.install.supervisor={os.getpid()}"]
        if smoke:
            arguments.append(f"-Duser.home={self.root}")
        arguments.extend(["-cp", os.pathsep.join((str(Path("app/analyzer.jar")), str(Path("lib/*")))),
                          "de.mdua.DesktopLauncher"])
        if smoke:
            arguments.append("--runtime-check")
        return arguments

    def activate(self, process, session, version, previous):
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline:
            require(process.poll() is None, f"Neue Version hat sich vor READY beendet: {process.returncode}")
            try:
                ready = read_small(session / "ready", 128).decode("utf-8")
            except FileNotFoundError:
                ready = ""
            if ready == version:
                require(process.poll() is None, "Neue Version wurde beendet.")
                self.commit(version, previous)
                return
            time.sleep(0.1)
        raise ValueError(f"Zeitlimit für den Start von {version} überschritten.")

    def supervise(self, current, candidate, shortcut):
        failed = ""
        while True:
            version = candidate or current
            with tempfile.TemporaryDirectory(prefix="session-", dir=self.directory("sessions")) as temporary:
                session = Path(temporary)
                activated = False
                process = None
                try:
                    directory = self.installed(version)
                    command = self.java_command(directory, session, version, failed, bool(candidate))
                    process = subprocess.Popen(command, cwd=directory)
                    if candidate:
                        self.activate(process, session, candidate, current)
                        activated = True
                    if shortcut:
                        try:
                            self.shortcut()
                        except (OSError, ValueError, subprocess.SubprocessError) as error:
                            print(f"Menüeintrag konnte nicht erstellt werden: {error}", file=sys.stderr)
                    require(process.wait() == 0, f"Analyzer wurde mit Fehler {process.returncode} beendet.")
                except (OSError, ValueError) as error:
                    if not candidate or not current or activated:
                        raise
                    print(f"Update auf {candidate} fehlgeschlagen: {error}", file=sys.stderr)
                    failed, candidate, shortcut = candidate, "", False
                    continue
                finally:
                    if process is not None and process.poll() is None:
                        process.kill()
                        process.wait()
                try:
                    requested = read_small(session / "request", 128).decode("utf-8").strip()
                except FileNotFoundError:
                    return
                require(valid_version(requested) and newer(requested, version), "Ungültiger Update-Auftrag.")
                current, candidate, failed, shortcut = version, requested, "", False

    def smoke(self, version, app, deps):
        require(valid_version(version) and app is not None, "Version und Anwendungsarchiv sind erforderlich.")
        with tempfile.TemporaryDirectory(prefix="smoke-", dir=self.root) as temporary:
            directory = Path(temporary)
            unpack_component(app, directory, "app", version)
            self.load_runtime(directory, deps)
            command = self.java_command(directory, directory, version, "", True, smoke=True)
            with subprocess.Popen(command, cwd=directory) as process:
                try:
                    self.activate(process, directory, version, self.versions()[0])
                    require(process.wait(timeout=45) == 0, "JavaFX-Startprüfung fehlgeschlagen.")
                finally:
                    if process.poll() is None:
                        process.kill()
            maven = directory / "maven"
            classworlds = list(maven.glob("boot/plexus-classworlds-*.jar"))
            require(len(classworlds) == 1, "Maven Classworlds konnte nicht eindeutig geladen werden.")
            subprocess.run([command[0], f"-Dmaven.home={maven}", f"-Dclassworlds.conf={maven / 'bin/m2.conf'}",
                            f"-Dmaven.multiModuleProjectDirectory={directory}", "-cp", str(classworlds[0]),
                            "org.codehaus.plexus.classworlds.launcher.Launcher", "--version"], cwd=directory, check=True)


def run():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("action", nargs="?", default="install", choices=("install", "launch", "check", "prepare", "smoke"))
    parser.add_argument("-root", "--root", type=Path, default=default_root())
    parser.add_argument("-version", "--version", default="")
    parser.add_argument("-no-shortcut", "--no-shortcut", action="store_true")
    parser.add_argument("-app", type=Path)
    parser.add_argument("-deps", type=Path)
    args = parser.parse_args()
    require(platform.machine().lower() in ("amd64", "x86_64") and (WINDOWS or sys.platform == "linux"),
            "Der Analyzer benötigt Windows oder Linux x64.")
    if args.action == "smoke":
        # Keep the temporary activation pointer separate even when testing an existing installation.
        with tempfile.TemporaryDirectory(prefix="mdua-package-smoke-") as temporary:
            Installation(Path(temporary)).smoke(args.version, args.app, args.deps)
        return
    install = Installation(args.root)
    if args.action == "check":
        release = find_release()
        if release is None:
            print("unpublished")
            return
        version = release["tag_name"][1:]
        if newer(version, install.versions()[0]):
            release_asset(release, f"mdua-{version}-app.zip")
            release_asset(release, f"mdua-deps-{PLATFORM}.zip", optional=True)
            print(version)
        else:
            print("current")
    elif args.action == "prepare":
        require(valid_version(args.version), "Eine stabile Versionsnummer ist erforderlich.")
        install.prepare(find_release(args.version))
    else:
        with lock(install.root / "app.lock"):
            current, _ = install.versions()
            candidate = ""
            setup = args.action == "install"
            if setup:
                release = find_release()
                require(release is not None, "Kein stabiles Release veröffentlicht.")
                version = release["tag_name"][1:]
                if newer(version, current):
                    install.prepare(release)
                    candidate = version
                install.deploy_launcher()
            install.supervise(current, candidate, setup and not args.no_shortcut)


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    sys.stderr.reconfigure(encoding="utf-8")
    try:
        run()
    except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError, zipfile.BadZipFile, tarfile.TarError) as error:
        print(error, file=sys.stderr)
        sys.exit(1)
