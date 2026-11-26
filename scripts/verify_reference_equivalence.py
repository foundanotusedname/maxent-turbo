#!/usr/bin/env python3
"""Independent pure-NumPy MaxEnt .lambdas reference predictor and E7/E8 equivalence suite.

Verifies:
1. Feature-complete coverage across linear, quadratic, product, forward/reverse hinge,
   threshold, and categorical features under raw, logistic, cloglog, and cumulative scales.
2. Randomized multi-feature fuzz suite (default 50 models) comparing:
   (a) Official MaxEnt 3.4.4 JAR (bit-exact oracle),
   (b) MaxEnt Turbo MatrixProjection GeoTIFF engine,
   (c) Independent vectorized NumPy .lambdas evaluator (from first principles).
3. Parallelism determinism (parallelism=1 vs parallelism=4) and cross-platform SHA-256 digest.
"""

from __future__ import annotations

import argparse
import dataclasses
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


ROOT = Path(__file__).resolve().parents[1]
DEFAULT_ORIG_JAR = ROOT / "distribution" / "maxent" / "maxent.jar"
DEFAULT_MATRIX_JAR = ROOT / "build" / "maxent-matrix.jar"
DEFAULT_ENGINE_JAR = ROOT / "build" / "maxent-engine.jar"


@dataclasses.dataclass
class FeatureSpec:
    kind: str  # linear, quadratic, product, hinge, revhinge, threshold, categorical
    var1: str
    var2: str | None
    weight: float
    fmin: float
    fmax: float
    param: float = 0.0  # threshold or category value
    scaled: bool = True
    clamp_v1: tuple[float, float] | None = None
    clamp_v2: tuple[float, float] | None = None


