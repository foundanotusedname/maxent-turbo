"""Exercise full-size streaming and validate every synthetic output cell."""

from __future__ import annotations

import os
from pathlib import Path
import tempfile
import time

import numpy as np
import rasterio
from rasterio.transform import from_origin

from common import pin_cores, write_json
from process_stats import ProcessStats
from raster_audit import row_windows


def make_samples(width: int, window):
    rows = np.arange(int(window.row_off), int(window.row_off + window.height), dtype=np.int64)[:, None]
    cols = np.arange(width, dtype=np.int64)[None, :]
    source = np.where((rows + cols) % 29 == 0, -9999, ((rows % 13 + cols % 23) % 2))
    return source.astype(np.float32)


def write_source(path: Path, width: int, height: int) -> None:
    transform = from_origin(-180, 90, 360 / width, 180 / height)
    with rasterio.open(path, "w", driver="GTiff", width=width, height=height, count=1, dtype="float32",
                       nodata=-9999, crs="EPSG:4326", transform=transform, compress="deflate", predictor=3,
                       zlevel=1, blockysize=32, BIGTIFF="IF_SAFER") as out:
        for window in row_windows(width, height, max_cells=max(width * 32, 500_000)):
            out.write(make_samples(width, window), 1, window=window)


def verify(path: Path, width: int, height: int, binary: bool) -> dict:
    started = time.perf_counter()
    missing = 0
    with rasterio.open(path) as product:
        if (product.width, product.height, product.crs.to_epsg()) != (width, height, 4326):
            raise ValueError(f"Wrong product geometry: {path}")
        expected_dtype, expected_nodata = ("uint8", 255) if binary else ("float32", -9999)
        if product.dtypes[0] != expected_dtype or product.nodata != expected_nodata:
            raise ValueError(f"Wrong storage type or NoData: {path}")
        for window in row_windows(width, height, max_cells=max(width * 32, 500_000)):
            source = make_samples(width, window)
            absent = source == -9999
            observed = product.read(1, window=window)
            expected = np.where(absent, 255, source).astype(np.uint8) if binary else np.where(
                absent, np.float32(-9999), np.where(source == 0, np.float32(.5), np.float32(np.exp(.5) / 2)))
            if not np.array_equal(observed, expected):
                raise ValueError(f"Prediction mismatch in {path} starting at row {window.row_off}")
            missing += int(np.count_nonzero(absent))
    return {"path": path.as_posix(), "width": width, "height": height, "missingCells": missing,
            "valuesCompared": width * height, "verificationSeconds": time.perf_counter() - started}


def run_scale(args, manifest: dict) -> None:
    from acceptance import run_cli

    pin_cores(args.physical_cores)
    evidence = args.output.resolve()
    evidence.mkdir(parents=True, exist_ok=False)
    storage = (args.scratch or Path(manifest["scratch"])).resolve()
    data = Path(manifest["dataRoot"]).resolve()
    if storage.is_relative_to(data) or data.is_relative_to(storage) or evidence.is_relative_to(data):
        raise ValueError("Scale-test paths must be separate from the real pipeline")
    storage.mkdir(parents=True, exist_ok=True)
    root = Path(tempfile.mkdtemp(prefix="matrix-scale-", dir=storage))
    weights = root / "scale.lambdas"
    weights.write_text("v, 0.5, 0, 1\nlinearPredictorNormalizer, 0\ndensityNormalizer, 2\n"
                       "numBackgroundPoints, 1024\nentropy, 0\n", encoding="ascii")
    archive = root / "model"
    request_path = evidence / "import.json"
    write_json(request_path, {"lambdas": weights.as_posix(), "outputDirectory": archive.as_posix()})
    run_cli(args.jar, "model-import", request_path, evidence / "logs/import")
    model_count = args.stress_model_count
    dims = [*manifest["synthetic"]["fixtures"], manifest["synthetic"]["global"]] if model_count == 1 else [[500, 500]]
    report = {"status": "running", "scratch": root.as_posix(), "memoryBudgetMiB": args.memory,
              "modelIdsPerScenario": model_count, "cases": []}
    try:
        for width, height in dims:
            case = f"{width}x{height}"
            if args.scale_sources is None:
                source = root / f"input-{case}.tif"
                print(f"Generating full source grid {case}", flush=True)
                write_source(source, width, height)
            else:
                source = (args.scale_sources / f"input-{case}.tif").resolve(strict=True)
            request = {"schemaVersion": 1, "outputDirectory": (root / case).as_posix(), "outputScale": "raw",
                       "parallelism": args.parallelism, "memoryBudgetMiB": args.memory,
                       "scenarios": [{"id": case, "layers": {"v": source.as_posix()}}],
                       "models": [{"id": f"scale-{i + 1}", "package": archive.as_posix()} for i in range(model_count)],
                       "products": [{"id": "continuous", "kind": "continuous", "predictor": 3,
                                     "forceBigTiff": width * height > 100_000_000},
                                    {"id": "binary", "kind": "binary", "threshold": {"value": .6, "scale": "raw"}}]}
            if model_count > 1:
                request["products"] = [request["products"][1]]
            file = evidence / (case + ".json")
            write_json(file, request)
            usage = ProcessStats(os.getpid(), interval=.25)
            with usage:
                result = run_cli(args.jar, "matrix-project", file, evidence / "logs" / case)
            audited = [verify(Path(product["path"]), width, height, product["kind"] == "binary") for product in result["artifacts"]]
            measured = usage.result(args.physical_cores)
            shared = all(item["uniqueNativeBlocks"] == item["decodedNativeBlocks"] for item in result["scenarios"])
            if not shared:
                raise ValueError("Scale test repeated a native input block decode")
            peak = measured.get("peakConcurrentWorkingSetBytes")
            budget = args.memory * 2**20
            record = {"grid": case, "resources": measured, "peakWithinBudget": peak is not None and peak <= budget,
                      "products": audited, "engine": result}
            report["cases"].append(record)
            write_json(evidence / "report.json", report)
            print(f"Verified every cell of {len(audited)} products at {case}", flush=True)
        report["status"] = "completed" if all(case["peakWithinBudget"] for case in report["cases"]) else "resource-gate-unmet"
    except (Exception, KeyboardInterrupt) as error:
        report["status"] = "failed"
        report["error"] = str(error)
        raise
    finally:
        write_json(evidence / "report.json", report)
