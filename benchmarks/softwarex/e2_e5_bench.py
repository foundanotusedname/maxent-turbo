#!/usr/bin/env python3
"""E2 (Ablation Ladder), E3 (Species Scaling), E4 (Strong Scaling + Stage Breakdown), and E5 (Model Complexity).

Portable across Windows and Linux (including 128-core WSL/HPC servers) via CLI parameters.
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import shutil
import subprocess
import sys
import time

import numpy as np

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts" / "matrix"))
sys.path.insert(0, str(Path(__file__).resolve().parent))

from common import (
    collect_environment,
    find_java,
    run_monitored,
    sha256_file,
    stage_model_archive,
    summarize,
    write_json,
)


def _find_swd_file(directory: Path, preferred: tuple[str, ...]) -> Path | None:
    for name in preferred:
        cand = directory / name
        if cand.is_file():
            return cand
    for cand in sorted(directory.iterdir()):
        if cand.is_file() and not cand.name.endswith(".json"):
            return cand
    return None


def _run_matrix_job(
    java: str,
    matrix_jar: Path,
    request: dict,
    req_path: Path,
    heap_mib: int = 768,
) -> tuple[dict, dict]:
    write_json(req_path, request)
    res = run_monitored([java, f"-Xmx{heap_mib}m", "-jar", str(matrix_jar), "matrix-project", str(req_path)])
    if res["returncode"] != 0:
        raise RuntimeError(f"matrix-project failed ({res['returncode']}): {res['stderr']}\n{res['stdout']}")
    payload = json.loads(res["stdout"])["result"]
    return res, payload


# --- E2: Stepwise Optimization Ablation Ladder ---

def run_e2_ablation(
    java: str,
    orig_jar: Path,
    round1_jar: Path,
    backend_jar: Path,
    matrix_jar: Path,
    manifest: dict,
    species_id: str,
    scenario_id: str,
    scratch: Path,
    repeats: int,
    parallelism: int,
) -> dict:
    import rasterio
    from mxe import source_to_mxe

    scenario = next(s for s in manifest["scenarios"] if s["id"] == scenario_id)
    layers = {k: (v["path"] if isinstance(v, dict) else v) for k, v in scenario["layers"].items()}
    model = next(m for m in manifest["models"] if m["id"] == species_id)
    member0 = model["members"][0]
    lambdas_path = member0["weights"]["path"] if isinstance(member0["weights"], dict) else member0["weights"]

    work = scratch / "e2_ablation"
    work.mkdir(parents=True, exist_ok=True)
    staged_root = scratch / "staged_models"
    archive_dir = stage_model_archive(java, matrix_jar, Path(model["directory"]), species_id, staged_root / species_id, False)

    # Reuse E1-A MXE inputs if already built, else build once in work/mxe_inputs
    mxe_dir = scratch / "e1a_projection" / "mxe_inputs"
    if not (mxe_dir.is_dir() and all((mxe_dir / f"{k}.mxe").is_file() for k in layers)):
        mxe_dir = work / "mxe_inputs"
        mxe_dir.mkdir(exist_ok=True)
        with rasterio.open(next(iter(layers.values()))) as ds:
            geom = {
                "width": ds.width,
                "height": ds.height,
                "transform": list(ds.transform)[:6],
                "epsg": ds.crs.to_epsg() or 4326,
                "pixelReference": ds.tags().get("AREA_OR_POINT", "Area"),
            }
        for k, v in layers.items():
            target = mxe_dir / f"{k}.mxe"
            if not target.is_file():
                source_to_mxe(Path(v), target, geom)

    steps = []

    def measure_project_cli(label: str, jar: Path, ext: str, reps: int) -> dict:
        walls, peaks = [], []
        last_sha = None
        for r in range(reps):
            out_file = work / f"{label}_r{r}.{ext}"
            if out_file.exists():
                out_file.unlink()
            res = run_monitored([
                java, "-Djava.awt.headless=true", "-Xmx1g", "-cp", str(jar),
                "density.Project", lambdas_path, str(mxe_dir), str(out_file),
                "visible=false", "writeclampgrid=false", "outputformat=cloglog", "doclamp=true",
            ])
            if res["returncode"] != 0:
                raise RuntimeError(f"{label} failed: {res['stderr']}")
            walls.append(res["wall_seconds"])
            peaks.append(res["resources"]["peak_rss_mib"])
            if r == 0:
                last_sha = sha256_file(out_file)
            out_file.unlink(missing_ok=True)
            print(f"[E2] {label} rep={r+1}/{reps}: wall={walls[-1]:.2f}s, peak={peaks[-1]:.1f} MiB", flush=True)
        return {
            "stage": label,
            "output_format": ext,
            "wall_seconds": summarize(walls),
            "peak_rss_mib": summarize(peaks),
            "output_sha256": last_sha,
        }

    # Step 0: Official MaxEnt 3.4.4 (MXE->ASC and MXE->MXE)
    steps.append(measure_project_cli("0a_official_344_mxe_to_asc", orig_jar, "asc", min(repeats, 2)))
    steps.append(measure_project_cli("0b_official_344_mxe_to_mxe", orig_jar, "mxe", min(repeats, 2)))

    # Step 1: Round 1 (buffered I/O + single-eval + hoisted params)
    if round1_jar.is_file():
        steps.append(measure_project_cli("1a_round1_mxe_to_asc", round1_jar, "asc", repeats))
        steps.append(measure_project_cli("1b_round1_mxe_to_mxe", round1_jar, "mxe", repeats))

    # Step 2: Backend (MXE buffer + ExactScientificFormatter + shared prepared input mask)
    if backend_jar.is_file():
        steps.append(measure_project_cli("2a_backend_exact_asc", backend_jar, "asc", repeats))
        # Also measure PreparedInputs shared-mask projection -> ASC
        prep_dir = work / "prepared_mxe"
        if not (prep_dir / "inputs.json").is_file():
            if prep_dir.exists():
                shutil.rmtree(prep_dir)
            prep_req = work / "prep_req.json"
            write_json(prep_req, {
                "schemaVersion": 1,
                "outputDirectory": str(prep_dir),
                "layers": {k: str(mxe_dir / f"{k}.mxe") for k in layers},
            })
            t_prep = time.perf_counter()
            subprocess.run([java, "-Xmx512m", "-jar", str(backend_jar), "inputs-prepare", str(prep_req)],
                           check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
            prep_seconds = round(time.perf_counter() - t_prep, 3)
        else:
            prep_seconds = None
        walls, peaks = [], []
        last_sha = None
        for r in range(repeats):
            out_asc = work / f"2b_prepared_asc_r{r}.asc"
            if out_asc.exists():
                out_asc.unlink()
            res = run_monitored([
                java, "-Djava.awt.headless=true", "-Xmx1g", "-cp", str(backend_jar),
                "density.PreparedInputs", "project", lambdas_path, str(prep_dir), str(out_asc),
                "metadata", "visible=false", "writeclampgrid=false", "outputformat=cloglog", "doclamp=true",
            ])
            if res["returncode"] != 0:
                raise RuntimeError(f"PreparedInputs failed: {res['stderr']}")
            walls.append(res["wall_seconds"])
            peaks.append(res["resources"]["peak_rss_mib"])
            if r == 0:
                last_sha = sha256_file(out_asc)
            out_asc.unlink(missing_ok=True)
            print(f"[E2] 2b_shared_mask_exact_asc rep={r+1}/{repeats}: wall={walls[-1]:.2f}s, peak={peaks[-1]:.1f} MiB", flush=True)
        steps.append({
            "stage": "2b_shared_mask_exact_asc",
            "output_format": "asc",
            "prepare_once_seconds": prep_seconds,
            "wall_seconds": summarize(walls),
            "peak_rss_mib": summarize(peaks),
            "output_sha256": last_sha,
        })

    # Step 3-5: Matrix GeoTIFF engine (single member rep-0, direct GeoTIFF -> GeoTIFF)
    seals_dir = None
    for label, p, products in (
        ("3_matrix_geotiff_p1_f32", 1, [{"id": "m0", "kind": "continuous", "statistic": "member", "member": "rep-0", "codec": "deflate", "predictor": 3}]),
        (f"4_matrix_geotiff_p{parallelism}_f32", parallelism, [{"id": "m0", "kind": "continuous", "statistic": "member", "member": "rep-0", "codec": "deflate", "predictor": 3}]),
        (f"5_matrix_geotiff_p{parallelism}_binary_u8", parallelism, [{"id": "b0", "kind": "binary", "statistic": "member", "member": "rep-0", "codec": "deflate", "level": 6, "threshold": 0.4}]),
    ):
        walls, peaks, comp_s = [], [], []
        for r in range(repeats):
            jdir = work / f"{label}_r{r}"
            if jdir.exists():
                shutil.rmtree(jdir)
            req = {
                "schemaVersion": 1,
                "outputDirectory": str(jdir),
                "memoryBudgetMiB": 768,
                "parallelism": p,
                "outputScale": "cloglog",
                "scenarios": [{"id": scenario_id, "layers": layers}],
                "models": [{"id": species_id, "package": str(archive_dir), "members": ["rep-0"]}],
                "products": products,
            }
            if seals_dir and r > 0:
                req["sourceSealDirectory"] = seals_dir
            res, payload = _run_matrix_job(java, matrix_jar, req, work / f"req_{label}_r{r}.json")
            if seals_dir is None:
                seals_dir = payload["sourceSealDirectory"]
            walls.append(res["wall_seconds"])
            peaks.append(res["resources"]["peak_rss_mib"])
            comp_s.append(payload["timings"]["computeAndWriteMillis"] / 1000.0)
            print(f"[E2] {label} rep={r+1}/{repeats}: wall={walls[-1]:.2f}s, compute={comp_s[-1]:.2f}s, peak={peaks[-1]:.1f} MiB", flush=True)
            if r > 0:
                shutil.rmtree(jdir, ignore_errors=True)
        steps.append({
            "stage": label,
            "output_format": "geotiff",
            "parallelism": p,
            "wall_seconds": summarize(walls),
            "compute_write_seconds": summarize(comp_s),
            "peak_rss_mib": summarize(peaks),
        })

    # Verify all ASC steps produced identical SHA-256 to official 3.4.4 ASC
    asc_ref = steps[0]["output_sha256"]
    mxe_ref = steps[1]["output_sha256"]
    return {
        "species": species_id,
        "member": "rep-0",
        "scenario": scenario_id,
        "all_asc_stages_sha256_identical": all(s["output_sha256"] == asc_ref for s in steps if s.get("output_format") == "asc"),
        "all_mxe_stages_sha256_identical": all(s["output_sha256"] == mxe_ref for s in steps if s.get("output_format") == "mxe"),
        "steps": steps,
    }


# --- E3: Species-Count Scaling (Shared Grouped vs Independent Separate) ---

def run_e3_species_scaling(
    java: str,
    matrix_jar: Path,
    manifest: dict,
    scenario_id: str,
    counts: list[int],
    scratch: Path,
    repeats: int,
    parallelism: int,
    separate_max_n: int = 16,
) -> dict:
    scenario = next(s for s in manifest["scenarios"] if s["id"] == scenario_id)
    layers = {k: (v["path"] if isinstance(v, dict) else v) for k, v in scenario["layers"].items()}
    models = manifest["models"]
    max_n = max(counts)
    staged_root = scratch / "staged_models"
    work = scratch / "e3_species_scaling"
    work.mkdir(parents=True, exist_ok=True)

    print(f"[E3] Staging {max_n} real model archives...", flush=True)
    staged_entries = []
    for m in models[:max_n]:
        adir = stage_model_archive(java, matrix_jar, Path(m["directory"]), m["id"], staged_root / m["id"], False)
        staged_entries.append({"id": m["id"], "package": str(adir)})

    # Establish reusable source seals once so warm scaling compares pure projection + shared decompression
    seed_dir = work / "seal_warmup"
    if seed_dir.exists():
        shutil.rmtree(seed_dir)
    _, warm_payload = _run_matrix_job(
        java, matrix_jar,
        {
            "schemaVersion": 1, "outputDirectory": str(seed_dir), "memoryBudgetMiB": 768,
            "parallelism": parallelism, "outputScale": "cloglog",
            "scenarios": [{"id": scenario_id, "layers": layers}],
            "models": staged_entries[:1],
            "products": [{"id": "binary_p10", "kind": "binary", "statistic": "mean", "codec": "deflate", "level": 6, "threshold": "p10"}],
        },
        work / "req_seal_warmup.json",
    )
    seals_dir = warm_payload["sourceSealDirectory"]

    products = [
        {"id": "mean", "kind": "continuous", "statistic": "mean", "codec": "deflate", "predictor": 3},
        {"id": "binary_p10", "kind": "binary", "statistic": "mean", "codec": "deflate", "level": 6, "threshold": "p10"},
    ]

    results = []
    for n in counts:
        subset = staged_entries[:n]
        reps_here = repeats if n <= 16 else max(1, min(repeats, 2))
        # Grouped (shared-input)
        g_walls, g_peaks, g_read_ms, g_comp_ms, g_bytes, g_blocks = [], [], [], [], [], []
        for r in range(reps_here):
            jdir = work / f"grouped_n{n}_r{r}"
            if jdir.exists():
                shutil.rmtree(jdir)
            req = {
                "schemaVersion": 1, "outputDirectory": str(jdir), "memoryBudgetMiB": 768,
                "parallelism": parallelism, "outputScale": "cloglog",
                "sourceSealDirectory": seals_dir,
                "scenarios": [{"id": scenario_id, "layers": layers}],
                "models": subset,
                "products": products,
            }
            res, payload = _run_matrix_job(java, matrix_jar, req, work / f"req_g_n{n}_r{r}.json")
            sc = payload["scenarios"][0]
            g_walls.append(res["wall_seconds"])
            g_peaks.append(res["resources"]["peak_rss_mib"])
            g_read_ms.append(sc["timings"]["readMillis"] / 1000.0)
            g_comp_ms.append(sc["timings"]["computeAndWriteMillis"] / 1000.0)
            g_bytes.append(sc["compressedBytesRead"])
            g_blocks.append(sc["decodedNativeBlocks"])
            print(f"[E3] grouped N={n} rep={r+1}/{reps_here}: wall={g_walls[-1]:.2f}s, read={g_read_ms[-1]:.2f}s, decoded={g_blocks[-1]}, peak={g_peaks[-1]:.1f} MiB", flush=True)
            shutil.rmtree(jdir, ignore_errors=True)

        entry = {
            "species_count": n,
            "member_models": n * 3,
            "grouped": {
                "wall_seconds": summarize(g_walls),
                "read_seconds": summarize(g_read_ms),
                "compute_write_seconds": summarize(g_comp_ms),
                "peak_rss_mib": summarize(g_peaks),
                "compressed_bytes_read": int(g_bytes[0]),
                "decoded_native_blocks": int(g_blocks[0]),
            },
        }

        # Separate (N independent 1-species jobs)
        if n <= separate_max_n:
            s_reps = min(reps_here, 3 if n <= 4 else 1)
            s_walls, s_peaks, s_read_ms, s_bytes, s_blocks = [], [], [], [], []
            for r in range(s_reps):
                t0 = time.perf_counter()
                peak_max = 0.0
                r_ms = 0.0
                cbytes = 0
                dblocks = 0
                for idx, mod in enumerate(subset):
                    jdir = work / f"sep_n{n}_r{r}_m{idx}"
                    if jdir.exists():
                        shutil.rmtree(jdir)
                    req = {
                        "schemaVersion": 1, "outputDirectory": str(jdir), "memoryBudgetMiB": 768,
                        "parallelism": parallelism, "outputScale": "cloglog",
                        "sourceSealDirectory": seals_dir,
                        "scenarios": [{"id": scenario_id, "layers": layers}],
                        "models": [mod],
                        "products": products,
                    }
                    res, payload = _run_matrix_job(java, matrix_jar, req, work / f"req_s_n{n}_r{r}_m{idx}.json")
                    sc = payload["scenarios"][0]
                    peak_max = max(peak_max, res["resources"]["peak_rss_mib"])
                    r_ms += sc["timings"]["readMillis"] / 1000.0
                    cbytes += sc["compressedBytesRead"]
                    dblocks += sc["decodedNativeBlocks"]
                    shutil.rmtree(jdir, ignore_errors=True)
                s_walls.append(round(time.perf_counter() - t0, 4))
                s_peaks.append(peak_max)
                s_read_ms.append(round(r_ms, 3))
                s_bytes.append(cbytes)
                s_blocks.append(dblocks)
                print(f"[E3] separate N={n} rep={r+1}/{s_reps}: wall={s_walls[-1]:.2f}s, read={s_read_ms[-1]:.2f}s, decoded={s_blocks[-1]}", flush=True)
            entry["separate"] = {
                "wall_seconds": summarize(s_walls),
                "read_seconds": summarize(s_read_ms),
                "peak_rss_mib": summarize(s_peaks),
                "compressed_bytes_read": int(s_bytes[0]),
                "decoded_native_blocks": int(s_blocks[0]),
            }
            entry["shared_io_reduction_pct"] = round(100.0 * (1.0 - entry["grouped"]["compressed_bytes_read"] / entry["separate"]["compressed_bytes_read"]), 2)
            entry["grouped_speedup_vs_separate"] = round(entry["separate"]["wall_seconds"]["median"] / entry["grouped"]["wall_seconds"]["median"], 3)

        results.append(entry)

    return {"scenario": scenario_id, "parallelism": parallelism, "scaling": results}


# --- E4: Strong Parallel Scaling + Stage-Time Breakdown ---

def run_e4_strong_scaling(
    java: str,
    matrix_jar: Path,
    manifest: dict,
    scenario_id: str,
    parallelism_list: list[int],
    scratch: Path,
    repeats: int,
    workload_species: list[int] = [1, 16],
) -> dict:
    scenario = next(s for s in manifest["scenarios"] if s["id"] == scenario_id)
    layers = {k: (v["path"] if isinstance(v, dict) else v) for k, v in scenario["layers"].items()}
    models = manifest["models"]
    staged_root = scratch / "staged_models"
    work = scratch / "e4_strong_scaling"
    work.mkdir(parents=True, exist_ok=True)

    max_sp = max(workload_species)
    staged_entries = [
        {"id": m["id"], "package": str(stage_model_archive(java, matrix_jar, Path(m["directory"]), m["id"], staged_root / m["id"], False))}
        for m in models[:max_sp]
    ]

    # Reuse seals from E3 if present, else create
    seals_dir = None
    e3_seals = scratch / "e3_species_scaling" / "seal_warmup" / ".matrix" / "sources"
    if e3_seals.is_dir():
        seals_dir = str(e3_seals)

    workloads = {}
    for n_sp in workload_species:
        subset = staged_entries[:n_sp]
        rows = []
        base_wall = None
        for p in parallelism_list:
            walls, peaks, cpus = [], [], []
            stage_prep, stage_read, stage_comp, stage_commit, stage_ver = [], [], [], [], []
            reps_here = repeats if n_sp <= 4 else max(2, min(repeats, 3))
            for r in range(reps_here):
                jdir = work / f"w{n_sp}_p{p}_r{r}"
                if jdir.exists():
                    shutil.rmtree(jdir)
                req = {
                    "schemaVersion": 1, "outputDirectory": str(jdir), "memoryBudgetMiB": 768 if p <= 8 else 1536,
                    "parallelism": p, "outputScale": "cloglog",
                    "scenarios": [{"id": scenario_id, "layers": layers}],
                    "models": subset,
                    "products": [
                        {"id": "mean", "kind": "continuous", "statistic": "mean", "codec": "deflate", "predictor": 3},
                        {"id": "binary_p10", "kind": "binary", "statistic": "mean", "codec": "deflate", "level": 6, "threshold": "p10"},
                    ],
                }
                if seals_dir:
                    req["sourceSealDirectory"] = seals_dir
                res, payload = _run_matrix_job(java, matrix_jar, req, work / f"req_w{n_sp}_p{p}_r{r}.json", heap_mib=req["memoryBudgetMiB"])
                if seals_dir is None:
                    persisted = work / "shared_seals"
                    shutil.copytree(payload["sourceSealDirectory"], persisted, dirs_exist_ok=True)
                    seals_dir = str(persisted)
                sc_t = payload["scenarios"][0]["timings"]
                walls.append(res["wall_seconds"])
                peaks.append(res["resources"]["peak_rss_mib"])
                cpus.append(res["resources"]["cpu_seconds"])
                stage_prep.append(sc_t["prepareMillis"] / 1000.0)
                stage_read.append(sc_t["readMillis"] / 1000.0)
                stage_comp.append(sc_t["computeAndWriteMillis"] / 1000.0)
                stage_commit.append(sc_t["commitMillis"] / 1000.0)
                stage_ver.append(sc_t["artifactVerificationMillis"] / 1000.0)
                print(f"[E4] N={n_sp} p={p} rep={r+1}/{reps_here}: wall={walls[-1]:.2f}s, read={stage_read[-1]:.2f}s, comp+wr={stage_comp[-1]:.2f}s, commit={stage_commit[-1]:.2f}s, cpu={cpus[-1]:.1f}s", flush=True)
                shutil.rmtree(jdir, ignore_errors=True)
            med_wall = summarize(walls)["median"]
            if base_wall is None:
                base_wall = med_wall
            speedup = base_wall / med_wall
            med_cpu = summarize(cpus)["median"]
            rows.append({
                "parallelism": p,
                "wall_seconds": summarize(walls),
                "speedup_vs_p1": round(speedup, 3),
                "parallel_efficiency": round(speedup / p, 3),
                "cpu_seconds": summarize(cpus),
                "effective_cores": round(med_cpu / med_wall, 2),
                "peak_rss_mib": summarize(peaks),
                "stage_median_seconds": {
                    "prepare": round(summarize(stage_prep)["median"], 3),
                    "read_decompress": round(summarize(stage_read)["median"], 3),
                    "compute_and_write": round(summarize(stage_comp)["median"], 3),
                    "commit_fsync": round(summarize(stage_commit)["median"], 3),
                    "artifact_verify": round(summarize(stage_ver)["median"], 3),
                },
            })
        workloads[f"{n_sp}_species"] = rows
    return {"scenario": scenario_id, "workloads": workloads}


# --- E5: Model Feature Complexity Sensitivity ---

def run_e5_complexity(
    java: str,
    matrix_jar: Path,
    manifest: dict,
    swd_root: Path | None,
    scenario_id: str,
    scratch: Path,
    repeats: int,
    parallelism: int,
) -> dict:
    scenario = next(s for s in manifest["scenarios"] if s["id"] == scenario_id)
    layers = {k: (v["path"] if isinstance(v, dict) else v) for k, v in scenario["layers"].items()}
    work = scratch / "e5_complexity"
    work.mkdir(parents=True, exist_ok=True)

    seals_dir = None
    e3_seals = scratch / "e3_species_scaling" / "seal_warmup" / ".matrix" / "sources"
    if e3_seals.is_dir():
        seals_dir = str(e3_seals)

    # Train controlled L / LQ / LQH / LQHPT models on real SWD species Shorea_guiso_Blanco_Blume (rich occurrences)
    test_models = []
    if swd_root and (swd_root / "background").is_dir():
        bg_file = _find_swd_file(swd_root / "background", ("absence", "background.csv"))
        # Pick species with highest presence count so LQHPT generates 100+ features
        best_sp, best_sz = None, -1
        for cand_sp in ("Shorea_guiso_Blanco_Blume", "Dipterocarpus_grandiflorus_Blanco_Blanco", "Anisoptera_costata_Korth"):
            pfile = _find_swd_file(swd_root / cand_sp, ("presence", f"{cand_sp}.csv")) if (swd_root / cand_sp).is_dir() else None
            if pfile and pfile.stat().st_size > best_sz:
                best_sp, best_sz = cand_sp, pfile.stat().st_size
        sp_file = _find_swd_file(swd_root / best_sp, ("presence", f"{best_sp}.csv"))
        configs = [
            ("L_beta2.0", {"autofeature": False, "linear": True, "quadratic": False, "product": False, "hinge": False, "threshold": False, "betamultiplier": 2.0}),
            ("LQ_beta1.0", {"autofeature": False, "linear": True, "quadratic": True, "product": False, "hinge": False, "threshold": False, "betamultiplier": 1.0}),
            ("LQH_beta1.0", {"autofeature": False, "linear": True, "quadratic": True, "product": False, "hinge": True, "threshold": False, "betamultiplier": 1.0}),
            ("LQH_beta0.25", {"autofeature": False, "linear": True, "quadratic": True, "product": False, "hinge": True, "threshold": False, "betamultiplier": 0.25}),
            ("LQHPT_beta0.1", {"autofeature": False, "linear": True, "quadratic": True, "product": True, "hinge": True, "threshold": True, "betamultiplier": 0.1}),
        ]
        for label, opts in configs:
            t_out = work / f"train_{label}"
            if not (t_out / "models" / best_sp / "model.json").is_file():
                if t_out.exists():
                    shutil.rmtree(t_out)
                req_t = work / f"req_train_{label}.json"
                full_opts = {"randomseed": False, "threads": 1, "pictures": False, "plots": False, "maximumiterations": 500, **opts}
                write_json(req_t, {
                    "samples": str(sp_file),
                    "environment": str(bg_file),
                    "outputDirectory": str(t_out),
                    "options": full_opts,
                })
                res = subprocess.run([java, "-Xmx512m", "-jar", str(matrix_jar), "train-archive", str(req_t)],
                                     stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, check=True)
                payload = json.loads(res.stdout)["result"]
                adir = Path(payload["models"][0]["directory"])
            else:
                adir = t_out / "models" / best_sp
            lam_file = next(adir.rglob("*.lambdas"))
            nz = sum(1 for ln in lam_file.read_text(encoding="utf-8").splitlines()
                     if len(ln.split(",")) == 4 and float(ln.split(",")[1]) != 0.0)
            tot = sum(1 for ln in lam_file.read_text(encoding="utf-8").splitlines() if len(ln.split(",")) == 4)
            test_models.append({"label": label, "species": best_sp, "archive": str(adir), "non_zero_features": nz, "total_features": tot})
            print(f"[E5] Trained {label} ({best_sp}): {nz} non-zero / {tot} total features", flush=True)

    rows = []
    for tm in test_models:
        entry = {**tm, "results": {}}
        for p in sorted({1, parallelism}):
            walls, comp_s, read_s, peaks = [], [], [], []
            for r in range(repeats):
                jdir = work / f"proj_{tm['label']}_p{p}_r{r}"
                if jdir.exists():
                    shutil.rmtree(jdir)
                req = {
                    "schemaVersion": 1, "outputDirectory": str(jdir), "memoryBudgetMiB": 768,
                    "parallelism": p, "outputScale": "cloglog",
                    "scenarios": [{"id": scenario_id, "layers": layers}],
                    "models": [{"id": tm["label"], "package": tm["archive"]}],
                    "products": [{"id": "cont", "kind": "continuous", "statistic": "mean", "codec": "deflate", "predictor": 3}],
                }
                if seals_dir:
                    req["sourceSealDirectory"] = seals_dir
                res, payload = _run_matrix_job(java, matrix_jar, req, work / f"req_{tm['label']}_p{p}_r{r}.json")
                if seals_dir is None:
                    persisted = work / "shared_seals"
                    shutil.copytree(payload["sourceSealDirectory"], persisted, dirs_exist_ok=True)
                    seals_dir = str(persisted)
                sc_t = payload["scenarios"][0]["timings"]
                walls.append(res["wall_seconds"])
                comp_s.append(sc_t["computeAndWriteMillis"] / 1000.0)
                read_s.append(sc_t["readMillis"] / 1000.0)
                peaks.append(res["resources"]["peak_rss_mib"])
                print(f"[E5] {tm['label']} (nz={tm['non_zero_features']}) p={p} rep={r+1}/{repeats}: wall={walls[-1]:.2f}s, comp+wr={comp_s[-1]:.2f}s", flush=True)
                shutil.rmtree(jdir, ignore_errors=True)
            med_w = summarize(walls)["median"]
            entry["results"][f"p{p}"] = {
                "wall_seconds": summarize(walls),
                "compute_write_seconds": summarize(comp_s),
                "read_seconds": summarize(read_s),
                "peak_rss_mib": summarize(peaks),
                "throughput_mpixels_per_sec": round(70.56 / med_w, 3),
            }
        rows.append(entry)

    return {"scenario": scenario_id, "models": rows}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, default=ROOT / "analysis/matrix/s0/manifest.json")
    parser.add_argument("--swd-root", type=Path, default=None)
    parser.add_argument("--scenario", default="future_2041_2060_INM_CM5_0_ssp245")
    parser.add_argument("--e2-species", default="Anisoptera_costata_Korth")
    parser.add_argument("--orig-jar", type=Path, default=ROOT / "distribution/maxent/maxent.jar")
    parser.add_argument("--round1-jar", type=Path, default=ROOT / "build/maxent-round1.jar")
    parser.add_argument("--backend-jar", type=Path, default=ROOT / "build/maxent-backend.jar")
    parser.add_argument("--matrix-jar", type=Path, default=ROOT / "build/maxent-matrix.jar")
    parser.add_argument("--java", default=None)
    parser.add_argument("--scratch", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--parallelism", type=int, default=8)
    parser.add_argument("--parallelism-list", default="1,2,4,8")
    parser.add_argument("--species-counts", default="1,4,16,64")
    parser.add_argument("--separate-max-n", type=int, default=16)
    parser.add_argument("--only", choices=("all", "e2", "e3", "e4", "e5"), default="all")
    args = parser.parse_args()

    java = find_java(args.java)
    manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
    p_list = [int(x) for x in args.parallelism_list.split(",") if x.strip()]
    sp_counts = [int(x) for x in args.species_counts.split(",") if x.strip()]

    report = {
        "experiment": f"E2_E5_{args.only}",
        "environment": collect_environment(java, None, {
            "orig_jar": args.orig_jar, "round1_jar": args.round1_jar,
            "backend_jar": args.backend_jar, "matrix_jar": args.matrix_jar,
        }),
    }
    if args.only in ("all", "e2"):
        report["e2_ablation"] = run_e2_ablation(
            java, args.orig_jar.resolve(strict=True), args.round1_jar, args.backend_jar,
            args.matrix_jar.resolve(strict=True), manifest, args.e2_species, args.scenario,
            args.scratch, args.repeats, args.parallelism,
        )
    if args.only in ("all", "e3"):
        report["e3_species_scaling"] = run_e3_species_scaling(
            java, args.matrix_jar.resolve(strict=True), manifest, args.scenario,
            sp_counts, args.scratch, args.repeats, args.parallelism, args.separate_max_n,
        )
    if args.only in ("all", "e4"):
        report["e4_strong_scaling"] = run_e4_strong_scaling(
            java, args.matrix_jar.resolve(strict=True), manifest, args.scenario,
            p_list, args.scratch, args.repeats,
        )
    if args.only in ("all", "e5"):
        report["e5_complexity"] = run_e5_complexity(
            java, args.matrix_jar.resolve(strict=True), manifest, args.swd_root,
            args.scenario, args.scratch, args.repeats, args.parallelism,
        )
    write_json(args.output, report)
    print(f"Saved E2-E5 report to {args.output}")


if __name__ == "__main__":
    main()
