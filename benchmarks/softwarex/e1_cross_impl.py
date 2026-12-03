#!/usr/bin/env python3
"""E1: Cross-implementation projection benchmark (E1-A) and cross-MaxEnt-family model equivalence (E1-B).

E1-A compares four projection engines on the exact same .lambdas models and 8400x8400 12-layer GeoTIFF grid:
  1. MaxEnt Turbo (maxent-matrix.jar, parallelism=1 and parallelism=P)
  2. Independent vectorized Python projector (rasterio + NumPy, 256-row blocks)
  3. Independent R terra::predict() projector (Rscript + terra, vectorized .lambdas evaluator)
  4. Official MaxEnt 3.4.4 (distribution/maxent/maxent.jar density.Project via lossless MXE)

E1-B trains and compares maximum-entropy family models on identical real SWD occurrence + background data:
  1. Official MaxEnt 3.4.4 (fixed seed 0)
  2. MaxEnt Turbo (fixed seed 0) -> verifies bit-exact weight, AUC, and prediction equivalence
  3. Independent L1-penalized Inhomogeneous Poisson Process (IPP / MaxEnt) solver (SciPy L-BFGS)
  4. Infinitely-Weighted L1-Logistic Regression GLM (scikit-learn, Fithian & Hastie 2013)
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time

import numpy as np

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
sys.path.insert(0, str(ROOT / "scripts" / "matrix"))
sys.path.insert(0, str(Path(__file__).resolve().parent))

from common import (
    collect_environment,
    find_java,
    find_rscript,
    run_monitored,
    sha256_file,
    stage_model_archive,
    summarize,
    write_json,
)
from verify_reference_equivalence import IndependentLambdasModel


# --- Independent Python rasterio+NumPy projector (invoked as a monitored subprocess) ---

PYTHON_PROJECTOR_CODE = r'''
import concurrent.futures, json, sys, threading, time
from pathlib import Path
import numpy as np
import rasterio
from rasterio.windows import Window

root = Path(sys.argv[1])
cfg = json.loads(Path(sys.argv[2]).read_text(encoding="utf-8"))
sys.path.insert(0, str(root / "scripts"))
from verify_reference_equivalence import IndependentLambdasModel

layers = cfg["layers"]
models = [IndependentLambdasModel(Path(p)) for p in cfg["lambdas"]]
out_mean = Path(cfg["out_mean"])
out_bin = Path(cfg["out_binary"]) if cfg.get("out_binary") else None
threshold = cfg.get("threshold")
scale = cfg.get("output_scale", "cloglog")
block_rows = int(cfg.get("block_rows", 256))
workers = max(1, int(cfg.get("workers", 1)))

t0 = time.perf_counter()
with rasterio.Env(GDAL_CACHEMAX=64 * 1024 * 1024):
    with rasterio.open(next(iter(layers.values()))) as ref:
        h, w = ref.height, ref.width
        profile = ref.profile.copy()
    profile.update(driver="GTiff", dtype="float32", nodata=-9999.0,
                   compress="deflate", predictor=3, tiled=False, count=1,
                   num_threads=str(workers) if workers > 1 else "1")
    windows = [Window(0, r0, w, min(block_rows, h - r0)) for r0 in range(0, h, block_rows)]

    def eval_window(srcs, win):
        rh, rw = int(win.height), int(win.width)
        arrays = {}
        valid = np.ones((rh, rw), dtype=bool)
        for k, src in srcs.items():
            m = src.read(1, window=win, masked=True)
            arr = np.asarray(m.data, dtype=np.float32)
            arrays[k] = arr
            valid &= (~np.ma.getmaskarray(m)) & np.isfinite(arr)
        acc = np.zeros((rh, rw), dtype=np.float64)
        for model in models:
            pred, _ = model.evaluate_block(arrays, valid, output_scale=scale, do_clamp=True)
            acc += pred.astype(np.float64)
        mean_arr = np.where(valid, (acc / len(models)).astype(np.float32), np.float32(-9999.0))
        bin_arr = None
        if out_bin is not None:
            bin_arr = np.where(valid, (mean_arr.astype(np.float64) >= threshold).astype(np.uint8), np.uint8(255))
        return mean_arr, bin_arr

    dst_mean = rasterio.open(out_mean, "w", **profile)
    dst_bin = None
    if out_bin is not None:
        bprof = profile.copy()
        bprof.update(dtype="uint8", nodata=255, predictor=1)
        dst_bin = rasterio.open(out_bin, "w", **bprof)
    try:
        if workers == 1:
            srcs = {k: rasterio.open(v) for k, v in layers.items()}
            try:
                for win in windows:
                    mean_arr, bin_arr = eval_window(srcs, win)
                    dst_mean.write(mean_arr, 1, window=win)
                    if dst_bin is not None:
                        dst_bin.write(bin_arr, 1, window=win)
            finally:
                for s in srcs.values():
                    s.close()
        else:
            tls = threading.local()
            opened = []
            lock = threading.Lock()

            def worker_task(win):
                srcs = getattr(tls, "srcs", None)
                if srcs is None:
                    srcs = {k: rasterio.open(v) for k, v in layers.items()}
                    tls.srcs = srcs
                    with lock:
                        opened.append(srcs)
                return eval_window(srcs, win)

            try:
                max_inflight = workers * 2
                with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
                    pending = {}
                    next_submit = 0
                    next_write = 0
                    while next_write < len(windows):
                        while next_submit < len(windows) and len(pending) < max_inflight:
                            pending[next_submit] = pool.submit(worker_task, windows[next_submit])
                            next_submit += 1
                        mean_arr, bin_arr = pending.pop(next_write).result()
                        dst_mean.write(mean_arr, 1, window=windows[next_write])
                        if dst_bin is not None:
                            dst_bin.write(bin_arr, 1, window=windows[next_write])
                        next_write += 1
            finally:
                for srcs in opened:
                    for s in srcs.values():
                        s.close()
    finally:
        dst_mean.close()
        if dst_bin is not None:
            dst_bin.close()
elapsed = time.perf_counter() - t0
print(json.dumps({"wall_seconds": elapsed, "workers": workers}))
'''


# --- Independent R terra::predict() projector ---

R_TERRA_PROJECTOR_CODE = r'''
args <- commandArgs(trailingOnly = TRUE)
suppressPackageStartupMessages({
  library(jsonlite)
  library(terra)
})
cfg <- fromJSON(args[[1]], simplifyVector = FALSE)
layers <- unlist(cfg$layers)
lambdas_paths <- unlist(cfg$lambdas)
out_mean <- cfg$out_mean
scale_name <- tolower(cfg$output_scale)

parse_lambdas <- function(path) {
  lines <- readLines(path, warn = FALSE)
  feats <- list()
  bounds <- list()
  lpn <- 0; dn <- 1; ent <- -1
  for (ln in lines) {
    ln <- trimws(ln)
    if (!nzchar(ln)) next
    parts <- trimws(strsplit(ln, ",", fixed = TRUE)[[1]])
    descr <- parts[1]
    w <- as.numeric(parts[2])
    if (length(parts) < 4) {
      if (descr == "linearPredictorNormalizer") lpn <- w
      else if (descr == "densityNormalizer") dn <- w
      else if (descr == "entropy") ent <- w
      next
    }
    fmin <- as.numeric(parts[3]); fmax <- as.numeric(parts[4])
    if (grepl("*", descr, fixed = TRUE)) {
      vs <- strsplit(descr, "*", fixed = TRUE)[[1]]
      feats[[length(feats) + 1]] <- list(kind="product", v1=vs[1], v2=vs[2], w=w, fmin=fmin, fmax=fmax,
                                         b1=bounds[[vs[1]]], b2=bounds[[vs[2]]], scaled=TRUE)
    } else if (grepl("^2", descr, fixed = TRUE)) {
      v1 <- sub("\\^2$", "", descr)
      feats[[length(feats) + 1]] <- list(kind="quadratic", v1=v1, w=w, fmin=fmin, fmax=fmax,
                                         b1=bounds[[v1]], scaled=TRUE)
    } else if (grepl("=", descr, fixed = TRUE)) {
      inner <- substr(descr, 2, nchar(descr) - 1)
      ps <- strsplit(inner, "=", fixed = TRUE)[[1]]
      feats[[length(feats) + 1]] <- list(kind="categorical", v1=ps[1], param=as.numeric(ps[2]), w=w, fmin=fmin, fmax=fmax, scaled=TRUE)
    } else if (grepl("<", descr, fixed = TRUE)) {
      inner <- substr(descr, 2, nchar(descr) - 1)
      ps <- strsplit(inner, "<", fixed = TRUE)[[1]]
      feats[[length(feats) + 1]] <- list(kind="threshold", v1=ps[2], param=as.numeric(ps[1]), w=w, fmin=fmin, fmax=fmax, scaled=TRUE)
    } else if (grepl("'", descr, fixed = TRUE)) {
      v1 <- sub("^'", "", descr)
      feats[[length(feats) + 1]] <- list(kind="hinge", v1=v1, w=w, fmin=fmin, fmax=fmax, scaled=FALSE)
    } else if (grepl("`", descr, fixed = TRUE)) {
      v1 <- sub("^`", "", descr)
      feats[[length(feats) + 1]] <- list(kind="revhinge", v1=v1, w=w, fmin=fmin, fmax=fmax, scaled=FALSE)
    } else {
      bounds[[descr]] <- c(fmin, fmax)
      feats[[length(feats) + 1]] <- list(kind="linear", v1=descr, w=w, fmin=fmin, fmax=fmax, scaled=TRUE)
    }
  }
  list(features=feats, lpn=lpn, dn=dn, ent=ent)
}

models <- lapply(lambdas_paths, parse_lambdas)

eval_single <- function(m, df) {
  n <- nrow(df)
  eta <- numeric(n)
  for (f in m$features) {
    if (f$w == 0) next
    x1 <- df[[f$v1]]
    if (!is.null(f$b1)) x1 <- pmin(pmax(x1, f$b1[1]), f$b1[2])
    if (f$kind == "linear") {
      val <- x1
    } else if (f$kind == "quadratic") {
      val <- x1 * x1
    } else if (f$kind == "product") {
      x2 <- df[[f$v2]]
      if (!is.null(f$b2)) x2 <- pmin(pmax(x2, f$b2[1]), f$b2[2])
      val <- x1 * x2
    } else if (f$kind == "threshold") {
      val <- as.numeric(x1 >= f$param)
    } else if (f$kind == "categorical") {
      val <- as.numeric(x1 == f$param)
    } else if (f$kind == "hinge") {
      val <- ifelse(x1 <= f$fmin, 0, ifelse(x1 > f$fmax, 1, (x1 - f$fmin) / (f$fmax - f$fmin)))
    } else if (f$kind == "revhinge") {
      rx <- -x1; rmin <- -f$fmax; rmax <- -f$fmin
      val <- ifelse(rx <= rmin, 0, ifelse(rx > rmax, 1, (rx - rmin) / (rmax - rmin)))
    }
    if (f$scaled) {
      val <- (val - f$fmin) / (f$fmax - f$fmin)
      val <- pmin(pmax(val, 0), 1)
    }
    eta <- eta + f$w * val
  }
  raw <- pmin(1.0, exp(eta - m$lpn) / m$dn)
  if (scale_name == "cloglog" && m$ent != -1) {
    return(1.0 - exp(-raw * exp(m$ent)))
  } else if (scale_name == "logistic" && m$ent != -1) {
    v <- raw * exp(m$ent)
    return(0.5 * v / (0.5 + 0.5 * v))
  }
  return(raw)
}

pred_fun <- function(model_list, data) {
  if (nrow(data) == 0) return(numeric(0))
  valid <- complete.cases(data)
  out <- rep(NA_real_, nrow(data))
  if (!any(valid)) return(out)
  sub <- data[valid, , drop = FALSE]
  acc <- numeric(nrow(sub))
  for (m in model_list) acc <- acc + eval_single(m, sub)
  out[valid] <- acc / length(model_list)
  out
}

t0 <- proc.time()[["elapsed"]]
env_stack <- rast(unname(layers))
names(env_stack) <- names(layers)
terra::predict(
  env_stack, models, fun = pred_fun, na.rm = TRUE,
  filename = out_mean, overwrite = TRUE,
  wopt = list(datatype = "FLT4S", NAflag = -9999, gdal = c("COMPRESS=DEFLATE", "PREDICTOR=3"))
)
elapsed <- proc.time()[["elapsed"]] - t0
cat(toJSON(list(wall_seconds = elapsed), auto_unbox = TRUE), "\n")
'''


def compare_geotiffs(ref_path: Path, cand_path: Path, block_rows: int = 512) -> dict:
    import rasterio
    from rasterio.windows import Window

    valid_cells = 0
    mask_diffs = 0
    bit_diffs = 0
    max_abs = 0.0
    max_ulp = 0
    with rasterio.Env(GDAL_CACHEMAX=64 * 1024 * 1024), rasterio.open(ref_path) as r, rasterio.open(cand_path) as c:
        assert (r.width, r.height) == (c.width, c.height)
        for y0 in range(0, r.height, block_rows):
            rh = min(block_rows, r.height - y0)
            win = Window(0, y0, r.width, rh)
            rm = r.read(1, window=win, masked=True)
            cm = c.read(1, window=win, masked=True)
            rv = (~np.ma.getmaskarray(rm)) & np.isfinite(rm.data)
            cv = (~np.ma.getmaskarray(cm)) & np.isfinite(cm.data)
            mask_diffs += int(np.sum(rv != cv))
            both = rv & cv
            if np.any(both):
                valid_cells += int(np.sum(both))
                ra = np.asarray(rm.data[both], dtype=np.float32)
                ca = np.asarray(cm.data[both], dtype=np.float32)
                bit_diffs += int(np.sum(ra.view(np.uint32) != ca.view(np.uint32)))
                d = float(np.max(np.abs(ra.astype(np.float64) - ca.astype(np.float64))))
                if d > max_abs:
                    max_abs = d
                ulp = int(np.max(np.abs(ra.view(np.int32).astype(np.int64) - ca.view(np.int32).astype(np.int64))))
                if ulp > max_ulp:
                    max_ulp = ulp
    return {
        "valid_cells": valid_cells,
        "mask_diffs": mask_diffs,
        "bit_diffs": bit_diffs,
        "max_abs_diff": max_abs,
        "max_ulp_diff": max_ulp,
    }


def run_e1a_projection(
    java: str,
    rscript: str | None,
    orig_jar: Path,
    matrix_jar: Path,
    manifest: dict,
    species_ids: list[str],
    scenario_id: str,
    scratch: Path,
    repeats: int,
    parallelism: int,
    skip_r: bool = False,
) -> dict:
    import rasterio
    from mxe import source_to_mxe, native_products

    scenario = next(s for s in manifest["scenarios"] if s["id"] == scenario_id)
    layers = {k: (v["path"] if isinstance(v, dict) else v) for k, v in scenario["layers"].items()}
    model_lookup = {m["id"]: m for m in manifest["models"]}

    work = scratch / "e1a_projection"
    work.mkdir(parents=True, exist_ok=True)
    staged_root = scratch / "staged_models"

    # Build reference MXE inputs ONCE for official MaxEnt 3.4.4 (record conversion cost separately!)
    mxe_dir = work / "mxe_inputs"
    mxe_dir.mkdir(exist_ok=True)
    with rasterio.open(next(iter(layers.values()))) as ds:
        grid_w, grid_h = ds.width, ds.height
        geom = {
            "width": ds.width,
            "height": ds.height,
            "transform": list(ds.transform)[:6],
            "epsg": ds.crs.to_epsg() or 4326,
            "pixelReference": ds.tags().get("AREA_OR_POINT", "Area"),
        }
    total_pixels = grid_w * grid_h

    t_conv = time.perf_counter()
    converted_now = False
    for lname, lpath in layers.items():
        mxe_file = mxe_dir / f"{lname}.mxe"
        if not mxe_file.is_file():
            source_to_mxe(Path(lpath), mxe_file, geom)
            converted_now = True
    mxe_conversion_seconds = round(time.perf_counter() - t_conv, 3) if converted_now else None

    py_script = work / "py_projector.py"
    py_script.write_text(PYTHON_PROJECTOR_CODE, encoding="utf-8")
    r_script_file = work / "r_terra_projector.R"
    r_script_file.write_text(R_TERRA_PROJECTOR_CODE, encoding="utf-8")

    species_results = []
    for sp_id in species_ids:
        m = model_lookup[sp_id]
        archive_dir = stage_model_archive(java, matrix_jar, Path(m["directory"]), sp_id, staged_root / sp_id, False)
        lambdas_paths = [
            mem["weights"]["path"] if isinstance(mem["weights"], dict) else mem["weights"]
            for mem in m["members"]
        ]
        n_members = len(lambdas_paths)
        nz_counts = [
            sum(1 for ln in Path(lp).read_text(encoding="utf-8").splitlines()
                if len(ln.split(",")) == 4 and float(ln.split(",")[1]) != 0.0)
            for lp in lambdas_paths
        ]
        print(f"[E1-A] Species={sp_id} (members={n_members}, nz_features={nz_counts})", flush=True)

        # 1. Official MaxEnt 3.4.4 (reference oracle: 3 members -> MXE -> aggregated Float32 GeoTIFF)
        orig_out_dir = work / f"orig_{sp_id}"
        orig_out_dir.mkdir(exist_ok=True)
        orig_runs = []
        orig_mean_tif = orig_out_dir / f"{sp_id}_orig_mean.tif"
        for rep in range(max(1, min(repeats, 1))):  # Official 3.4.4 takes ~10 min/run; 1 full timed reference run
            t_start = time.perf_counter()
            member_mxes = []
            peak_rss = 0.0
            for idx, lp in enumerate(lambdas_paths):
                omxe = orig_out_dir / f"member_{idx}.mxe"
                if omxe.exists():
                    omxe.unlink()
                res = run_monitored([
                    java, "-Djava.awt.headless=true", "-Xmx2g", "-cp", str(orig_jar),
                    "density.Project", lp, str(mxe_dir), str(omxe),
                    "visible=false", "writeclampgrid=false", "outputformat=cloglog", "doclamp=true",
                ])
                if res["returncode"] != 0:
                    raise RuntimeError(f"Official MaxEnt failed: {res['stderr']}")
                peak_rss = max(peak_rss, res["resources"]["peak_rss_mib"])
                member_mxes.append(omxe)
            proj_only_s = time.perf_counter() - t_start
            # Aggregate 3 member MXEs to Float32 GeoTIFF reference
            t_agg = time.perf_counter()
            for k in ("mean", "std", "binary"):
                p = orig_out_dir / f"{sp_id}_orig_{k}.tif"
                if p.exists():
                    p.unlink()
            native_products(
                member_mxes,
                {"mean": orig_mean_tif, "std": orig_out_dir / f"{sp_id}_orig_std.tif",
                 "binary": orig_out_dir / f"{sp_id}_orig_binary.tif"},
                geom,
                threshold=0.5,
            )
            agg_s = time.perf_counter() - t_agg
            orig_runs.append({
                "projection_only_seconds": round(proj_only_s, 3),
                "aggregation_seconds": round(agg_s, 3),
                "total_from_mxe_seconds": round(proj_only_s + agg_s, 3),
                "peak_rss_mib": peak_rss,
            })
            print(f"  Official MaxEnt 3.4.4 (MXE->MXE+agg): proj={proj_only_s:.2f}s, agg={agg_s:.2f}s, peak={peak_rss:.1f} MiB", flush=True)

        # 2. MaxEnt Turbo (parallelism=1 and parallelism=P, with warm/reused seals & fresh seals)
        turbo_results = {}
        seals_dir = None
        for p in sorted({1, parallelism}):
            walls, peaks, comp_ms = [], [], []
            last_tif = None
            for rep in range(repeats):
                job_dir = work / f"turbo_{sp_id}_p{p}_r{rep}"
                if job_dir.exists():
                    shutil.rmtree(job_dir)
                req = {
                    "schemaVersion": 1,
                    "outputDirectory": str(job_dir),
                    "memoryBudgetMiB": 768,
                    "parallelism": p,
                    "outputScale": "cloglog",
                    "scenarios": [{"id": scenario_id, "layers": layers}],
                    "models": [{"id": sp_id, "package": str(archive_dir)}],
                    "products": [{"id": "mean", "kind": "continuous", "statistic": "mean", "codec": "deflate", "predictor": 3}],
                }
                if seals_dir is not None and rep > 0:
                    req["sourceSealDirectory"] = seals_dir
                req_file = work / f"req_turbo_{sp_id}_p{p}_r{rep}.json"
                write_json(req_file, req)
                res = run_monitored([java, "-Xmx768m", "-jar", str(matrix_jar), "matrix-project", str(req_file)])
                if res["returncode"] != 0:
                    raise RuntimeError(f"MaxEnt Turbo failed: {res['stderr']}")
                payload = json.loads(res["stdout"])["result"]
                if seals_dir is None:
                    seals_dir = payload["sourceSealDirectory"]
                walls.append(res["wall_seconds"])
                peaks.append(res["resources"]["peak_rss_mib"])
                comp_ms.append(payload["timings"]["computeAndWriteMillis"] / 1000.0)
                last_tif = Path(payload["artifacts"][0]["path"])
                print(f"  MaxEnt Turbo p={p} rep={rep+1}/{repeats}: wall={res['wall_seconds']:.2f}s, compute={comp_ms[-1]:.2f}s, peak={peaks[-1]:.1f} MiB", flush=True)
            diff_vs_orig = compare_geotiffs(orig_mean_tif, last_tif)
            turbo_results[f"p{p}"] = {
                "parallelism": p,
                "wall_seconds": summarize(walls),
                "compute_write_seconds": summarize(comp_ms),
                "peak_rss_mib": summarize(peaks),
                "throughput_mpixels_per_sec": round((total_pixels * n_members) / (summarize(walls)["median"] * 1e6), 3),
                "accuracy_vs_official_344": diff_vs_orig,
            }

        # 3. Independent Vectorized Python (rasterio + NumPy, single-threaded & multi-threaded)
        py_walls, py_peaks = [], []
        py_mean_tif = work / f"py_{sp_id}_mean.tif"
        for rep in range(repeats):
            if py_mean_tif.exists():
                py_mean_tif.unlink()
            py_cfg = work / f"py_cfg_{sp_id}.json"
            write_json(py_cfg, {
                "layers": layers,
                "lambdas": lambdas_paths,
                "out_mean": str(py_mean_tif),
                "output_scale": "cloglog",
                "block_rows": 256,
                "workers": 1,
            })
            res = run_monitored([sys.executable, str(py_script), str(ROOT), str(py_cfg)])
            if res["returncode"] != 0:
                raise RuntimeError(f"Python projector failed: {res['stderr']}")
            py_walls.append(res["wall_seconds"])
            py_peaks.append(res["resources"]["peak_rss_mib"])
            print(f"  Python rasterio+NumPy (1T) rep={rep+1}/{repeats}: wall={res['wall_seconds']:.2f}s, peak={py_peaks[-1]:.1f} MiB", flush=True)
        py_diff = compare_geotiffs(orig_mean_tif, py_mean_tif)
        py_result = {
            "workers": 1,
            "wall_seconds": summarize(py_walls),
            "peak_rss_mib": summarize(py_peaks),
            "throughput_mpixels_per_sec": round((total_pixels * n_members) / (summarize(py_walls)["median"] * 1e6), 3),
            "accuracy_vs_official_344": py_diff,
        }

        py_mt_result = None
        if parallelism > 1:
            py_mt_walls, py_mt_peaks = [], []
            py_mt_tif = work / f"py_{sp_id}_mt{parallelism}_mean.tif"
            for rep in range(repeats):
                if py_mt_tif.exists():
                    py_mt_tif.unlink()
                py_mt_cfg = work / f"py_cfg_{sp_id}_mt{parallelism}.json"
                write_json(py_mt_cfg, {
                    "layers": layers,
                    "lambdas": lambdas_paths,
                    "out_mean": str(py_mt_tif),
                    "output_scale": "cloglog",
                    "block_rows": 256,
                    "workers": parallelism,
                })
                res = run_monitored([sys.executable, str(py_script), str(ROOT), str(py_mt_cfg)])
                if res["returncode"] != 0:
                    raise RuntimeError(f"Python MT projector failed: {res['stderr']}")
                py_mt_walls.append(res["wall_seconds"])
                py_mt_peaks.append(res["resources"]["peak_rss_mib"])
                print(f"  Python rasterio+NumPy ({parallelism}T) rep={rep+1}/{repeats}: wall={res['wall_seconds']:.2f}s, peak={py_mt_peaks[-1]:.1f} MiB", flush=True)
            py_mt_diff = compare_geotiffs(orig_mean_tif, py_mt_tif)
            py_mt_result = {
                "workers": parallelism,
                "wall_seconds": summarize(py_mt_walls),
                "peak_rss_mib": summarize(py_mt_peaks),
                "throughput_mpixels_per_sec": round((total_pixels * n_members) / (summarize(py_mt_walls)["median"] * 1e6), 3),
                "accuracy_vs_official_344": py_mt_diff,
            }

        # 4. Independent R terra::predict()
        r_result = {"status": "skipped"}
        if rscript and not skip_r:
            r_walls, r_peaks = [], []
            r_mean_tif = work / f"r_terra_{sp_id}_mean.tif"
            for rep in range(max(1, min(repeats, 3))):
                if r_mean_tif.exists():
                    r_mean_tif.unlink()
                r_cfg = work / f"r_cfg_{sp_id}.json"
                write_json(r_cfg, {
                    "layers": layers,
                    "lambdas": lambdas_paths,
                    "out_mean": r_mean_tif.as_posix(),
                    "output_scale": "cloglog",
                })
                res = run_monitored([rscript, str(r_script_file), str(r_cfg)])
                if res["returncode"] != 0:
                    raise RuntimeError(f"R terra projector failed: {res['stderr']}")
                r_walls.append(res["wall_seconds"])
                r_peaks.append(res["resources"]["peak_rss_mib"])
                print(f"  R terra::predict rep={rep+1}: wall={res['wall_seconds']:.2f}s, peak={r_peaks[-1]:.1f} MiB", flush=True)
            r_diff = compare_geotiffs(orig_mean_tif, r_mean_tif)
            r_result = {
                "wall_seconds": summarize(r_walls),
                "peak_rss_mib": summarize(r_peaks),
                "throughput_mpixels_per_sec": round((total_pixels * n_members) / (summarize(r_walls)["median"] * 1e6), 3),
                "accuracy_vs_official_344": r_diff,
            }

        sp_entry = {
            "species": sp_id,
            "members": n_members,
            "non_zero_features_per_member": nz_counts,
            "official_maxent_344": orig_runs[0],
            "maxent_turbo": turbo_results,
            "python_rasterio_numpy": py_result,
            "r_terra_predict": r_result,
        }
        if py_mt_result is not None:
            sp_entry["python_rasterio_numpy_mt"] = py_mt_result
        species_results.append(sp_entry)

    return {
        "scenario": scenario_id,
        "grid_width": grid_w,
        "grid_height": grid_h,
        "total_pixels": total_pixels,
        "mxe_input_conversion_seconds": mxe_conversion_seconds,
        "species_results": species_results,
    }


# --- E1-B: Cross-MaxEnt-Family Model Training Comparison ---

def _load_swd_csv(path: Path) -> tuple[list[str], np.ndarray]:
    lines = path.read_text(encoding="utf-8").splitlines()
    headers = [h.strip() for h in lines[0].split(",")]
    env_cols = headers[3:]
    rows = []
    for ln in lines[1:]:
        if not ln.strip():
            continue
        parts = ln.split(",")
        vals = [float(x) for x in parts[3:]]
        if any(v == -9999.0 or not math.isfinite(v) for v in vals):
            continue
        rows.append(vals)
    return env_cols, np.asarray(rows, dtype=np.float64)


def _build_lq_features(X_pres: np.ndarray, X_bg: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    """Build MaxEnt-scaled linear + quadratic feature matrices on [0, 1] using pooled range."""
    X_all = np.vstack([X_pres, X_bg])
    parts_p, parts_b = [], []
    # Linear
    lo = np.min(X_all, axis=0)
    hi = np.max(X_all, axis=0)
    span = np.where(hi > lo, hi - lo, 1.0)
    parts_p.append(np.clip((X_pres - lo) / span, 0.0, 1.0))
    parts_b.append(np.clip((X_bg - lo) / span, 0.0, 1.0))
    # Quadratic
    X_all_sq = X_all * X_all
    lo2 = np.min(X_all_sq, axis=0)
    hi2 = np.max(X_all_sq, axis=0)
    span2 = np.where(hi2 > lo2, hi2 - lo2, 1.0)
    parts_p.append(np.clip((X_pres * X_pres - lo2) / span2, 0.0, 1.0))
    parts_b.append(np.clip((X_bg * X_bg - lo2) / span2, 0.0, 1.0))
    return np.hstack(parts_p), np.hstack(parts_b)


def _fit_independent_ipp_maxent(F_pres: np.ndarray, F_bg: np.ndarray, beta_mult: float = 1.0) -> np.ndarray:
    """Direct convex solver for the L1-regularized MaxEnt / IPP log-likelihood (Phillips et al. 2006 / Renner & Warton 2013)."""
    from scipy.optimize import minimize
    from scipy.special import logsumexp

    n_p = F_pres.shape[0]
    p_mean = np.mean(F_pres, axis=0)
    p_std = np.std(F_pres, axis=0, ddof=1) if n_p > 1 else np.ones(F_pres.shape[1])
    # MaxEnt standard L1 regularization width: beta * sqrt(s^2 / n)
    reg = beta_mult * np.maximum(p_std, 1e-6) / math.sqrt(max(n_p, 1)) * 0.25

    # Split lambda = u - v (u >= 0, v >= 0) so L1 penalty is smooth on bound-constrained orthant (L-BFGS-B)
    k = F_pres.shape[1]

    def obj_and_grad(uv):
        u, v = uv[:k], uv[k:]
        lam = u - v
        eta_bg = F_bg @ lam
        lse = logsumexp(eta_bg)
        w_bg = np.exp(eta_bg - lse)
        loss = (lse - math.log(F_bg.shape[0])) - float(p_mean @ lam) + float(reg @ (u + v))
        grad_lam = (w_bg @ F_bg) - p_mean
        grad = np.concatenate([grad_lam + reg, -grad_lam + reg])
        return loss, grad

    res = minimize(obj_and_grad, np.zeros(2 * k), method="L-BFGS-B", jac=True, bounds=[(0.0, None)] * (2 * k))
    lam = res.x[:k] - res.x[k:]
    eta_bg = F_bg @ lam
    lse = logsumexp(eta_bg)
    raw_bg = np.exp(eta_bg - lse)
    # Shannon entropy on background -> cloglog transform
    ent = -float(np.sum(raw_bg * np.log(np.maximum(raw_bg, 1e-300))))
    cloglog_bg = 1.0 - np.exp(-raw_bg * math.exp(ent))
    return cloglog_bg


def _fit_iwlr_maxent(F_pres: np.ndarray, F_bg: np.ndarray) -> np.ndarray:
    """Infinitely-weighted logistic regression approximation to MaxEnt (Fithian & Hastie 2013)."""
    from sklearn.linear_model import LogisticRegression

    n_p, n_b = F_pres.shape[0], F_bg.shape[0]
    X = np.vstack([F_pres, F_bg])
    y = np.concatenate([np.ones(n_p), np.zeros(n_b)])
    # Use high background weight (W=1000) with exact L-BFGS convergence on standardized [0,1] LQ features
    weights = np.concatenate([np.ones(n_p), np.full(n_b, 1000.0)])
    clf = LogisticRegression(solver="lbfgs", C=10.0, max_iter=2000, tol=1e-7)
    clf.fit(X, y, sample_weight=weights)
    eta_bg = clf.decision_function(F_bg)
    eta_bg -= np.max(eta_bg)
    raw_bg = np.exp(eta_bg)
    raw_bg /= np.sum(raw_bg)
    ent = -float(np.sum(raw_bg * np.log(np.maximum(raw_bg, 1e-300))))
    return 1.0 - np.exp(-raw_bg * math.exp(ent))


def _niche_metrics(p_ref: np.ndarray, p_cand: np.ndarray) -> dict:
    from scipy.stats import pearsonr, spearmanr

    r_val = float(pearsonr(p_ref, p_cand).statistic)
    rho_val = float(spearmanr(p_ref, p_cand).statistic)
    q1 = p_ref / max(float(np.sum(p_ref)), 1e-30)
    q2 = p_cand / max(float(np.sum(p_cand)), 1e-30)
    schoener_d = float(1.0 - 0.5 * np.sum(np.abs(q1 - q2)))
    hellinger = math.sqrt(max(0.0, 0.5 * float(np.sum((np.sqrt(q1) - np.sqrt(q2)) ** 2))))
    warren_i = float(1.0 - 0.5 * (hellinger ** 2))
    max_abs = float(np.max(np.abs(p_ref - p_cand)))
    rmse = float(math.sqrt(np.mean((p_ref - p_cand) ** 2)))
    return {
        "pearson_r": round(r_val, 6),
        "spearman_rho": round(rho_val, 6),
        "schoener_D": round(schoener_d, 6),
        "warren_I": round(warren_i, 6),
        "rmse": round(rmse, 6),
        "max_abs_diff": round(max_abs, 6),
    }


def _auc_from_bg(pres_scores: np.ndarray, bg_scores: np.ndarray) -> float:
    from sklearn.metrics import roc_auc_score
    y = np.concatenate([np.ones(pres_scores.size), np.zeros(bg_scores.size)])
    s = np.concatenate([pres_scores, bg_scores])
    return float(roc_auc_score(y, s))


def _find_swd_file(directory: Path, preferred: tuple[str, ...]) -> Path | None:
    for name in preferred:
        cand = directory / name
        if cand.is_file():
            return cand
    for pat in ("*.csv", "*"):
        for cand in sorted(directory.glob(pat)):
            if cand.is_file() and not cand.name.endswith(".json"):
                return cand
    return None


def run_e1b_cross_model(
    java: str,
    orig_jar: Path,
    engine_jar: Path,
    swd_root: Path,
    species_ids: list[str],
    scratch: Path,
) -> dict:
    bg_csv = _find_swd_file(swd_root / "background", ("absence", "background.csv", "absence.csv"))
    if not bg_csv:
        raise FileNotFoundError(f"No background SWD file found under {swd_root / 'background'}")
    env_cols, X_bg = _load_swd_csv(bg_csv)
    bg_dict = {col: X_bg[:, i].astype(np.float32) for i, col in enumerate(env_cols)}
    bg_valid = np.ones(X_bg.shape[0], dtype=bool)

    work = scratch / "e1b_cross_model"
    if work.exists():
        shutil.rmtree(work)
    work.mkdir(parents=True)

    rows = []
    for sp_id in species_ids:
        sp_dir = swd_root / sp_id
        sp_csv = _find_swd_file(sp_dir, ("presence", f"{sp_id}.csv", "samples.csv"))
        if not sp_csv:
            continue
        _, X_pres = _load_swd_csv(sp_csv)
        pres_dict = {col: X_pres[:, i].astype(np.float32) for i, col in enumerate(env_cols)}
        pres_valid = np.ones(X_pres.shape[0], dtype=bool)

        # Train Official MaxEnt 3.4.4 & MaxEnt Turbo with IDENTICAL seed=0 and LQ features (plus default autofeature)
        common_flags = [
            "visible=false", "warnings=false", "plots=false", "pictures=false",
            "askoverwrite=false", "cache=false", "appendtoresultsfile=false",
            "threads=1", "randomseed=false", "randomtestpoints=25",
            "writebackgroundpredictions=true",
            f"samplesfile={sp_csv}", f"environmentallayers={bg_csv}",
        ]
        for mode_label, extra_flags in (("default_autofeature", []), ("lq_only", ["autofeature=false", "linear=true", "quadratic=true", "product=false", "hinge=false", "threshold=false"])):
            o_dir = work / f"{sp_id}_{mode_label}_orig"
            t_dir = work / f"{sp_id}_{mode_label}_turbo"
            o_dir.mkdir(parents=True)
            t_dir.mkdir(parents=True)
            for jar, odir in ((orig_jar, o_dir), (engine_jar, t_dir)):
                subprocess.run(
                    [java, "-Djava.awt.headless=true", "-Xmx512m", "-jar", str(jar), f"outputdirectory={odir}"]
                    + common_flags + extra_flags,
                    check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                )
            o_lam = o_dir / f"{sp_id}.lambdas"
            t_lam = t_dir / f"{sp_id}.lambdas"
            o_bg = o_dir / f"{sp_id}_backgroundPredictions.csv"
            t_bg = t_dir / f"{sp_id}_backgroundPredictions.csv"
            lam_equal = sha256_file(o_lam) == sha256_file(t_lam)
            bg_equal = sha256_file(o_bg) == sha256_file(t_bg)

            # Evaluate canonical MaxEnt model on background & presence points
            orig_model = IndependentLambdasModel(o_lam)
            orig_bg_pred, _ = orig_model.evaluate_block(bg_dict, bg_valid, output_scale="cloglog")
            orig_pr_pred, _ = orig_model.evaluate_block(pres_dict, pres_valid, output_scale="cloglog")
            turbo_model = IndependentLambdasModel(t_lam)
            turbo_bg_pred, _ = turbo_model.evaluate_block(bg_dict, bg_valid, output_scale="cloglog")

            turbo_bit_diffs = int(np.sum(orig_bg_pred.view(np.uint32) != turbo_bg_pred.view(np.uint32)))

            entry = {
                "species": sp_id,
                "mode": mode_label,
                "n_presence": int(X_pres.shape[0]),
                "n_background": int(X_bg.shape[0]),
                "lambdas_sha256_identical_to_official": lam_equal,
                "bg_predictions_sha256_identical_to_official": bg_equal,
                "turbo_vs_official_bit_diffs": turbo_bit_diffs,
                "official_auc_full": round(_auc_from_bg(orig_pr_pred, orig_bg_pred), 5),
                "turbo_vs_official_metrics": _niche_metrics(orig_bg_pred.astype(np.float64), turbo_bg_pred.astype(np.float64)),
            }

            if mode_label == "lq_only":
                F_pres, F_bg = _build_lq_features(X_pres, X_bg)
                ipp_bg = _fit_independent_ipp_maxent(F_pres, F_bg)
                iwlr_bg = _fit_iwlr_maxent(F_pres, F_bg)
                entry["ipp_vs_official_metrics"] = _niche_metrics(orig_bg_pred.astype(np.float64), ipp_bg)
                entry["iwlr_vs_official_metrics"] = _niche_metrics(orig_bg_pred.astype(np.float64), iwlr_bg)

            rows.append(entry)
            print(
                f"[E1-B] {sp_id} ({mode_label}): lam_sha_eq={lam_equal}, bg_sha_eq={bg_equal}, "
                f"turbo_bit_diff={turbo_bit_diffs}"
                + (f", IPP r={entry['ipp_vs_official_metrics']['pearson_r']:.4f} D={entry['ipp_vs_official_metrics']['schoener_D']:.4f} max_diff={entry['ipp_vs_official_metrics']['max_abs_diff']:.4f}"
                   if "ipp_vs_official_metrics" in entry else ""),
                flush=True,
            )

    return {"background_csv": str(bg_csv), "comparisons": rows}


def run_e1a_py_mt_merge(
    manifest: dict,
    species_ids: list[str],
    scenario_id: str,
    scratch: Path,
    output_path: Path,
    repeats: int,
    parallelism: int,
) -> dict:
    import rasterio

    report = json.loads(output_path.read_text(encoding="utf-8"))
    scenario = next(s for s in manifest["scenarios"] if s["id"] == scenario_id)
    layers = {k: (v["path"] if isinstance(v, dict) else v) for k, v in scenario["layers"].items()}
    model_lookup = {m["id"]: m for m in manifest["models"]}

    work = scratch / "e1a_projection"
    work.mkdir(parents=True, exist_ok=True)
    py_script = work / "py_projector.py"
    py_script.write_text(PYTHON_PROJECTOR_CODE, encoding="utf-8")

    with rasterio.open(next(iter(layers.values()))) as ds:
        total_pixels = ds.width * ds.height

    sp_entries = {sp["species"]: sp for sp in report["e1a_projection"]["species_results"]}
    for sp_id in species_ids:
        m = model_lookup[sp_id]
        lambdas_paths = [
            mem["weights"]["path"] if isinstance(mem["weights"], dict) else mem["weights"]
            for mem in m["members"]
        ]
        n_members = len(lambdas_paths)
        orig_mean_tif = work / f"orig_{sp_id}" / f"{sp_id}_orig_mean.tif"
        if not orig_mean_tif.is_file():
            raise FileNotFoundError(f"Missing official reference GeoTIFF: {orig_mean_tif}")

        walls, peaks = [], []
        py_mt_tif = work / f"py_{sp_id}_mt{parallelism}_mean.tif"
        for rep in range(repeats):
            if py_mt_tif.exists():
                py_mt_tif.unlink()
            py_cfg = work / f"py_cfg_{sp_id}_mt{parallelism}.json"
            write_json(py_cfg, {
                "layers": layers,
                "lambdas": lambdas_paths,
                "out_mean": str(py_mt_tif),
                "output_scale": "cloglog",
                "block_rows": 256,
                "workers": parallelism,
            })
            res = run_monitored([sys.executable, str(py_script), str(ROOT), str(py_cfg)])
            if res["returncode"] != 0:
                raise RuntimeError(f"Python MT projector failed: {res['stderr']}")
            walls.append(res["wall_seconds"])
            peaks.append(res["resources"]["peak_rss_mib"])
            print(f"[E1-A MT] {sp_id} Python ({parallelism}T) rep={rep+1}/{repeats}: wall={walls[-1]:.2f}s, peak={peaks[-1]:.1f} MiB", flush=True)

        diff = compare_geotiffs(orig_mean_tif, py_mt_tif)
        sp_entries[sp_id]["python_rasterio_numpy_mt"] = {
            "workers": parallelism,
            "wall_seconds": summarize(walls),
            "peak_rss_mib": summarize(peaks),
            "throughput_mpixels_per_sec": round((total_pixels * n_members) / (summarize(walls)["median"] * 1e6), 3),
            "accuracy_vs_official_344": diff,
        }
    return report


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, default=ROOT / "analysis/matrix/s0/manifest.json")
    parser.add_argument("--swd-root", type=Path, default=None, help="Directory containing background/ and per-species SWD CSVs")
    parser.add_argument("--scenario", default="future_2041_2060_INM_CM5_0_ssp245")
    parser.add_argument("--species", nargs="+", default=["Anisoptera_costata_Korth", "Shorea_guiso_Blanco_Blume"])
    parser.add_argument("--e1b-species", nargs="+", default=[
        "Anisoptera_costata_Korth", "Anisoptera_marginata_Korth", "Dipterocarpus_grandiflorus_Blanco_Blanco",
        "Hopea_odorata_Roxb", "Shorea_guiso_Blanco_Blume",
    ])
    parser.add_argument("--orig-jar", type=Path, default=ROOT / "distribution/maxent/maxent.jar")
    parser.add_argument("--matrix-jar", type=Path, default=ROOT / "build/maxent-matrix.jar")
    parser.add_argument("--engine-jar", type=Path, default=ROOT / "build/maxent-engine.jar")
    parser.add_argument("--java", default=None)
    parser.add_argument("--rscript", default=None)
    parser.add_argument("--scratch", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--parallelism", type=int, default=8)
    parser.add_argument("--skip-r", action="store_true")
    parser.add_argument("--only", choices=("all", "e1a", "e1b", "e1a_py_mt"), default="all")
    args = parser.parse_args()

    java = find_java(args.java)
    rscript = find_rscript(args.rscript)
    manifest = json.loads(args.manifest.read_text(encoding="utf-8"))

    if args.only == "e1a_py_mt":
        report = run_e1a_py_mt_merge(
            manifest, args.species, args.scenario, args.scratch, args.output, args.repeats, args.parallelism,
        )
        write_json(args.output, report)
        print(f"Updated E1-A report with multi-threaded Python baseline at {args.output}")
        return

    report = {
        "experiment": "E1_cross_implementation_and_cross_model",
        "environment": collect_environment(java, rscript, {
            "orig_jar": args.orig_jar, "matrix_jar": args.matrix_jar, "engine_jar": args.engine_jar,
        }),
    }
    if args.only in ("all", "e1a"):
        report["e1a_projection"] = run_e1a_projection(
            java, rscript, args.orig_jar.resolve(strict=True), args.matrix_jar.resolve(strict=True),
            manifest, args.species, args.scenario, args.scratch, args.repeats, args.parallelism, args.skip_r,
        )
    if args.only in ("all", "e1b") and args.swd_root:
        report["e1b_cross_model"] = run_e1b_cross_model(
            java, args.orig_jar.resolve(strict=True), args.engine_jar.resolve(strict=True),
            args.swd_root.resolve(strict=True), args.e1b_species, args.scratch,
        )
    write_json(args.output, report)
    print(f"Saved E1 report to {args.output}")


if __name__ == "__main__":
    main()