class IndependentLambdasModel:
    """Independent vectorized NumPy evaluator for MaxEnt 3.4.4 .lambdas files."""

    def __init__(self, lambdas_path: Path, omission_path: Path | None = None):
        self.path = Path(lambdas_path)
        self.features: list[FeatureSpec] = []
        self.all_variables: list[str] = []
        self.clamped_bounds: dict[str, tuple[float, float]] = {}
        self.linear_predictor_normalizer = 0.0
        self.density_normalizer = 1.0
        self.num_background_points = 0
        self.entropy = -1.0
        self.raw2cum: tuple[np.ndarray, np.ndarray] | None = None
        self._parse()
        if omission_path and Path(omission_path).is_file():
            self._load_cumulative(Path(omission_path))

    def _register_var(self, name: str) -> None:
        if name not in self.all_variables:
            self.all_variables.append(name)

    def _parse(self) -> None:
        for raw_line in self.path.read_text(encoding="utf-8").splitlines():
            line = raw_line.strip()
            if not line:
                continue
            parts = [p.strip() for p in line.split(",")]
            descr = parts[0]
            weight = float(parts[1])
            if len(parts) < 4:
                if descr == "linearPredictorNormalizer":
                    self.linear_predictor_normalizer = weight
                elif descr == "densityNormalizer":
                    self.density_normalizer = weight
                elif descr == "numBackgroundPoints":
                    self.num_background_points = int(weight)
                elif descr == "entropy":
                    self.entropy = weight
                continue
            fmin, fmax = float(parts[2]), float(parts[3])
            if "*" in descr:
                v0, v1 = descr.split("*", 1)
                self._register_var(v0)
                self._register_var(v1)
                self.features.append(FeatureSpec(
                    "product", v0, v1, weight, fmin, fmax, scaled=True,
                    clamp_v1=self.clamped_bounds.get(v0),
                    clamp_v2=self.clamped_bounds.get(v1),
                ))
            elif "^2" in descr:
                v0 = descr.split("^2", 1)[0]
                self._register_var(v0)
                self.features.append(FeatureSpec(
                    "quadratic", v0, None, weight, fmin, fmax, scaled=True,
                    clamp_v1=self.clamped_bounds.get(v0),
                ))
            elif "=" in descr:
                # Categorical binary feature: (var=val)
                inner = descr[1:-1]
                v0, val = inner.split("=", 1)
                self._register_var(v0)
                self.features.append(FeatureSpec(
                    "categorical", v0, None, weight, fmin, fmax, param=float(val), scaled=True,
                ))
            elif "<" in descr:
                # Threshold feature: (val<var)
                inner = descr[1:-1]
                val, v0 = inner.split("<", 1)
                self._register_var(v0)
                self.features.append(FeatureSpec(
                    "threshold", v0, None, weight, fmin, fmax, param=float(val), scaled=True,
                ))
            elif "'" in descr:
                v0 = descr.split("'", 1)[1]
                self._register_var(v0)
                self.features.append(FeatureSpec(
                    "hinge", v0, None, weight, fmin, fmax, scaled=False,
                ))
            elif "`" in descr:
                v0 = descr.split("`", 1)[1]
                self._register_var(v0)
                self.features.append(FeatureSpec(
                    "revhinge", v0, None, weight, fmin, fmax, scaled=False,
                ))
            else:
                self._register_var(descr)
                self.clamped_bounds[descr] = (fmin, fmax)
                self.features.append(FeatureSpec(
                    "linear", descr, None, weight, fmin, fmax, scaled=True,
                ))

    def _load_cumulative(self, omission_path: Path) -> None:
        raws, cums = [], []
        lines = omission_path.read_text(encoding="utf-8").splitlines()
        for line in lines[1:]:
            if not line.strip():
                continue
            parts = line.split(",")
            raws.append(float(parts[0]))
            cums.append(float(parts[1]))
        self.raw2cum = (np.asarray(raws, dtype=np.float64), np.asarray(cums, dtype=np.float64))

    def _eval_raw_transform(
        self,
        arrays: dict[str, np.ndarray],
        clamp: bool,
        output_scale: str,
        default_prevalence: float = 0.5,
    ) -> np.ndarray:
        n = next(iter(arrays.values())).size
        eta = np.zeros(n, dtype=np.float64)

        for feat in self.features:
            if feat.weight == 0.0:
                continue
            x1 = arrays[feat.var1]
            if feat.clamp_v1 is not None and clamp:
                lo, hi = feat.clamp_v1
                x1 = np.clip(x1, np.float32(lo), np.float32(hi))
            x1d = x1.astype(np.float64, copy=False)

            if feat.kind == "linear":
                val = x1d
            elif feat.kind == "quadratic":
                val = x1d * x1d
            elif feat.kind == "product":
                x2 = arrays[feat.var2]
                if feat.clamp_v2 is not None and clamp:
                    lo2, hi2 = feat.clamp_v2
                    x2 = np.clip(x2, np.float32(lo2), np.float32(hi2))
                val = x1d * x2.astype(np.float64, copy=False)
            elif feat.kind == "threshold":
                val = (x1d >= feat.param).astype(np.float64)
            elif feat.kind == "categorical":
                val = (x1d == feat.param).astype(np.float64)
            elif feat.kind == "hinge":
                span = feat.fmax - feat.fmin
                val = np.where(x1d <= feat.fmin, 0.0, (x1d - feat.fmin) / span)
                if clamp:
                    val = np.where(x1d > feat.fmax, 1.0, val)
            elif feat.kind == "revhinge":
                rx = -x1d
                rmin, rmax = -feat.fmax, -feat.fmin
                span = rmax - rmin
                val = np.where(rx <= rmin, 0.0, (rx - rmin) / span)
                if clamp:
                    val = np.where(rx > rmax, 1.0, val)
            else:
                raise ValueError(f"Unsupported feature kind: {feat.kind}")

            if feat.scaled:
                val = (val - feat.fmin) / (feat.fmax - feat.fmin)
                if clamp:
                    val = np.clip(val, 0.0, 1.0)

            eta += feat.weight * val

        raw = np.minimum(1.0, np.exp(eta - self.linear_predictor_normalizer) / self.density_normalizer)
        scale = output_scale.lower()
        if scale == "raw":
            pred = raw
        elif scale == "cloglog":
            pred = 1.0 - np.exp(-raw * math.exp(self.entropy)) if self.entropy != -1.0 else raw
        elif scale == "logistic":
            if self.entropy != -1.0:
                v = raw * math.exp(self.entropy)
                pred = (default_prevalence * v) / ((1.0 - default_prevalence) + default_prevalence * v)
            else:
                pred = raw
        elif scale == "cumulative":
            if self.raw2cum is None:
                raise ValueError("Cumulative output requires omission table")
            raw_x, cum_y = self.raw2cum
            idx = np.searchsorted(raw_x, raw, side="left")
            pred = np.empty_like(raw)
            exact = (idx < raw_x.size) & (raw_x[np.minimum(idx, raw_x.size - 1)] == raw)
            below = (~exact) & (idx == 0)
            above = (~exact) & (idx == raw_x.size)
            mid = (~exact) & (~below) & (~above)
            pred[exact] = cum_y[idx[exact]]
            pred[below] = (raw[below] / raw_x[0]) * cum_y[0]
            pred[above] = cum_y[-1]
            if np.any(mid):
                im = idx[mid]
                frac = (raw[mid] - raw_x[im - 1]) / (raw_x[im] - raw_x[im - 1])
                pred[mid] = cum_y[im - 1] + frac * (cum_y[im] - cum_y[im - 1])
        else:
            raise ValueError(f"Unsupported output scale: {output_scale}")

        bad = np.isnan(pred) | np.isinf(pred) | np.isinf(pred.astype(np.float32))
        if np.any(bad):
            hi_val = 100.0 if scale == "cumulative" else 1.0
            pred = np.where(bad, np.where(eta > self.linear_predictor_normalizer, hi_val, 0.0), pred)
        return pred

    def evaluate_block(
        self,
        arrays: dict[str, np.ndarray],
        valid_mask: np.ndarray,
        output_scale: str = "cloglog",
        do_clamp: bool = True,
        fade_by_clamping: bool = False,
        min_clamping: bool = False,
        extrapolate: bool = True,
        default_prevalence: float = 0.5,
        nodata: float = -9999.0,
    ) -> tuple[np.ndarray, np.ndarray | None]:
        flat_valid = valid_mask.ravel()
        out = np.full(flat_valid.size, np.float32(nodata), dtype=np.float32)
        if not np.any(flat_valid):
            return out.reshape(valid_mask.shape), None

        sub = {k: arrays[k].ravel()[flat_valid].astype(np.float32, copy=False) for k in self.all_variables}
        clamped = self._eval_raw_transform(sub, do_clamp, output_scale, default_prevalence)
        need_unclamped = do_clamp and (min_clamping or fade_by_clamping)
        unclamped = self._eval_raw_transform(sub, False, output_scale, default_prevalence) if need_unclamped else clamped
        pred = clamped.copy()
        if min_clamping:
            pred = np.minimum(pred, unclamped)
        if not extrapolate and self.clamped_bounds:
            outside = np.zeros(sub[self.all_variables[0]].size, dtype=bool)
            for vname, (lo, hi) in self.clamped_bounds.items():
                xv = sub[vname]
                outside |= (xv < lo) | (xv > hi)
            pred = np.where(outside, 0.0, pred)
        if fade_by_clamping:
            pred = np.maximum(0.0, pred - np.abs(clamped - unclamped))

        out[flat_valid] = pred.astype(np.float32)
        return out.reshape(valid_mask.shape), None


