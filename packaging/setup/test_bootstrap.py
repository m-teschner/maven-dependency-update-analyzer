import hashlib
import io
import json
from pathlib import Path
import sys
import tarfile
import tempfile
import unittest
from unittest.mock import patch
import zipfile

# The Windows embeddable distribution keeps the script directory off sys.path.
sys.path.insert(0, str(Path(__file__).resolve().parent))
import bootstrap


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def zip_bytes(files):
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w") as package:
        for name, data in files.items():
            package.writestr(name, data)
    return output.getvalue()


def tar_bytes(files):
    output = io.BytesIO()
    with tarfile.open(fileobj=output, mode="w:gz") as package:
        for name, data in files.items():
            entry = tarfile.TarInfo(name)
            entry.size = len(data)
            package.addfile(entry, io.BytesIO(data))
    return output.getvalue()


class SetupTests(unittest.TestCase):
    def test_prepare_installation_and_update_with_the_same_verified_downloads(self):
        system, classifier, extension = ("windows", "win", "zip") if bootstrap.WINDOWS else ("linux", "linux", "tar.gz")
        java_url = ("https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25.0.5%2B8/"
                    f"OpenJDK25U-jre_x64_{system}_hotspot_25.0.5_8.{extension}")
        maven_url = bootstrap.MAVEN_CENTRAL + "org/apache/maven/apache-maven/3.9.15/apache-maven-3.9.15-bin.zip"
        library = f"org/openjfx/javafx-graphics/25.0.5/javafx-graphics-25.0.5-{classifier}.jar"
        java = {"java/bin/java.exe": b"java", "java/bin/javaw.exe": b"javaw"} if bootstrap.WINDOWS else {"java/bin/java": b"java"}
        maven = {f"maven/{name}": b"maven" for name in ("bin/m2.conf", "conf/settings.xml",
                                                        "boot/plexus-classworlds-2.jar", "lib/maven-core-3.9.15.jar")}
        blobs = {java_url: zip_bytes(java) if bootstrap.WINDOWS else tar_bytes(java),
                 maven_url: zip_bytes(maven), bootstrap.MAVEN_CENTRAL + library: b"javafx"}

        def metadata(url):
            return {"size": len(blobs[url]), "digest": "sha256:" + sha256(blobs[url])}

        calls = []

        def fetch(url):
            calls.append(url)
            return io.BytesIO(blobs[url])

        with tempfile.TemporaryDirectory() as path, patch.object(bootstrap, "request", side_effect=fetch):
            install = bootstrap.Installation(Path(path))
            previous = ""
            for version in ("1.2.3", "1.2.4"):
                plan = {"java": {bootstrap.PLATFORM: {"url": java_url, **metadata(java_url)}},
                        "maven": {"url": maven_url, **metadata(maven_url)},
                        "libraries": {bootstrap.PLATFORM: [{"path": library, **metadata(bootstrap.MAVEN_CENTRAL + library)}]}}
                app_files = {"app/analyzer.jar": version.encode(), "app/runtime-downloads.json": json.dumps(plan).encode()}
                app_files[bootstrap.MANIFEST] = json.dumps({"product": "mdua", "protocol": 1, "kind": "app", "identity": version,
                    "files": {name: {"sha256": sha256(data), "size": len(data)} for name, data in app_files.items()}}).encode()
                name = f"mdua-{version}-app.zip"
                url = f"https://github.com/{bootstrap.REPOSITORY}/releases/download/v{version}/{name}"
                blobs[url] = zip_bytes(app_files)
                release = {"tag_name": f"v{version}", "assets": [{"name": name, "browser_download_url": url, "state": "uploaded", **metadata(url)}]}

                install.prepare(release)
                self.assertEqual(install.versions()[0], previous)
                self.assertEqual((install.installed(version) / "app/analyzer.jar").read_bytes(), version.encode())
                calls_before_retry = len(calls)
                install.prepare(release)
                self.assertEqual(len(calls), calls_before_retry)
                ready = install.directory("sessions") / "ready"
                bootstrap.write_text(ready, version)
                install.activate(type("Running", (), {"poll": lambda self: None, "returncode": None})(), ready.parent, version, previous)
                self.assertEqual(install.versions(), (version, previous))
                previous = version
            self.assertEqual(calls.count(java_url), 1)
            self.assertEqual(calls.count(maven_url), 1)
            self.assertEqual(calls.count(bootstrap.MAVEN_CENTRAL + library), 1)

    def test_wrong_digest_does_not_enter_the_download_cache(self):
        data = b"wrong bytes"
        item = bootstrap.Download("runtime.zip", "https://example.invalid/runtime.zip", len(data), "sha256:" + "0" * 64)
        with tempfile.TemporaryDirectory() as path, patch.object(bootstrap, "request", return_value=io.BytesIO(data)):
            install = bootstrap.Installation(Path(path))
            with self.assertRaisesRegex(ValueError, "SHA-256"):
                install.download(item)
            self.assertEqual(list(install.directory("downloads").iterdir()), [])

    def test_supervisor_restores_previous_version_after_failed_activation(self):
        with tempfile.TemporaryDirectory() as path, patch("sys.stderr", new_callable=io.StringIO) as errors:
            install = bootstrap.Installation(Path(path))
            bootstrap.write_text(install.root / "current-version.txt", "1.2.3\n")
            with patch.object(install, "installed", return_value=install.root), patch.object(install, "java_command") as launch:
                launch.side_effect = [[sys.executable, "-I", "-c", "raise SystemExit(4)"],
                                      [sys.executable, "-I", "-c", "pass"]]
                install.supervise("1.2.3", "1.2.4", shortcut=False)
                self.assertEqual(launch.call_args.args[2:], ("1.2.3", "1.2.4", False))
            self.assertEqual(install.versions(), ("1.2.3", ""))
            self.assertIn("Update auf 1.2.4 fehlgeschlagen", errors.getvalue())

    def test_distribution_traversal_is_rejected(self):
        with tempfile.TemporaryDirectory() as path:
            root = Path(path)
            archive = root / "runtime.zip"
            archive.write_bytes(zip_bytes({"distribution/../escape": b"data"}))
            with self.assertRaisesRegex(ValueError, "Distributionseintrag"):
                bootstrap.unpack_distribution(archive, root / "runtime", False)
            self.assertFalse((root / "escape").exists())


if __name__ == "__main__":
    unittest.main()
