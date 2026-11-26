#!/usr/bin/env python3
"""Build the portable Chinese and English Windows MaxEnt Turbo editions."""

import argparse
import hashlib
import os
from pathlib import Path, PurePosixPath
import shutil
import stat
import subprocess
import sys
from uuid import uuid4
import zipfile

from build import ROOT, compile_sources, java_tool
from package_matrix_release import VERSION, build_jar, release_files


RELEASES = {language: f"maxent-turbo-desktop-v{VERSION}-windows-x64-{language}"
            for language in ("zh-CN", "en")}
FLATLAF_NAME = "flatlaf-3.4.1.jar"
FLATLAF_SHA256 = "8b4bbd34727f80e74555b2be3d8dcb994434654986c64f4298162247a9d35ffc"
MANIFEST = "MANIFEST.sha256"


def sha256(file):
    digest = hashlib.sha256()
    with file.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def add_file(archive, name, file, executable=False):
    entry = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
    entry.create_system = 3
    entry.external_attr = (0o100755 if executable else 0o100644) << 16
    entry.compress_type = zipfile.ZIP_DEFLATED
    with file.open("rb") as source, archive.open(entry, "w") as destination:
        shutil.copyfileobj(source, destination, 1024 * 1024)


def build_frontend(compiler, backend, flatlaf, temporary):
    source_path = ROOT / "src/main/java/density/desktop"
    sources = sorted(source_path.glob("*.java"))
    if not sources:
        raise ValueError("Desktop Java sources are missing")
    classes = temporary / "classes"
    classes.mkdir()
    compile_sources(compiler, sources, classes, str(backend) + os.pathsep + str(flatlaf))
    return classes


def frontend_jar(classes, temporary, language):
    manifest = (
        "Manifest-Version: 1.0\r\n"
        "Main-Class: density.desktop.DesktopMain\r\n"
        f"Implementation-Version: {VERSION}\r\n"
        "Class-Path: maxent-matrix.jar ../lib/" + FLATLAF_NAME + "\r\n\r\n"
    )
    target = temporary / ("maxent-matrix-desktop-" + language + ".jar")
    with zipfile.ZipFile(target, "w") as archive:
        info = zipfile.ZipInfo("META-INF/MANIFEST.MF", (1980, 1, 1, 0, 0, 0))
        archive.writestr(info, manifest)
        edition = zipfile.ZipInfo("density/desktop/edition-language", (1980, 1, 1, 0, 0, 0))
        archive.writestr(edition, (language + "\n").encode("ascii"))
        for file in sorted(classes.rglob("*.class")):
            add_file(archive, file.relative_to(classes).as_posix(), file)
    return target


def unpack_runtime(runtime_zip, target):
    """Extract the verified vendor archive relative to its single JRE root."""
    with zipfile.ZipFile(runtime_zip) as archive:
        roots = {PurePosixPath(info.filename).parts[0] for info in archive.infolist()}
        if len(roots) != 1:
            raise ValueError("Expected a single JRE archive root")
        for info in archive.infolist():
            name = info.filename
            path = PurePosixPath(name)
            if (path.is_absolute() or ".." in path.parts or ":" in name or "\\" in name
                    or stat.S_ISLNK(info.external_attr >> 16)):
                raise ValueError("Invalid entry in JRE archive: " + name)
            relative = path.parts[1:]
            if not relative:
                continue
            destination = target.joinpath(*relative)
            if info.is_dir():
                destination.mkdir(parents=True, exist_ok=True)
                continue
            destination.parent.mkdir(parents=True, exist_ok=True)
            with archive.open(info) as source, destination.open("xb") as output:
                shutil.copyfileobj(source, output, 1024 * 1024)
    for file in ("bin/java.exe", "bin/javaw.exe", "lib/modules", "release"):
        if not (target / file).is_file():
            raise ValueError("Windows JRE is missing " + file)
    release = (target / "release").read_text(encoding="utf-8")
    if 'OS_ARCH="x86_64"' not in release or 'OS_NAME="Windows"' not in release:
        raise ValueError("Expected a Windows x64 JRE")


