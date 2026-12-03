#!/usr/bin/env python3
"""E6 (Global 43200x21600 Bounded-Memory Sweep) and E9 (30-Trial Crash-Recovery Fault Injection)."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import random
import shutil
import subprocess
import sys
import time

import numpy as np

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(Path(__file__).resolve().parent))

from common import (
    collect_environment,
    find_java,
    run_monitored,
    sha256_file,
    summarize,
    write_json,
)


def _create_global_fixture(work: Path, width: int = 43200, height: int = 21600) -> tuple[dict[str, str], Path]:
    """Build a synthetic 30 arc-sec global 2-layer Deflate GeoTIFF (933.12M cells) and model bundle."""
    import rasterio
    from rasterio.transform import from_origin
    from rasterio.windows import Window

    layers_dir = work / "global_layers"
    layers_dir.mkdir(parents=True, exist_ok=True)
    bio01 = layers_dir / "bio01.tif"
    bio12 = layers_dir / "bio12.tif"
    if not (bio01.is_file() and bio12.is_file()):
        print(f"[E6] Generating {width}x{height} ({width*height:,} cells) Deflate global GeoTIFFs...", flush=True)
        res_deg = 360.0 / width
        profile = dict(
            driver="GTiff", width=width, height=height, count=1, dtype="float32",
            nodata=-9999.0, crs="EPSG:4326", transform=from_origin(-180.0, 90.0, res_deg, res_deg),
            compress="deflate", predictor=3, tiled=False, blockysize=64,
        )
        # Deterministic banded spatial pattern with ~65% ocean NoData mask (realistic global land fraction)
        x_grad = np.linspace(-1.0, 1.0, width, dtype=np.float32)
        land_col = (np.sin(x_grad * 9.0) + 0.35 > 0.0)
        with rasterio.Env(GDAL_CACHEMAX=64 * 1024 * 1024), \
             rasterio.open(bio01, "w", **profile) as d1, \
             rasterio.open(bio12, "w", **profile) as d2:
            strip = 256
            for y0 in range(0, height, strip):
                rh = min(strip, height - y0)
                win = Window(0, y0, width, rh)
                lat = 90.0 - (np.arange(y0, y0 + rh, dtype=np.float32) + 0.5) * res_deg
                temp = (28.0 - 0.55 * np.abs(lat))[:, None] + 3.0 * np.cos(x_grad * 4.0)[None, :]
                prec = (2200.0 - 20.0 * np.abs(lat))[:, None] + 400.0 * np.sin(x_grad * 5.0)[None, :]
                land = (np.abs(lat)[:, None] < 65.0) & land_col[None, :]
                arr1 = np.where(land, temp, -9999.0).astype(np.float32)
                arr2 = np.where(land, np.maximum(prec, 50.0), -9999.0).astype(np.float32)
                d1.write(arr1, 1, window=win)
                d2.write(arr2, 1, window=win)

    lambdas = work / "global_model.lambdas"
    if not lambdas.is_file():
        lambdas.write_text(
            "bio01, 1.25, -10.0, 35.0\n"
            "bio12, 0.85, 50.0, 3000.0\n"
            "bio01^2, -0.70, 0.0, 1225.0\n"
            "'bio12, 0.45, 500.0, 3000.0\n"
            "linearPredictorNormalizer, 0.42\n"
            "densityNormalizer, 120.0\n"
            "numBackgroundPoints, 10000\n"
            "entropy, 6.2\n",
            encoding="utf-8",
        )
    return {"bio01": str(bio01), "bio12": str(bio12)}, lambdas


def run_e6_bounded_memory(
    java: str,
    matrix_jar: Path,
    budgets_mib: list[int],
    scratch: Path,
    parallelism: int,
) -> dict:
    work = scratch / "e6_global_memory"
    work.mkdir(parents=True, exist_ok=True)
    layers, lambdas = _create_global_fixture(work)

    bundle = work / "global_bundle"
    if not (bundle / "model.json").is_file():
        if bundle.exists():
            shutil.rmtree(bundle)
        imp = work / "import.json"
        write_json(imp, {
            "lambdas": str(lambdas),
            "outputDirectory": str(bundle),
            "defaults": {"outputformat": "cloglog", "doclamp": True},
        })
        subprocess.run([java, "-Xmx256m", "-jar", str(matrix_jar), "model-import", str(imp)],
                       check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)

    seals_dir = None
    rows = []
    ref_hashes = None
    for budget in budgets_mib:
        jdir = work / f"run_budget_{budget}"
        if jdir.exists():
            shutil.rmtree(jdir)
        req = {
            "schemaVersion": 1,
            "outputDirectory": str(jdir),
            "memoryBudgetMiB": budget,
            "parallelism": parallelism,
            "outputScale": "cloglog",
            "scenarios": [{"id": "global_30s", "layers": layers}],
            "models": [{"id": "global_sp", "package": str(bundle)}],
            "products": [
                {"id": "suitability", "kind": "continuous", "statistic": "mean", "codec": "deflate", "predictor": 3},
                {"id": "binary", "kind": "binary", "statistic": "mean", "codec": "deflate", "level": 6, "threshold": 0.4},
            ],
        }
        if seals_dir:
            req["sourceSealDirectory"] = seals_dir
        req_file = work / f"req_budget_{budget}.json"
        write_json(req_file, req)
        res = run_monitored([java, f"-Xmx{budget}m", "-jar", str(matrix_jar), "matrix-project", str(req_file)], interval=0.2)
        if res["returncode"] != 0:
            rows.append({
                "memory_budget_mib": budget,
                "status": "failed",
                "stderr_tail": res["stderr"][-400:],
            })
            print(f"[E6] budget={budget} MiB FAILED: {res['stderr'][-200:]}", flush=True)
            continue
        payload = json.loads(res["stdout"])["result"]
        if seals_dir is None:
            seals_dir = payload["sourceSealDirectory"]
        hashes = {a["productId"]: a["sha256"] for a in payload["artifacts"]}
        if ref_hashes is None:
            ref_hashes = hashes
        sc = payload["scenarios"][0]
        row = {
            "memory_budget_mib": budget,
            "status": "completed",
            "wall_seconds": res["wall_seconds"],
            "compute_write_seconds": round(sc["timings"]["computeAndWriteMillis"] / 1000.0, 3),
            "read_seconds": round(sc["timings"]["readMillis"] / 1000.0, 3),
            "peak_planned_mib": round(payload["peakPlannedBytes"] / (1024 ** 2), 2),
            "peak_rss_mib": res["resources"]["peak_rss_mib"],
            "peak_concurrent_rss_mib": res["resources"]["peak_concurrent_rss_mib"],
            "within_budget": res["resources"]["peak_concurrent_rss_mib"] <= budget,
            "decoded_native_blocks": sc["decodedNativeBlocks"],
            "throughput_mpixels_per_sec": round(933.12 / res["wall_seconds"], 2),
            "hashes_identical_to_first_budget": hashes == ref_hashes,
        }
        rows.append(row)
        print(
            f"[E6] 43200x21600 budget={budget} MiB: wall={row['wall_seconds']:.2f}s, "
            f"planned={row['peak_planned_mib']:.1f} MiB, actual_peak={row['peak_concurrent_rss_mib']:.1f} MiB, "
            f"hashes_eq={row['hashes_identical_to_first_budget']}",
            flush=True,
        )
        # Keep the seals from the first budget; clean output rasters for subsequent budgets to save space
        if budget != budgets_mib[0]:
            shutil.rmtree(jdir, ignore_errors=True)
        else:
            for a in payload["artifacts"]:
                Path(a["path"]).unlink(missing_ok=True)

    return {
        "grid_width": 43200,
        "grid_height": 21600,
        "total_cells": 43200 * 21600,
        "parallelism": parallelism,
        "budget_sweep": rows,
    }


# --- E9: 30-Trial Randomized Crash-Recovery Fault Injection & Checkpoint Overhead ---

def run_e9_fault_injection(
    java: str,
    matrix_jar: Path,
    manifest: dict,
    scenario_id: str,
    scratch: Path,
    trials: int,
    parallelism: int,
) -> dict:
    import rasterio
    from rasterio.transform import from_origin

    work = scratch / "e9_fault_injection"
    if work.exists():
        shutil.rmtree(work)
    work.mkdir(parents=True)

    # Create a deterministic 512x12288 4-layer GeoTIFF (48 output 256-row blocks -> 6 durable checkpoint commits!)
    h, w = 12288, 512
    rng = np.random.default_rng(9999)
    layer_dir = work / "layers"
    layer_dir.mkdir()
    layers = {}
    y_grad = np.linspace(0.0, 100.0, h, dtype=np.float32)[:, None]
    x_grad = np.linspace(-10.0, 10.0, w, dtype=np.float32)[None, :]
    for idx in range(4):
        name = f"bio0{idx + 1}"
        p = layer_dir / f"{name}.tif"
        arr = (0.7 * y_grad + (idx + 1) * x_grad + rng.uniform(-1.0, 1.0, size=(h, w)).astype(np.float32)).astype(np.float32)
        arr[0:64, 0:64] = -9999.0
        with rasterio.open(
            p, "w", driver="GTiff", width=w, height=h, count=1, dtype="float32", nodata=-9999.0,
            crs="EPSG:4326", transform=from_origin(0, 20, 0.01, 0.01),
            compress="deflate", tiled=False, blockysize=64,
        ) as dst:
            dst.write(arr, 1)
        layers[name] = str(p)

    # Create 2 distinct multi-feature models (fast enough for 30 randomized kill+resume trials across 48 blocks)
    models = []
    for m_idx in range(2):
        lf = work / f"sp{m_idx}.lambdas"
        lines = [
            f"bio01, {rng.uniform(-1, 1):.6f}, 0, 100",
            f"bio02, {rng.uniform(-1, 1):.6f}, 0, 100",
            f"bio03, {rng.uniform(-1, 1):.6f}, 0, 100",
            f"bio04, {rng.uniform(-1, 1):.6f}, 0, 100",
            f"bio01^2, {rng.uniform(-0.5, 0.5):.6f}, 0, 10000",
            f"bio01*bio02, {rng.uniform(-0.5, 0.5):.6f}, 0, 10000",
            f"'bio03, {rng.uniform(-1, 1):.6f}, 25, 100",
            f"`bio04, {rng.uniform(-1, 1):.6f}, 0, 75",
            "linearPredictorNormalizer, 0.1",
            "densityNormalizer, 50.0",
            "numBackgroundPoints, 5000",
            "entropy, 6.0",
        ]
        lf.write_text("\n".join(lines) + "\n", encoding="utf-8")
        bdir = work / f"bundle_{m_idx}"
        imp = work / f"imp_{m_idx}.json"
        write_json(imp, {"lambdas": str(lf), "outputDirectory": str(bdir), "defaults": {"outputformat": "cloglog", "doclamp": True}})
        subprocess.run([java, "-Xmx256m", "-jar", str(matrix_jar), "model-import", str(imp)],
                       check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        models.append({"id": f"sp{m_idx}", "package": str(bdir)})

    products = [
        {"id": "cont", "kind": "continuous", "statistic": "mean", "codec": "deflate", "predictor": 3},
        {"id": "bin", "kind": "binary", "statistic": "mean", "codec": "deflate", "level": 6, "threshold": 0.4},
    ]

    # 1. Measure clean uninterrupted baseline (3 repeats to get stable runtime & commit overhead)
    clean_walls, commit_ms_list = [], []
    baseline_hashes = None
    seals_dir = None
    total_blocks = 0
    for r in range(3):
        cdir = work / f"clean_r{r}"
        req = {
            "schemaVersion": 1, "outputDirectory": str(cdir), "memoryBudgetMiB": 256,
            "parallelism": parallelism, "outputScale": "cloglog",
            "scenarios": [{"id": "s0", "layers": layers}],
            "models": models,
            "products": products,
        }
        if seals_dir:
            req["sourceSealDirectory"] = seals_dir
        req_f = work / f"req_clean_{r}.json"
        write_json(req_f, req)
        res = run_monitored([java, "-Xmx256m", "-jar", str(matrix_jar), "matrix-project", str(req_f)])
        if res["returncode"] != 0:
            raise RuntimeError(f"Clean baseline failed: {res['stderr']}")
        payload = json.loads(res["stdout"])["result"]
        if seals_dir is None:
            seals_dir = payload["sourceSealDirectory"]
        clean_walls.append(res["wall_seconds"])
        sc = payload["scenarios"][0]
        commit_ms_list.append(sc["timings"]["commitMillis"])
        total_blocks = sc["computedBlocks"]
        hashes = {(a["modelId"], a["productId"]): a["sha256"] for a in payload["artifacts"]}
        if baseline_hashes is None:
            baseline_hashes = hashes
        else:
            assert hashes == baseline_hashes, "Baseline non-deterministic!"
        if r > 0:
            shutil.rmtree(cdir, ignore_errors=True)

    med_clean = summarize(clean_walls)["median"]
    med_commit_s = summarize(commit_ms_list)["median"] / 1000.0
    print(f"[E9] Clean baseline: median={med_clean:.2f}s, commit_fsync={med_commit_s:.3f}s ({100*med_commit_s/med_clean:.2f}%), blocks={total_blocks}", flush=True)

    # 2. Run N randomized hard-kill trials (SIGKILL / TerminateProcess) + resume
    py_rng = random.Random(20261126)
    trial_records = []
    exact_matches = 0
    reused_gt_zero = 0
    for t in range(trials):
        tdir = work / f"trial_{t:02d}"
        req = {
            "schemaVersion": 1, "outputDirectory": str(tdir), "memoryBudgetMiB": 256,
            "parallelism": parallelism, "outputScale": "cloglog",
            "sourceSealDirectory": seals_dir,
            "scenarios": [{"id": "s0", "layers": layers}],
            "models": models,
            "products": products,
        }
        req_f = work / f"req_trial_{t:02d}.json"
        write_json(req_f, req)
        # Uniformly distribute kill delay across [0.15, 0.90] of clean wall time
        delay = py_rng.uniform(0.15 * med_clean, 0.90 * med_clean)

        proc = subprocess.Popen(
            [java, "-Xmx256m", "-jar", str(matrix_jar), "matrix-project", str(req_f)],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        time.sleep(delay)
        killed = False
        if proc.poll() is None:
            # Force-kill process tree (BackendCli launches a worker JVM, so kill full tree!)
            if os.name == "nt":
                subprocess.run(["taskkill", "/F", "/T", "/PID", str(proc.pid)],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            else:
                import signal
                try:
                    os.kill(proc.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
            proc.wait(timeout=15)
            killed = True

        # Wait briefly for OS handle release, then invoke resume
        time.sleep(0.1)
        t_res = time.perf_counter()
        res = subprocess.run(
            [java, "-Xmx256m", "-jar", str(matrix_jar), "resume", str(tdir)],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
        )
        resume_s = round(time.perf_counter() - t_res, 3)
        if res.returncode != 0:
            trial_records.append({
                "trial": t + 1, "kill_delay_s": round(delay, 3), "killed_midrun": killed,
                "resume_ok": False, "error": res.stderr[-300:],
            })
            print(f"[E9] trial {t+1}/{trials} FAILED resume: {res.stderr[-200:]}", flush=True)
            continue
        payload = json.loads(res.stdout)["result"]
        hashes = {(a["modelId"], a["productId"]): a["sha256"] for a in payload["artifacts"]}
        exact = (hashes == baseline_hashes)
        reused = int(payload["reusedBlocks"])
        computed = int(payload["computedBlocks"])
        if exact:
            exact_matches += 1
        if reused > 0:
            reused_gt_zero += 1
        trial_records.append({
            "trial": t + 1,
            "kill_delay_s": round(delay, 3),
            "killed_midrun": killed,
            "reused_blocks": reused,
            "computed_blocks": computed,
            "resume_seconds": resume_s,
            "sha256_exact_match": exact,
        })
        print(
            f"[E9] trial {t+1:02d}/{trials}: delay={delay:.2f}s killed={killed} "
            f"reused={reused}/{total_blocks} computed={computed} resume={resume_s:.2f}s exact={exact}",
            flush=True,
        )
        shutil.rmtree(tdir, ignore_errors=True)

    return {
        "grid": f"{w}x{h}",
        "models": len(models),
        "products_per_model": len(products),
        "total_blocks": total_blocks,
        "clean_wall_seconds": summarize(clean_walls),
        "checkpoint_commit_seconds": summarize([c / 1000.0 for c in commit_ms_list]),
        "checkpoint_overhead_pct": round(100.0 * med_commit_s / med_clean, 2),
        "trials_total": trials,
        "trials_exact_sha256_match": exact_matches,
        "trials_with_checkpoint_reuse": reused_gt_zero,
        "passed": exact_matches == trials,
        "trials": trial_records,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, default=ROOT / "analysis/matrix/s0/manifest.json")
    parser.add_argument("--scenario", default="future_2041_2060_INM_CM5_0_ssp245")
    parser.add_argument("--matrix-jar", type=Path, default=ROOT / "build/maxent-matrix.jar")
    parser.add_argument("--java", default=None)
    parser.add_argument("--scratch", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--budgets", default="512,768,1536,3072")
    parser.add_argument("--trials", type=int, default=30)
    parser.add_argument("--parallelism", type=int, default=4)
    parser.add_argument("--only", choices=("all", "e6", "e9"), default="all")
    args = parser.parse_args()

    java = find_java(args.java)
    manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
    budgets = [int(x) for x in args.budgets.split(",") if x.strip()]

    report = {
        "experiment": f"E6_E9_{args.only}",
        "environment": collect_environment(java, None, {"matrix_jar": args.matrix_jar}),
    }
    if args.only in ("all", "e6"):
        report["e6_bounded_memory"] = run_e6_bounded_memory(
            java, args.matrix_jar.resolve(strict=True), budgets, args.scratch, args.parallelism,
        )
    if args.only in ("all", "e9"):
        report["e9_fault_injection"] = run_e9_fault_injection(
            java, args.matrix_jar.resolve(strict=True), manifest, args.scenario,
            args.scratch, args.trials, args.parallelism,
        )
    write_json(args.output, report)
    print(f"Saved E6/E9 report to {args.output}")


if __name__ == "__main__":
    main()
