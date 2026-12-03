#!/usr/bin/env python3
"""Build the MaxEnt Turbo CLI release and its Python and R SDK source packages."""

import argparse
import hashlib
from pathlib import Path
import shutil
import subprocess
import sys
from uuid import uuid4
import zipfile


ROOT = Path(__file__).resolve().parents[1]
VERSION = "2.1.0"
RELEASE = f"maxent-turbo-cli-v{VERSION}"
MAIN_CLASS = "density.backend.BackendCli"
MANIFEST = "MANIFEST.sha256"
STATIC_FILES = {
    "bin/maxent.bat": "packaging/bin/maxent.bat",
    "bin/maxent": "packaging/bin/maxent",
    "python/pyproject.toml": "python/pyproject.toml",
    "templates/matrix_project_template.json": "templates/matrix_project_template.json",
    "templates/train_archive_template.json": "templates/train_archive_template.json",
    "docs/CLI_REFERENCE.md": "docs/CLI_REFERENCE.md",
    "docs/CLI_REFERENCE.zh-CN.md": "docs/CLI_REFERENCE.zh-CN.md",
    "docs/THRESHOLD_RULES.md": "docs/THRESHOLD_RULES.md",
    "docs/THRESHOLD_RULES.zh-CN.md": "docs/THRESHOLD_RULES.zh-CN.md",
    "CITATION.cff": "CITATION.cff",
    "LICENSE.md": "LICENSE.md",
    "license-summary.txt": "license-summary.txt",
    "license-3rd-party.txt": "license-3rd-party.txt",
}
R_PACKAGE_FILES = (".Rbuildignore", "DESCRIPTION", "LICENSE", "NAMESPACE", "README.md")
R_PACKAGE_DIRECTORIES = ("R", "man", "tests")


def build_jar(javac, java):
    output = ROOT / "build" / f"software-package-{VERSION}"
    command = [sys.executable, str(ROOT / "scripts/build.py"), "--output", str(output),
               "--main-class", MAIN_CLASS]
    if javac:
        command += ["--javac", javac]
    if java:
        command += ["--java", java]
    subprocess.run(command, cwd=ROOT, check=True)
    return output / "maxent.jar"


def release_files(jar):
    with zipfile.ZipFile(jar) as backend:
        manifest = backend.read("META-INF/MANIFEST.MF").decode("ascii").splitlines()
        if "Main-Class: " + MAIN_CLASS not in manifest or backend.testzip() is not None:
            raise ValueError("Expected an intact MaxEnt backend JAR: " + str(jar))
    sdk = ROOT / "python/maxent_matrix"
    if not (sdk / "__init__.py").is_file():
        raise ValueError("Python SDK is missing: " + str(sdk))
    r_sdk = ROOT / "r"
    for name in ("DESCRIPTION", "NAMESPACE"):
        if not (r_sdk / name).is_file():
            raise ValueError("R SDK is missing " + str(r_sdk / name))
    files = {name: ROOT / source for name, source in STATIC_FILES.items()}
    files["bin/maxent-matrix.jar"] = jar
    for file in sdk.rglob("*"):
        if file.is_file() and "__pycache__" not in file.parts and file.suffix not in {".pyc", ".pyo"}:
            files[file.relative_to(ROOT).as_posix()] = file
    for name in R_PACKAGE_FILES:
        file = r_sdk / name
        if file.is_file():
            files[file.relative_to(ROOT).as_posix()] = file
    for name in R_PACKAGE_DIRECTORIES:
        for file in (r_sdk / name).rglob("*"):
            relative = file.relative_to(r_sdk)
            if (file.is_file() and file.suffix.lower() != ".log"
                    and not any(part.startswith(".") for part in relative.parts)
                    and file.resolve() == file):
                files[file.relative_to(ROOT).as_posix()] = file
    return files


def write_release(target, files):
    hashes = []
    for name, source in sorted(files.items()):
        data = source.read_bytes()
        if name in {"bin/maxent", "bin/maxent.bat"}:
            data = data.replace(b"\r\n", b"\n")
        if name == "bin/maxent.bat":
            data = data.replace(b"\n", b"\r\n")
        file = target / name
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_bytes(data)
        if name == "bin/maxent":
            file.chmod(0o755)
        hashes.append(hashlib.sha256(data).hexdigest() + "  " + name + "\n")
    (target / MANIFEST).write_bytes("".join(hashes).encode("utf-8"))


def verify_release(target):
    hashes = []
    for file in sorted(target.rglob("*"), key=lambda path: path.relative_to(target).as_posix()):
        if file.is_symlink() or file.resolve() != file:
            raise ValueError("Release directory contains a linked path: " + str(file))
        if file.is_file() and file != target / MANIFEST:
            name = file.relative_to(target).as_posix()
            hashes.append(hashlib.sha256(file.read_bytes()).hexdigest() + "  " + name + "\n")
    if (target / MANIFEST).read_text(encoding="utf-8") != "".join(hashes):
        raise ValueError("Release files differ from the checksum manifest: " + str(target))


def write_zip(zip_path, release, names):
    with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        for name in sorted(set(names) | {MANIFEST}):
            entry = zipfile.ZipInfo(RELEASE + "/" + name, (1980, 1, 1, 0, 0, 0))
            entry.create_system = 3
            entry.external_attr = (0o100755 if name == "bin/maxent" else 0o100644) << 16
            entry.compress_type = zipfile.ZIP_DEFLATED
            archive.writestr(entry, (release / name).read_bytes(), compresslevel=9)
    with zipfile.ZipFile(zip_path) as archive:
        if archive.testzip() is not None:
            raise ValueError("Release ZIP failed CRC verification: " + str(zip_path))


def package(jar):
    files = release_files(jar)
    dist = ROOT / "dist"
    target = dist / RELEASE
    if dist.resolve() != dist or target.resolve() != target:
        raise ValueError("Release destination must be inside the workspace: " + str(target))
    dist.mkdir(exist_ok=True)
    staging = dist / (".matrix-release-" + uuid4().hex)
    staging.mkdir()
    previous = staging / "previous"
    published = False
    try:
        release = staging / RELEASE
        archive = staging / (RELEASE + ".zip")
        write_release(release, files)
        verify_release(release)
        write_zip(archive, release, files)

        if target.exists():
            verify_release(target)
            target.rename(previous)
        try:
            release.rename(target)
            archive.replace(dist / archive.name)
            published = True
        except OSError:
            if target.is_dir() and not release.exists():
                target.rename(release)
            if previous.exists() and not target.exists():
                previous.rename(target)
            raise
    finally:
        if staging.resolve() != staging or staging.parent != dist.resolve():
            raise ValueError("Unsafe release staging path: " + str(staging))
        if published or not previous.exists():
            shutil.rmtree(staging)
        else:
            print("Previous release preserved at:", previous, file=sys.stderr)
    print("Release directory:", target)
    published_archive = dist / archive.name
    print("Release ZIP:", published_archive)
    print("Release SHA-256:", hashlib.sha256(published_archive.read_bytes()).hexdigest())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, help="Package an existing backend JAR instead of rebuilding")
    parser.add_argument("--javac", help="Java compiler used when rebuilding")
    parser.add_argument("--java", help="Java runtime used when rebuilding")
    args = parser.parse_args()
    try:
        package(args.jar.resolve() if args.jar else build_jar(args.javac, args.java))
    except (OSError, KeyError, ValueError, zipfile.BadZipFile, subprocess.CalledProcessError) as error:
        parser.exit(1, str(error) + "\n")


if __name__ == "__main__":
    main()
