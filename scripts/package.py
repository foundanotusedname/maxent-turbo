#!/usr/bin/env python3
"""Package the frozen round-one sources and complete final validation evidence."""

import hashlib
import json
from pathlib import Path
import zipfile


ROOT = Path(__file__).resolve().parents[1]
DELIVERY = ROOT / "build" / "delivery"
ARCHIVE = DELIVERY / "maxent-round1-development.zip"

# Historical analysis stays available; only the completed final round-one runs
# enter the delivery. Compiler installations and transient build trees do not.
TREES = (
    "src", "scripts", "docs", "distribution/maxent", "upstream/Maxent",
    "analysis/fixtures", "analysis/runs", "analysis/inference",
    "analysis/round1/regression-20261111-000420",
    "analysis/round1/benchmark-20261111-001911",
)
FILES = (
    "README.md", ".gitignore", "LICENSE.md", "license-3rd-party.txt",
    "license-summary.txt", "upstream/provenance.json",
    "analysis/round1/environment.json", "analysis/round1/acceptance-final.json",
    "analysis/round1/final-hotspots.json", "analysis/round1/production-changes.json",
    "build/maxent-round1.jar", "build/original/maxent.jar",
    "build/original/build-report.json", "build/optimized/build-report.json",
    "build/repro/build-report.json", "build/delivery/maxent-round1-upstream.patch",
)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def zip_info(name):
    info = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
    info.create_system = 3
    info.external_attr = 0o100644 << 16
    info.compress_type = zipfile.ZIP_DEFLATED
    return info


def main():
    accepted_sources = json.loads((ROOT / "build/optimized/build-report.json").read_text())["source_sha256"]
    actual_sources = {p.relative_to(ROOT / "src/main/java").as_posix(): p
                      for p in (ROOT / "src/main/java").rglob("*.java")}
    normalized_sources = {name.replace("\\", "/"): sha for name, sha in accepted_sources.items()}
    if (set(actual_sources) != set(normalized_sources)
            or any(digest(actual_sources[name].read_bytes()) != sha
                   for name, sha in normalized_sources.items())):
        raise SystemExit("Round-one sources changed. Repackage round one from its frozen development ZIP; "
                         "use the backend delivery workflow for the current sources.")
    paths = {ROOT / rel for rel in FILES}
    for rel in TREES:
        tree = ROOT / rel
        if not tree.is_dir():
            raise SystemExit("Missing delivery directory: " + rel)
        paths.update(p for p in tree.rglob("*") if p.is_file()
                     and "__pycache__" not in p.parts and p.suffix != ".pyc")
    paths.update(p for p in (ROOT / "analysis").iterdir() if p.is_file())
    for path in paths:
        if not path.is_file():
            raise SystemExit("Missing delivery file: " + str(path))
        path.resolve().relative_to(ROOT)

    acceptance = json.loads((ROOT / "analysis/round1/acceptance-final.json").read_text())
    artifact = ROOT / "build/maxent-round1.jar"
    if digest(artifact.read_bytes()) != acceptance["artifact"]["sha256"]:
        raise SystemExit("Delivery JAR does not match accepted artifact")

    DELIVERY.mkdir(parents=True, exist_ok=True)
    temporary = ARCHIVE.with_suffix(".zip.tmp")
    manifest = {}
    with zipfile.ZipFile(temporary, "w", compression=zipfile.ZIP_DEFLATED,
                         compresslevel=9) as archive:
        for path in sorted(paths, key=lambda p: p.relative_to(ROOT).as_posix()):
            name = path.relative_to(ROOT).as_posix()
            data = path.read_bytes()
            manifest[name] = digest(data)
            archive.writestr(zip_info(name), data, compresslevel=9)
        hashes = "".join(sha + "  " + name + "\n" for name, sha in manifest.items())
        archive.writestr(zip_info("MANIFEST.sha256"), hashes.encode("utf-8"))

    # Verify every archived byte against the input manifest before publishing it.
    with zipfile.ZipFile(temporary) as archive:
        if archive.testzip() is not None:
            raise SystemExit("Delivery ZIP failed CRC verification")
        if set(archive.namelist()) != set(manifest) | {"MANIFEST.sha256"}:
            raise SystemExit("Delivery ZIP entry set does not match manifest")
        for name, sha in manifest.items():
            if digest(archive.read(name)) != sha:
                raise SystemExit("Delivery ZIP hash mismatch: " + name)
    temporary.replace(ARCHIVE)

    checksum_paths = (
        (artifact, "../maxent-round1.jar"),
        (DELIVERY / "maxent-round1-upstream.patch", "maxent-round1-upstream.patch"),
        (ARCHIVE, ARCHIVE.name),
    )
    checksums = "".join(digest(p.read_bytes()) + "  " + name + "\n"
                        for p, name in checksum_paths)
    (DELIVERY / "SHA256SUMS").write_bytes(checksums.encode("utf-8"))
    print(json.dumps({"archive": str(ARCHIVE), "files": len(manifest),
                      "bytes": ARCHIVE.stat().st_size,
                      "sha256": digest(ARCHIVE.read_bytes()),
                      "all_entry_hashes_verified": True}, indent=2))


if __name__ == "__main__":
    main()