def write_package(staging, backend, frontend, flatlaf, runtime, language):
    release = RELEASES[language]
    app = staging / release
    app.mkdir()
    files = {name: source for name, source in release_files(backend).items()
             if not name.startswith("docs/") or name.endswith(".zh-CN.md") == (language == "zh-CN")}
    guide = "DESKTOP.md" if language == "en" else "DESKTOP.zh-CN.md"
    files.update({
        "bin/maxent.bat": ROOT / "packaging/desktop/maxent.bat",
        "MaxEnt Turbo.bat": ROOT / "packaging/desktop/MaxEnt Turbo.bat",
        "bin/maxent-matrix-desktop.jar": frontend,
        "lib/" + FLATLAF_NAME: flatlaf,
        "docs/" + guide: ROOT / "docs" / guide,
    })
    for name, source in sorted(files.items()):
        destination = app / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        if name.endswith(".bat"):
            destination.write_bytes(source.read_bytes().replace(b"\r\n", b"\n").replace(b"\n", b"\r\n"))
        else:
            shutil.copyfile(source, destination)
        if name == "bin/maxent":
            destination.chmod(0o755)
    unpack_runtime(runtime, app / "runtime")
    contents = sorted((file.relative_to(app).as_posix(), file) for file in app.rglob("*") if file.is_file())
    manifest = app / MANIFEST
    manifest.write_bytes("".join(sha256(file) + "  " + name + "\n" for name, file in contents).encode("utf-8"))
    package = staging / (release + ".zip")
    with zipfile.ZipFile(package, "w") as archive:
        for name, file in sorted(contents + [(MANIFEST, manifest)]):
            add_file(archive, release + "/" + name, file, name == "bin/maxent")
    with zipfile.ZipFile(package) as archive:
        damaged = archive.testzip()
        if damaged is not None:
            raise ValueError("Desktop ZIP failed CRC verification: " + damaged)
    return app, package


def publish(app, package, dist):
    target = dist / app.name
    target_zip = dist / package.name
    previous = dist / (".previous-desktop-" + uuid4().hex)
    if dist.resolve() != dist or target.resolve() != target or target_zip.resolve() != target_zip:
        raise ValueError("Desktop release destination must be a direct path inside the output directory")
    if target.exists():
        manifest = target / MANIFEST
        if not manifest.is_file():
            raise ValueError("Existing desktop directory has no release manifest: " + str(target))
        contents = sorted((file.relative_to(target).as_posix(), file)
                          for file in target.rglob("*") if file.is_file() and file != manifest)
        recorded = "".join(sha256(file) + "  " + name + "\n" for name, file in contents)
        if manifest.read_text(encoding="utf-8") != recorded:
            raise ValueError("Existing desktop directory differs from its release manifest: " + str(target))
        target.rename(previous)
    try:
        app.rename(target)
        package.replace(target_zip)
    except OSError:
        if target.is_dir() and not app.exists():
            target.rename(app)
        if previous.exists() and not target.exists():
            previous.rename(target)
        raise
    if previous.exists() and previous.resolve().parent == dist:
        shutil.rmtree(previous)
    return target, target_zip


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--flatlaf-jar", type=Path, required=True, help="Official FlatLaf 3.4.1 JAR")
    parser.add_argument("--runtime-zip", type=Path, required=True, help="Official Windows x64 OpenJDK JRE ZIP")
    parser.add_argument("--runtime-sha256", required=True, help="Published SHA-256 of the JRE ZIP")
    parser.add_argument("--backend-jar", type=Path, help="Use a previously built matrix engine")
    parser.add_argument("--edition", choices=["all", *RELEASES], default="all",
                        help="Build both language editions or only the selected edition")
    parser.add_argument("--output-directory", type=Path, default=ROOT / "dist",
                        help="Directory for release staging, unpacked editions, and ZIPs (default: workspace dist)")
    parser.add_argument("--javac")
    parser.add_argument("--java")
    args = parser.parse_args()
    try:
        flatlaf = args.flatlaf_jar.resolve(strict=True)
        runtime = args.runtime_zip.resolve(strict=True)
        if sha256(flatlaf) != FLATLAF_SHA256:
            raise ValueError("FlatLaf 3.4.1 JAR failed SHA-256 verification")
        if sha256(runtime) != args.runtime_sha256.lower():
            raise ValueError("JRE ZIP failed SHA-256 verification")
        dist = Path(os.path.abspath(args.output_directory.expanduser()))
        if dist.resolve() != dist:
            raise ValueError("Output directory must be a direct path without symlinks")
        backend = args.backend_jar.resolve(strict=True) if args.backend_jar else build_jar(args.javac, args.java)
        dist.mkdir(parents=True, exist_ok=True)
        temporary = dist / (".desktop-" + uuid4().hex)
        temporary.mkdir()
        try:
            classes = build_frontend(java_tool("javac", args.javac), backend, flatlaf, temporary)
            languages = list(RELEASES) if args.edition == "all" else [args.edition]
            staged = []
            for language in languages:
                frontend = frontend_jar(classes, temporary, language)
                staged.append(write_package(temporary, backend, frontend, flatlaf, runtime, language))
            for app, package in staged:
                target, archive = publish(app, package, dist)
                print("Desktop release directory:", target)
                print("Desktop release ZIP:", archive)
                print("Desktop release SHA-256:", sha256(archive))
        finally:
            if temporary.resolve() == temporary and temporary.parent == dist:
                shutil.rmtree(temporary)
    except (OSError, KeyError, ValueError, zipfile.BadZipFile, subprocess.CalledProcessError) as error:
        parser.exit(1, str(error) + "\n")


if __name__ == "__main__":
    main()