def write_geotiff(path: Path, array: np.ndarray, nodata: float = -9999.0) -> None:
    import rasterio
    from rasterio.transform import from_origin

    h, w = array.shape
    with rasterio.open(
        path, "w", driver="GTiff", width=w, height=h, count=1,
        dtype="float32", nodata=nodata, transform=from_origin(0.0, float(h), 1.0, 1.0),
        crs="EPSG:4326", compress="deflate",
    ) as dst:
        dst.write(array.astype(np.float32), 1)


def write_asc(path: Path, array: np.ndarray, nodata: float = -9999.0) -> None:
    h, w = array.shape
    header = (
        f"ncols         {w}\n"
        f"nrows         {h}\n"
        f"xllcorner     0\n"
        f"yllcorner     0\n"
        f"cellsize      1\n"
        f"NODATA_value  {int(nodata)}\n"
    )
    with path.open("w", encoding="utf-8", newline="\n") as fh:
        fh.write(header)
        for row in range(h):
            vals = []
            for v in array[row]:
                if float(v) == nodata:
                    vals.append(str(int(nodata)))
                else:
                    vals.append(f"{float(v):.6g}")
            fh.write(" ".join(vals) + "\n")


def read_mxe(path: Path) -> tuple[np.ndarray, np.ndarray]:
    sys.path.insert(0, str(ROOT / "scripts" / "matrix"))
    from mxe import FloatMxe
    with FloatMxe(path) as reader:
        data = reader.read(reader.height)
        reader.verify_end()
        nodata = reader.nodata
    valid = np.isfinite(data) & (data != nodata)
    return data, valid


