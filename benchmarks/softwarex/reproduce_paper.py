#!/usr/bin/env python3
"""Master portable script to reproduce all SoftwareX verification suites, benchmarks, and figures.

Works on both local Windows workstations and multi-core Linux/WSL servers with zero hardcoded paths.

Example (local Windows workstation):
  python benchmarks/softwarex/reproduce_paper.py \
    --manifest analysis/matrix/s0/manifest.json \
    --swd-root F:/maxentallspecies/sdm_climate_pipeline/outputs/inputs/swd \
    --scratch F:/maxent_paper/scratch \
    --out-dir F:/maxent_paper \
    --parallelism 8 --parallelism-list 1,2,4,8

Example (128-core Linux/WSL server):
  python3 benchmarks/softwarex/reproduce_paper.py \
    --manifest /data/maxent/manifest.json \
    --swd-root /data/maxent/swd \
    --scratch /data/scratch/maxent_paper \
    --out-dir /data/results/maxent_paper \
    --parallelism 32 --parallelism-list 1,2,4,8,16,32,64,128 \
    --species-counts 1,4,16,64,184 --repeats 5
"""

from __future__ import annotations

import argparse
from pathlib import Path
import subprocess
import sys


ROOT = Path(__file__).resolve().parents[2]
BENCH = Path(__file__).resolve().parent


def run_step(label: str, cmd: list[str]) -> None:
    print(f"\n==================== {label} ====================", flush=True)
    print("CMD:", " ".join(str(x) for x in cmd), flush=True)
    subprocess.run([str(x) for x in cmd], cwd=str(ROOT), check=True)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, default=ROOT / "analysis/matrix/s0/manifest.json")
    parser.add_argument("--swd-root", type=Path, default=None)
    parser.add_argument("--scenario", default="future_2041_2060_INM_CM5_0_ssp245")
    parser.add_argument("--scratch", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--java", default=None)
    parser.add_argument("--rscript", default=None)
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--parallelism", type=int, default=8)
    parser.add_argument("--parallelism-list", default="1,2,4,8")
    parser.add_argument("--species-counts", default="1,4,16,64")
    parser.add_argument("--separate-max-n", type=int, default=16)
    parser.add_argument("--budgets", default="512,768,1536,3072")
    parser.add_argument("--fault-trials", type=int, default=30)
    parser.add_argument("--skip-build", action="store_true")
    parser.add_argument("--skip-r", action="store_true")
    parser.add_argument("--steps", default="verify,e1,e2,e3,e4,e5,e6,e9,figures",
                        help="Comma-separated subset of steps to run")
    args = parser.parse_args()

    selected = {s.strip().lower() for s in args.steps.split(",") if s.strip()}
    args.out_dir.mkdir(parents=True, exist_ok=True)
    args.scratch.mkdir(parents=True, exist_ok=True)

    py = sys.executable
    java_flag = ["--java", args.java] if args.java else []
    r_flag = ["--rscript", args.rscript] if args.rscript else []

    if not args.skip_build:
        run_step("Build Matrix & Engine JARs", [
            py, str(ROOT / "scripts/build.py"), "--output", str(ROOT / "build/matrix-release"),
            "--main-class", "density.backend.BackendCli", "--artifact", str(ROOT / "build/maxent-matrix.jar"),
        ])
        run_step("Build Engine JAR", [
            py, str(ROOT / "scripts/build.py"), "--output", str(ROOT / "build/audit-engine"),
            "--artifact", str(ROOT / "build/maxent-engine.jar"),
        ])

    if "verify" in selected:
        run_step("Seed Parity Verification", [
            py, str(ROOT / "scripts/verify_seed_parity.py"),
            "--turbo-jar", str(ROOT / "build/maxent-engine.jar"),
            "--scratch", str(args.scratch),
            "--json-out", str(args.out_dir / "seed_parity.json"),
        ] + java_flag)
        run_step("E7/E8 Independent Reference Equivalence & Fuzz Suite", [
            py, str(ROOT / "scripts/verify_reference_equivalence.py"),
            "--matrix-jar", str(ROOT / "build/maxent-matrix.jar"),
            "--engine-jar", str(ROOT / "build/maxent-engine.jar"),
            "--scratch", str(args.scratch),
            "--fuzz-models", "50",
            "--json-out", str(args.out_dir / "ref_equiv.json"),
        ] + java_flag)

    if "e1" in selected:
        cmd = [
            py, str(BENCH / "e1_cross_impl.py"),
            "--manifest", str(args.manifest),
            "--scenario", args.scenario,
            "--scratch", str(args.scratch),
            "--output", str(args.out_dir / "e1_cross_impl.json"),
            "--repeats", str(args.repeats),
            "--parallelism", str(args.parallelism),
        ] + java_flag + r_flag
        if args.swd_root:
            cmd += ["--swd-root", str(args.swd_root)]
        if args.skip_r:
            cmd.append("--skip-r")
        run_step("E1 Cross-Implementation & Cross-Model Comparison", cmd)

    for step_key in ("e2", "e3", "e4", "e5"):
        if step_key in selected:
            cmd = [
                py, str(BENCH / "e2_e5_bench.py"),
                "--only", step_key,
                "--manifest", str(args.manifest),
                "--scenario", args.scenario,
                "--scratch", str(args.scratch),
                "--output", str(args.out_dir / f"{step_key}.json"),
                "--repeats", str(args.repeats),
                "--parallelism", str(args.parallelism),
                "--parallelism-list", args.parallelism_list,
                "--species-counts", args.species_counts,
                "--separate-max-n", str(args.separate_max_n),
            ] + java_flag
            if args.swd_root:
                cmd += ["--swd-root", str(args.swd_root)]
            run_step(f"Benchmark {step_key.upper()}", cmd)

    for step_key in ("e6", "e9"):
        if step_key in selected:
            run_step(f"Benchmark {step_key.upper()}", [
                py, str(BENCH / "e6_e9_bench.py"),
                "--only", step_key,
                "--manifest", str(args.manifest),
                "--scenario", args.scenario,
                "--scratch", str(args.scratch),
                "--output", str(args.out_dir / f"{step_key}.json"),
                "--budgets", args.budgets,
                "--trials", str(args.fault_trials),
                "--parallelism", str(min(args.parallelism, 4)),
            ] + java_flag)

    if "figures" in selected and (BENCH / "generate_figures.py").is_file():
        run_step("Generate Publication Figures & Summary Tables", [
            py, str(BENCH / "generate_figures.py"),
            "--results-dir", str(args.out_dir),
            "--figures-dir", str(args.out_dir / "figures"),
        ])

    print("\nAll requested SoftwareX reproduction steps completed successfully.")


if __name__ == "__main__":
    main()
