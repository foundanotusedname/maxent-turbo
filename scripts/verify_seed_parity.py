#!/usr/bin/env python3
"""Verify exact training seed parity between official MaxEnt 3.4.4 and MaxEnt Turbo."""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time


ROOT = Path(__file__).resolve().parents[1]
DEFAULT_ORIG_JAR = ROOT / "distribution" / "maxent" / "maxent.jar"
DEFAULT_TURBO_JAR = ROOT / "build" / "maxent-engine.jar"
DEFAULT_FIXTURES = ROOT / "analysis" / "fixtures"


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def run_maxent(java: str, jar: Path, outdir: Path, extra_args: list[str]) -> None:
    if outdir.exists():
        shutil.rmtree(outdir)
    outdir.mkdir(parents=True, exist_ok=True)
    cmd = [
        java, "-Djava.awt.headless=true", "-Xmx256m", "-jar", str(jar),
        "visible=false", "warnings=false", "plots=false", "pictures=false",
        "askoverwrite=false", "cache=false", "appendtoresultsfile=false",
        "threads=1", "maximumiterations=50",
        f"outputdirectory={outdir}",
    ] + extra_args
    proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    if proc.returncode != 0:
        raise RuntimeError(f"Command failed ({proc.returncode}): {' '.join(cmd)}\n{proc.stderr}")


def collect_hashes(outdir: Path) -> dict[str, str]:
    result = {}
    for path in sorted(outdir.iterdir()):
        if path.is_file() and (
            path.name.endswith(".lambdas")
            or path.name.endswith("_samplePredictions.csv")
            or path.name.endswith("_omission.csv")
        ):
            result[path.name] = sha256(path)
    return result


def verify(java: str, orig_jar: Path, turbo_jar: Path, fixtures: Path, scratch: Path | None) -> dict:
    swd = [
        f"samplesfile={fixtures / 'samples-swd.csv'}",
        f"environmentallayers={fixtures / 'background.csv'}",
    ]
    ras = [
        f"samplesfile={fixtures / 'samples-raster.csv'}",
        f"environmentallayers={fixtures / 'layers'}",
    ]
    # Modes where upstream MaxEnt 3.4.4 honors randomseed=false deterministically.
    parity_cases = [
        ("swd_single_seed0", swd + ["randomseed=false"]),
        ("swd_holdout25_seed0", swd + ["randomseed=false", "randomtestpoints=25"]),
        ("raster_single_seed0", ras + ["randomseed=false", "maximumbackground=50"]),
        ("raster_holdout25_seed0", ras + ["randomseed=false", "maximumbackground=50", "randomtestpoints=25"]),
        ("swd_cv3_seed0", swd + ["randomseed=false", "replicates=3", "replicatetype=crossvalidate"]),
        ("raster_cv3_seed0", ras + ["randomseed=false", "maximumbackground=50", "replicates=3", "replicatetype=crossvalidate"]),
    ]
    # Modes where upstream MaxEnt 3.4.4 forces randomseed=true (wall-clock),
    # whereas MaxEnt Turbo provides deterministic reproducible replicates.
    extension_cases = [
        ("swd_bootstrap3_seed0", swd + ["randomseed=false", "replicates=3", "replicatetype=bootstrap"]),
        ("swd_subsample3_seed0", swd + ["randomseed=false", "replicates=3", "replicatetype=subsample", "randomtestpoints=25"]),
        ("swd_bootstrap3_seed42", swd + ["randomseed=false", "randomseedvalue=42", "replicates=3", "replicatetype=bootstrap"]),
    ]

    report = {"parity_cases": [], "extension_cases": [], "passed": True}
    tmp_ctx = tempfile.TemporaryDirectory(prefix="maxent-seed-parity-", dir=str(scratch) if scratch else None)
    try:
        tmp = Path(tmp_ctx.name)
        for name, args in parity_cases:
            o1, o2 = tmp / f"{name}_o1", tmp / f"{name}_o2"
            t1, t2 = tmp / f"{name}_t1", tmp / f"{name}_t2"
            run_maxent(java, orig_jar, o1, args)
            run_maxent(java, orig_jar, o2, args)
            run_maxent(java, turbo_jar, t1, args)
            run_maxent(java, turbo_jar, t2, args)
            ho1, ho2 = collect_hashes(o1), collect_hashes(o2)
            ht1, ht2 = collect_hashes(t1), collect_hashes(t2)
            ok = bool(ho1) and (ho1 == ho2) and (ht1 == ht2) and (ho1 == ht1)
            report["parity_cases"].append({
                "name": name,
                "files": len(ho1),
                "upstream_deterministic": ho1 == ho2,
                "turbo_deterministic": ht1 == ht2,
                "byte_identical_to_upstream": ho1 == ht1,
                "passed": ok,
            })
            if not ok:
                report["passed"] = False

        for name, args in extension_cases:
            t1, t2 = tmp / f"{name}_t1", tmp / f"{name}_t2"
            run_maxent(java, turbo_jar, t1, args)
            time.sleep(0.05)
            run_maxent(java, turbo_jar, t2, args)
            ht1, ht2 = collect_hashes(t1), collect_hashes(t2)
            # Ensure replicates inside a single run are not identical to each other
            lambdas = sorted(v for k, v in ht1.items() if k.endswith(".lambdas"))
            distinct = len(set(lambdas)) > 1
            entry = {
                "name": name,
                "files": len(ht1),
                "turbo_deterministic": ht1 == ht2,
                "replicates_distinct": distinct,
            }
            if "randomseedvalue=" not in " ".join(args):
                o1, o2 = tmp / f"{name}_o1", tmp / f"{name}_o2"
                run_maxent(java, orig_jar, o1, args)
                time.sleep(0.05)
                run_maxent(java, orig_jar, o2, args)
                entry["upstream_forced_randomseed_true"] = "randomseed: true" in (o1 / "maxent.log").read_text(encoding="utf-8", errors="replace")
                entry["upstream_nondeterministic"] = collect_hashes(o1) != collect_hashes(o2)
            entry["passed"] = bool(ht1) and entry["turbo_deterministic"] and distinct
            report["extension_cases"].append(entry)
            if not entry["passed"]:
                report["passed"] = False
    finally:
        tmp_ctx.cleanup()
    return report


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default=shutil.which("java") or "java")
    parser.add_argument("--orig-jar", type=Path, default=DEFAULT_ORIG_JAR)
    parser.add_argument("--turbo-jar", type=Path, default=DEFAULT_TURBO_JAR)
    parser.add_argument("--fixtures", type=Path, default=DEFAULT_FIXTURES)
    parser.add_argument("--scratch", type=Path, default=None)
    parser.add_argument("--json-out", type=Path, default=None)
    args = parser.parse_args()

    report = verify(args.java, args.orig_jar.resolve(strict=True), args.turbo_jar.resolve(strict=True),
                    args.fixtures.resolve(strict=True), args.scratch)
    if args.json_out:
        args.json_out.parent.mkdir(parents=True, exist_ok=True)
        args.json_out.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, indent=2))
    if not report["passed"]:
        sys.exit(1)


if __name__ == "__main__":
    main()