def build_synthetic_model(rng: np.random.Generator, seed_id: int, all_classes: bool = False) -> str:
    """Create a rich synthetic .lambdas file covering all 6 MaxEnt feature classes."""
    lines = [
        f"v1, {rng.uniform(-1.5, 1.5):.8f}, -2.0, 8.0",
        f"v2, {rng.uniform(-1.5, 1.5):.8f}, 0.0, 10.0",
        f"v3, {rng.uniform(-1.0, 1.0) if all_classes or rng.random() > 0.3 else 0.0:.8f}, -5.0, 5.0",
        f"cat, 0.0, 1.0, 4.0",
    ]
    # Quadratic
    if all_classes or rng.random() > 0.2:
        lines.append(f"v1^2, {rng.uniform(-1.0, 1.0):.8f}, 0.0, 64.0")
        lines.append(f"v2^2, {rng.uniform(-1.0, 1.0):.8f}, 0.0, 100.0")
    # Product
    if all_classes or rng.random() > 0.2:
        lines.append(f"v1*v2, {rng.uniform(-1.0, 1.0):.8f}, -20.0, 80.0")
        lines.append(f"v2*v3, {rng.uniform(-0.8, 0.8):.8f}, -50.0, 50.0")
    # Forward and reverse hinge
    n_hinges = 4 if all_classes else int(rng.integers(1, 5))
    for _ in range(n_hinges):
        var = rng.choice(["v1", "v2", "v3"])
        lo, hi = (-2.0, 8.0) if var == "v1" else ((0.0, 10.0) if var == "v2" else (-5.0, 5.0))
        knot = float(rng.uniform(lo + 1.0, hi - 1.0))
        if rng.random() < 0.5:
            lines.append(f"'{var}, {rng.uniform(-1.2, 1.2):.8f}, {knot:.4f}, {hi:.4f}")
        else:
            lines.append(f"`{var}, {rng.uniform(-1.2, 1.2):.8f}, {lo:.4f}, {knot:.4f}")
    # Threshold
    if all_classes or rng.random() > 0.3:
        lines.append(f"({rng.uniform(0.0, 6.0):.4f}<v1), {rng.uniform(-1.0, 1.0):.8f}, 0.0, 1.0")
        lines.append(f"({rng.uniform(2.0, 8.0):.4f}<v2), {rng.uniform(-1.0, 1.0):.8f}, 0.0, 1.0")
    # Categorical
    if all_classes or rng.random() > 0.3:
        for cat_val in (1.0, 2.0, 3.0):
            lines.append(f"(cat={cat_val:.1f}), {rng.uniform(-1.0, 1.0):.8f}, 0.0, 1.0")

    lines += [
        f"linearPredictorNormalizer, {rng.uniform(-2.0, 2.0):.8f}",
        f"densityNormalizer, {rng.uniform(10.0, 200.0):.8f}",
        "numBackgroundPoints, 1000",
        f"entropy, {rng.uniform(4.5, 7.5):.8f}",
    ]
    return "\n".join(lines) + "\n"


