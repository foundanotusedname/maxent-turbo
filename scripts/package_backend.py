#!/usr/bin/env python3
"""Package a verified backend build and its reproducible sources/evidence."""
import hashlib
import json
from pathlib import Path
import zipfile

ROOT = Path(__file__).resolve().parents[1]


def sha(data):
    return hashlib.sha256(data).hexdigest()


def main():
    report = json.loads((ROOT / "build/backend/build-report.json").read_text(encoding="utf-8"))
    acceptance = json.loads((ROOT / "analysis/backend/acceptance.json").read_text(encoding="utf-8"))
    jar = ROOT / "build/maxent-backend.jar"
    if not acceptance.get("passed") or sha(jar.read_bytes()) != report["sha256"]:
        raise SystemExit("Backend delivery does not match a passed acceptance record")
    if acceptance["artifact"]["sha256"] != report["sha256"]:
        raise SystemExit("Backend acceptance refers to a different artifact")
    regression = ROOT / acceptance["regression"]["directory"]
    regression.resolve().relative_to(ROOT)
    regression_report = regression / "report.json"
    if sha(regression_report.read_bytes()) != acceptance["regression"]["sha256"]:
        raise SystemExit("Backend acceptance refers to a different regression report")
    sources = {name.replace("\\", "/"): digest for name, digest in report["source_sha256"].items()}
    actual = {p.relative_to(ROOT / "src/main/java").as_posix(): p
              for p in (ROOT / "src/main/java").rglob("*.java")}
    if set(actual) != set(sources) or any(sha(actual[name].read_bytes()) != digest for name, digest in sources.items()):
        raise SystemExit("Current sources differ from the tested backend build")
    with zipfile.ZipFile(jar) as archive:
        manifest = archive.read("META-INF/MANIFEST.MF").decode("ascii")
        if "Main-Class: density.backend.BackendCli\r\n" not in manifest:
            raise SystemExit("Backend JAR has an unexpected entry point")

    trees = ("src", "scripts", "docs", "examples/backend", "analysis/fixtures", "analysis/backend",
             "upstream/Maxent", "distribution/maxent")
    explicit = ("README.md", ".gitignore", "LICENSE.md", "license-summary.txt", "license-3rd-party.txt",
                "upstream/provenance.json", "build/maxent-backend.jar", "build/maxent-engine.jar", "build/maxent-round1.jar",
                "build/original/maxent.jar", "build/original/build-report.json",
                "build/backend/build-report.json", "build/backend-engine/build-report.json",
                "build/backend-repro/build-report.json")
    files = {ROOT / name for name in explicit}
    for tree in trees:
        directory = ROOT / tree
        if not directory.is_dir():
            raise SystemExit("Missing backend delivery tree: " + tree)
        files.update(p for p in directory.rglob("*") if p.is_file()
                     and "__pycache__" not in p.parts and p.suffix != ".pyc")
    # Keep measurement drivers without including machine-local class folders.
    files.update(p for p in (ROOT / "analysis/performance-20261121").iterdir()
                 if p.is_file() and p.suffix in {".py", ".java"})
    for path in files:
        path.resolve().relative_to(ROOT)
        if not path.is_file():
            raise SystemExit("Missing backend delivery file: " + str(path))

    delivery = ROOT / "build/delivery"
    delivery.mkdir(parents=True, exist_ok=True)
    target = delivery / "maxent-backend-development.zip"
    temporary = target.with_suffix(".zip.tmp")
    hashes = {}
    with zipfile.ZipFile(temporary, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        for path in sorted(files, key=lambda p: p.relative_to(ROOT).as_posix()):
            name = path.relative_to(ROOT).as_posix()
            data = path.read_bytes()
            hashes[name] = sha(data)
            info = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            info.compress_type = zipfile.ZIP_DEFLATED
            archive.writestr(info, data, compresslevel=9)
        manifest = "".join(digest + "  " + name + "\n" for name, digest in hashes.items())
        info = zipfile.ZipInfo("MANIFEST.sha256", (1980, 1, 1, 0, 0, 0))
        info.create_system = 3
        info.external_attr = 0o100644 << 16
        info.compress_type = zipfile.ZIP_DEFLATED
        archive.writestr(info, manifest.encode("utf-8"), compresslevel=9)
    with zipfile.ZipFile(temporary) as archive:
        if archive.testzip() is not None or set(archive.namelist()) != set(hashes) | {"MANIFEST.sha256"}:
            raise SystemExit("Backend ZIP integrity failure")
        for name, digest in hashes.items():
            if sha(archive.read(name)) != digest:
                raise SystemExit("Backend ZIP checksum failure: " + name)
    temporary.replace(target)
    checksums = [(jar, "../maxent-backend.jar"), (ROOT / "build/maxent-engine.jar", "../maxent-engine.jar"), (target, target.name)]
    (delivery / "BACKEND-SHA256SUMS").write_bytes("".join(sha(p.read_bytes()) + "  " + name + "\n" for p, name in checksums).encode("utf-8"))
    print(json.dumps({"archive": str(target), "bytes": target.stat().st_size,
                      "files": len(hashes), "sha256": sha(target.read_bytes()), "verified": True}, indent=2))


if __name__ == "__main__":
    main()