def run_verify(
    java: str,
    orig_jar: Path,
    matrix_jar: Path,
    engine_jar: Path,
    fuzz_models: int,
    scratch: Path | None,
) -> dict:
    import rasterio

    rng = np.random.default_rng(20261125)
    h, w = 64, 64
    nodata = -9999.0

    # Create deterministic grids including out-of-range values (to exercise clamping & extrapolation) and NoData
    v1 = rng.uniform(-4.0, 10.0, size=(h, w)).astype(np.float32)
    v2 = rng.uniform(-2.0, 12.0, size=(h, w)).astype(np.float32)
    v3 = rng.uniform(-6.0, 6.0, size=(h, w)).astype(np.float32)
    cat = rng.choice([1.0, 2.0, 3.0, 4.0], size=(h, w)).astype(np.float32)
    # Inject sparse NoData across different layers to verify joint masking
    v1[0, 0] = v1[17, 23] = nodata
    v2[5, 9] = v2[63, 63] = nodata
    v3[31, 12] = nodata  # zero-weight variable in some models must STILL mask!
    cat[40, 40] = nodata

    valid_mask = (v1 != nodata) & (v2 != nodata) & (v3 != nodata) & (cat != nodata)
    arrays = {"v1": v1, "v2": v2, "v3": v3, "cat": cat}

    tmp_ctx = tempfile.TemporaryDirectory(prefix="maxent-ref-equiv-", dir=str(scratch) if scratch else None)
    try:
        root = Path(tmp_ctx.name)
        tif_dir = root / "tifs"
        bil_dir = root / "bils"
        tif_dir.mkdir()
        bil_dir.mkdir()

        layer_tifs = {}
        for name, arr in arrays.items():
            tif_path = tif_dir / f"{name}.tif"
            write_geotiff(tif_path, arr, nodata)
            layer_tifs[name] = str(tif_path)
            # Write exact IEEE-754 Float32 BIL + HDR for lossless comparison with official MaxEnt 3.4.4 density.Project
            bil_path = bil_dir / f"{name}.bil"
            hdr_path = bil_dir / f"{name}.hdr"
            arr.astype("<f4").tofile(bil_path)
            hdr_path.write_text(
                f"nrows {h}\nncols {w}\nnbands 1\nnbits 32\npixeltype FLOAT\n"
                f"byteorder I\nlayout BIL\nulxmap 0.5\nulymap {h - 0.5}\n"
                f"xdim 1\nydim 1\nnodata {int(nodata)}\n",
                encoding="utf-8",
            )

        # Part 1: Full feature + output scale + clamping matrix (all 6 classes x 3 continuous scales + options)
        full_lambdas = root / "full_features.lambdas"
        full_lambdas.write_text(build_synthetic_model(rng, 0, all_classes=True), encoding="utf-8")
        # Create a monotonic omission/cumulative table for cumulative output testing
        omission_path = root / "full_features_omission.csv"
        raw_pts = np.geomspace(1e-6, 1.0, 50)
        cum_pts = np.linspace(0.0, 100.0, 50)
        om_lines = ["Corresponding raw value,Corresponding cumulative value,Training omission"]
        for rx, cy in zip(raw_pts, cum_pts):
            om_lines.append(f"{rx:.10e},{cy:.6f},0.0")
        omission_path.write_text("\n".join(om_lines) + "\n", encoding="utf-8")

        # Import model into bundle
        bundle_dir = root / "bundle_full"
        imp_req = root / "import_full.json"
        imp_req.write_text(json.dumps({
            "lambdas": str(full_lambdas),
            "outputDirectory": str(bundle_dir),
            "defaults": {"outputformat": "cloglog", "doclamp": True},
        }), encoding="utf-8")
        subprocess.run([java, "-Xmx256m", "-jar", str(matrix_jar), "model-import", str(imp_req)],
                       check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)

        scale_checks = []
        ref_model = IndependentLambdasModel(full_lambdas, omission_path)
        for scale in ("raw", "logistic", "cloglog", "cumulative"):
            # Official MaxEnt 3.4.4 -> MXE output (bit-exact float32)
            orig_mxe = root / f"orig_{scale}.mxe"
            subprocess.run(
                [java, "-Djava.awt.headless=true", "-Xmx256m", "-cp", str(orig_jar),
                 "density.Project", str(full_lambdas), str(bil_dir), str(orig_mxe),
                 "visible=false", "writeclampgrid=false", f"outputformat={scale}", "doclamp=true"],
                check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            orig_arr, orig_valid = read_mxe(orig_mxe)

            # MaxEnt Turbo MatrixProjection -> Float32 GeoTIFF (parallelism=1 and parallelism=4)
            turbo_hashes = {}
            turbo_arr = None
            turbo_valid = None
            for p in (1, 4):
                out_dir = root / f"turbo_{scale}_p{p}"
                req_path = root / f"req_{scale}_p{p}.json"
                req_path.write_text(json.dumps({
                    "schemaVersion": 1,
                    "outputDirectory": str(out_dir),
                    "memoryBudgetMiB": 256,
                    "parallelism": p,
                    "outputScale": scale,
                    "scenarios": [{"id": "s1", "layers": layer_tifs}],
                    "models": [{"id": "m1", "package": str(bundle_dir)}],
                    "products": [{"id": "cont", "kind": "continuous", "statistic": "mean", "codec": "deflate", "predictor": 3}],
                }), encoding="utf-8")
                res = subprocess.run([java, "-Xmx256m", "-jar", str(matrix_jar), "matrix-project", str(req_path)],
                                     check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
                art = json.loads(res.stdout)["result"]["artifacts"][0]
                tif_out = Path(art["path"])
                turbo_hashes[p] = hashlib.sha256(tif_out.read_bytes()).hexdigest()
                if p == 1:
                    with rasterio.open(tif_out) as ds:
                        masked = ds.read(1, masked=True)
                        turbo_arr = masked.data
                        turbo_valid = ~masked.mask

            # Independent NumPy reference predictor
            ref_arr, _ = ref_model.evaluate_block(arrays, valid_mask, output_scale=scale, do_clamp=True)

            # Bit-level comparison: Turbo vs Official MaxEnt 3.4.4
            mask_diff_orig = int(np.sum(orig_valid != turbo_valid))
            bit_diff_orig = int(np.sum(
                orig_arr[orig_valid].view(np.uint32) != turbo_arr[turbo_valid].view(np.uint32)
            )) if mask_diff_orig == 0 else -1

            # Numerical comparison: Turbo vs Independent NumPy predictor
            mask_diff_ref = int(np.sum(valid_mask != turbo_valid))
            abs_diff_ref = np.abs(turbo_arr[valid_mask].astype(np.float64) - ref_arr[valid_mask].astype(np.float64))
            max_abs_ref = float(np.max(abs_diff_ref))
            # ULP distance between independent NumPy float32 and Turbo float32
            ulp_diff = np.abs(
                turbo_arr[valid_mask].view(np.int32).astype(np.int64)
                - ref_arr[valid_mask].view(np.int32).astype(np.int64)
            )
            max_ulp_ref = int(np.max(ulp_diff))
            parallel_identical = (turbo_hashes[1] == turbo_hashes[4])

            scale_checks.append({
                "scale": scale,
                "valid_cells": int(valid_mask.sum()),
                "turbo_vs_official_mask_diff": mask_diff_orig,
                "turbo_vs_official_bit_diff": bit_diff_orig,
                "turbo_vs_numpy_mask_diff": mask_diff_ref,
                "turbo_vs_numpy_max_abs_diff": max_abs_ref,
                "turbo_vs_numpy_max_ulp_diff": max_ulp_ref,
                "parallel_1_vs_4_sha256_equal": parallel_identical,
                "float32_raw_sha256": hashlib.sha256(turbo_arr.astype("<f4").tobytes()).hexdigest(),
                "passed": (mask_diff_orig == 0 and bit_diff_orig == 0 and mask_diff_ref == 0
                           and max_abs_ref < 1e-4 and parallel_identical),
            })

        # Part 2: Randomized multi-feature fuzz suite (N models in ONE shared MatrixProjection job!)
        fuzz_bundles = []
        fuzz_ref_models = {}
        fuzz_dir = root / "fuzz"
        fuzz_dir.mkdir()
        for i in range(fuzz_models):
            lf = fuzz_dir / f"fuzz_{i:03d}.lambdas"
            lf.write_text(build_synthetic_model(rng, i + 1, all_classes=False), encoding="utf-8")
            bdir = fuzz_dir / f"bundle_{i:03d}"
            ireq = fuzz_dir / f"imp_{i:03d}.json"
            ireq.write_text(json.dumps({
                "lambdas": str(lf),
                "outputDirectory": str(bdir),
                "defaults": {"outputformat": "cloglog", "doclamp": True},
            }), encoding="utf-8")
            subprocess.run([java, "-Xmx256m", "-jar", str(matrix_jar), "model-import", str(ireq)],
                           check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
            mid = f"fuzz_{i:03d}"
            fuzz_bundles.append({"id": mid, "package": str(bdir)})
            fuzz_ref_models[mid] = (lf, IndependentLambdasModel(lf))

        fuzz_out = root / "fuzz_matrix_out"
        fuzz_req = root / "fuzz_matrix_req.json"
        fuzz_req.write_text(json.dumps({
            "schemaVersion": 1,
            "outputDirectory": str(fuzz_out),
            "memoryBudgetMiB": 256,
            "parallelism": 4,
            "outputScale": "cloglog",
            "scenarios": [{"id": "s1", "layers": layer_tifs}],
            "models": fuzz_bundles,
            "products": [{"id": "cont", "kind": "continuous", "statistic": "mean", "codec": "deflate", "predictor": 3}],
        }), encoding="utf-8")
        fuzz_res = subprocess.run([java, "-Xmx256m", "-jar", str(matrix_jar), "matrix-project", str(fuzz_req)],
                                  check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        artifacts = json.loads(fuzz_res.stdout)["result"]["artifacts"]

        max_fuzz_abs_ref = 0.0
        max_fuzz_ulp_ref = 0
        total_fuzz_bit_diff_orig = 0
        orig_checked_fuzz = 0
        fuzz_digests = []
        for idx, art in enumerate(artifacts):
            mid = art["modelId"]
            lf, rmodel = fuzz_ref_models[mid]
            with rasterio.open(art["path"]) as ds:
                m = ds.read(1, masked=True)
                t_arr, t_valid = m.data, ~m.mask
            ref_arr, _ = rmodel.evaluate_block(arrays, valid_mask, output_scale="cloglog", do_clamp=True)
            assert int(np.sum(t_valid != valid_mask)) == 0
            diff = float(np.max(np.abs(t_arr[valid_mask].astype(np.float64) - ref_arr[valid_mask].astype(np.float64))))
            ulp = int(np.max(np.abs(
                t_arr[valid_mask].view(np.int32).astype(np.int64)
                - ref_arr[valid_mask].view(np.int32).astype(np.int64)
            )))
            max_fuzz_abs_ref = max(max_fuzz_abs_ref, diff)
            max_fuzz_ulp_ref = max(max_fuzz_ulp_ref, ulp)
            fuzz_digests.append(hashlib.sha256(t_arr.astype("<f4").tobytes()).hexdigest())

            # Cross-check first 10 fuzz models directly against Official MaxEnt 3.4.4 bit-for-bit
            if idx < min(10, fuzz_models):
                omxe = fuzz_dir / f"orig_{mid}.mxe"
                subprocess.run(
                    [java, "-Djava.awt.headless=true", "-Xmx256m", "-cp", str(orig_jar),
                     "density.Project", str(lf), str(bil_dir), str(omxe),
                     "visible=false", "writeclampgrid=false", "outputformat=cloglog", "doclamp=true"],
                    check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                )
                o_arr, o_valid = read_mxe(omxe)
                assert int(np.sum(o_valid != t_valid)) == 0
                total_fuzz_bit_diff_orig += int(np.sum(
                    o_arr[o_valid].view(np.uint32) != t_arr[t_valid].view(np.uint32)
                ))
                orig_checked_fuzz += 1

        combined_digest = hashlib.sha256(
            "".join([c["float32_raw_sha256"] for c in scale_checks] + fuzz_digests).encode("ascii")
        ).hexdigest()

        passed = (
            all(c["passed"] for c in scale_checks)
            and total_fuzz_bit_diff_orig == 0
            and max_fuzz_abs_ref < 1e-5
        )
        return {
            "platform": sys.platform,
            "scale_checks": scale_checks,
            "fuzz_summary": {
                "models_tested_vs_numpy": fuzz_models,
                "models_tested_bit_exact_vs_official_344": orig_checked_fuzz,
                "total_cells_per_model": int(valid_mask.sum()),
                "total_bit_diffs_vs_official_344": total_fuzz_bit_diff_orig,
                "max_abs_diff_vs_independent_numpy": max_fuzz_abs_ref,
                "max_ulp_diff_vs_independent_numpy": max_fuzz_ulp_ref,
            },
            "cross_platform_combined_sha256": combined_digest,
            "passed": passed,
        }
    finally:
        tmp_ctx.cleanup()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default=shutil.which("java") or "java")
    parser.add_argument("--orig-jar", type=Path, default=DEFAULT_ORIG_JAR)
    parser.add_argument("--matrix-jar", type=Path, default=DEFAULT_MATRIX_JAR)
    parser.add_argument("--engine-jar", type=Path, default=DEFAULT_ENGINE_JAR)
    parser.add_argument("--fuzz-models", type=int, default=50)
    parser.add_argument("--scratch", type=Path, default=None)
    parser.add_argument("--json-out", type=Path, default=None)
    args = parser.parse_args()

    report = run_verify(
        args.java,
        args.orig_jar.resolve(strict=True),
        args.matrix_jar.resolve(strict=True),
        args.engine_jar.resolve(strict=True),
        args.fuzz_models,
        args.scratch,
    )
    if args.json_out:
        args.json_out.parent.mkdir(parents=True, exist_ok=True)
        args.json_out.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, indent=2))
    if not report["passed"]:
        sys.exit(1)


if __name__ == "__main__":
    main()
