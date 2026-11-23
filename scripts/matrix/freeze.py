"""Freeze the real datasets without altering the climate or model directories."""

from __future__ import annotations

import argparse
import csv
import itertools
import math
import os
from pathlib import Path
import platform
import re
import shutil
import time

import numpy as np
import rasterio
import yaml

from common import command_version, cpu_layout, identity, lookup_rscript, sha256_file, write_json


THRESHOLD_COLUMN = "10 percentile training presence Cloglog threshold"
VARIABLE = re.compile(r"bio[0-9]{2}")


def climate_groups(index: Path, variables: set[str]) -> list[dict]:
    groups = {}
    with index.open(encoding="utf-8-sig", newline="") as handle:
        for row in csv.DictReader(handle):
            variable = f"bio{int(row['bio']):02d}"
            if variable not in variables:
                continue
            group, period, model, scenario = key = tuple(row[field] for field in ("group", "period", "model", "scenario"))
            record = groups.setdefault(key, {
                "id": re.sub(r"[^A-Za-z0-9]+", "_", "_".join(key)).strip("_"),
                "group": group, "period": period, "model": model, "scenario": scenario, "layers": {},
            })
            if variable in record["layers"]:
                raise ValueError(f"Duplicate variable {variable} for {key}")
            record["layers"][variable] = row["path"]
    for key, record in groups.items():
        missing = variables - record["layers"].keys()
        if missing:
            raise ValueError(f"Missing layers for {key}: {sorted(missing)}")
    ordered = [groups[key] for key in sorted(groups)]
    if len({record["id"] for record in ordered}) != len(ordered):
        raise ValueError("Scenario identifiers collide after normalization")
    return ordered


def describe_raster(path: Path) -> dict:
    record = identity(path)
    with rasterio.open(path) as source:
        if source.count != 1:
            raise ValueError(f"Expected one band: {path}")
        nodata = source.nodata
        if nodata is not None and not math.isfinite(nodata):
            nodata = str(nodata)
        record.update({
            "width": source.width, "height": source.height,
            "transform": list(source.transform)[:6],
            "bounds": list(source.bounds), "epsg": source.crs.to_epsg() if source.crs else None,
            "dtype": source.dtypes[0], "noData": nodata,
            "blockShape": list(source.block_shapes[0]), "compression": source.compression.value if source.compression else "none",
            "pixelReference": source.tags().get("AREA_OR_POINT", "Area"),
            "maskFlags": [flag.name for flag in source.mask_flag_enums[0]],
        })
        # GDAL may use a sidecar as an authoritative part of the input surface.
        record["sidecars"] = [identity(Path(name)) for name in sorted(source.files) if Path(name).resolve() != path.resolve()]
    return record


def member_profile(path: Path) -> dict:
    used, numeric = set(), set()
    active = 0
    with path.open(encoding="utf-8-sig", newline="") as handle:
        for line in handle:
            fields = line.rstrip().split(", ")
            if len(fields) < 4:
                continue
            names = set(VARIABLE.findall(fields[0]))
            used.update(names)
            if float(fields[1]) != 0.0:
                active += 1
                numeric.update(names)
    return {"path": path, "variables": sorted(used), "activeVariables": sorted(numeric), "activeFeatures": active}


def model_groups(folder: Path) -> list[dict]:
    models = []
    for directory in sorted(path for path in folder.iterdir() if path.is_dir()):
        members = sorted(directory.glob(f"{directory.name}_*.lambdas"))
        table = directory / "maxentResults.csv"
        if len(members) != 3 or not table.is_file():
            continue
        models.append({"id": directory.name, "source": directory, "members": [member_profile(path) for path in members], "table": table})
    return models


def describe_model(record: dict) -> dict:
    members = []
    for index, member in enumerate(record["members"]):
        path = member["path"]
        entry = {key: value for key, value in member.items() if key != "path"}
        entry.update({"id": f"rep-{index}", "weights": identity(path)})
        omission = path.with_name(f"{path.stem}_omission.csv")
        if omission.is_file():
            entry["omission"] = identity(omission)
        members.append(entry)
    table = record["table"]
    with table.open(encoding="utf-8-sig", newline="") as handle:
        rows = list(csv.DictReader(handle))
    if not rows:
        raise ValueError(f"Empty results table: {table}")
    row_index = next((index for index, row in enumerate(rows) if row.get("Species", "").endswith("(average)")), 0)
    value = rows[row_index].get(THRESHOLD_COLUMN, "")
    threshold = None
    if value.strip().lower() not in {"", "na", "nan"}:
        threshold = {"text": value, "value": float(value), "row": row_index + 2, "column": THRESHOLD_COLUMN}
        if not math.isfinite(threshold["value"]):
            raise ValueError(f"Nonfinite threshold: {table}")
    return {"id": record["id"], "directory": record["source"].as_posix(), "members": members,
            "results": identity(table), "legacyThreshold": threshold}


def choose_subset(models: list[dict], future: list[dict]) -> dict:
    models = sorted(models, key=lambda record: (sum(member["activeFeatures"] for member in record["members"]), record["id"]))
    chosen = []
    if len(models) < 16:
        chosen = models
    else:
        for part in range(4):
            group = models[part * len(models) // 4:(part + 1) * len(models) // 4]
            variable_sets = {record["id"]: set().union(*(set(entry["activeVariables"]) for entry in record["members"])) for record in group}
            candidates = [group.pop(len(group) // 2)]
            while len(candidates) < 4:
                def distance(record):
                    variables = variable_sets[record["id"]]
                    return min(len(variables ^ variable_sets[selected["id"]]) for selected in candidates)
                best = max(group, key=distance)
                candidates.append(best)
                group.remove(best)
            chosen.extend(candidates)
    scenario_ids, seen_gcms = [], set()
    for _, group in itertools.groupby(future, key=lambda record: (record["period"], record["scenario"])):
        options = list(group)
        selection = next((record for record in options if record["model"] not in seen_gcms), options[0])
        scenario_ids.append(selection["id"])
        seen_gcms.add(selection["model"])
    return {"models": sorted(record["id"] for record in chosen), "scenarios": scenario_ids}


def work_volume(path: Path) -> tuple[Path, int]:
    current = path
    while not current.exists():
        current = current.parent
    return current, shutil.disk_usage(current).free


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data-root", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--scratch", type=Path, default=Path(os.environ.get("MAXENT_MATRIX_SCRATCH", "analysis/matrix/scratch")))
    parser.add_argument("--dataset", choices=("real-one", "real-full"), default="real-full")
    args = parser.parse_args()
    start = time.perf_counter()
    data = args.data_root.resolve(strict=True)
    scratch = args.scratch.resolve()
    output = args.output.resolve()
    if scratch.is_relative_to(data) or output.is_relative_to(data):
        raise ValueError("Evidence and scratch must be outside the source data directory")
    project = data / "sdm_climate_pipeline"
    config = project / "config/maxent_climate.yml"
    with config.open(encoding="utf-8") as handle:
        settings = yaml.safe_load(handle)
    index = Path(settings["climate"]["ready_index_csv"])
    folder = project / settings["paths"]["model_dir"]
    variables = {f"bio{int(value):02d}" for value in settings["climate"]["predictors"]}
    groups = climate_groups(index, variables)
    models = model_groups(folder)
    future = sorted((record for record in groups if record["group"] == "future"),
                    key=lambda record: (record["period"], record["scenario"], record["model"]))
    if not future or not models:
        raise ValueError("Expected at least one future scenario and model")
    first = next((item for item in models if variables <= set(item["members"][0]["variables"])), None)
    if first is None:
        raise ValueError("Original cache warm-up requires a member covering all staged layers")
    datasets = {"real-one": {"scenarios": [future[0]["id"]], "models": [first["id"]]}}
    if args.dataset == "real-one":
        groups, models = future[:1], [first]
    else:
        datasets.update({"real-full": {"scenarios": [record["id"] for record in future], "models": [record["id"] for record in models]},
                         "real-subset": choose_subset(models, future)})
    layer_bytes = 0
    meta_seconds = 0.0
    seen_layers = {}
    for record in groups:
        print(f"Freeze {record['id']}", flush=True)
        for variable, source in sorted(record["layers"].items()):
            path = Path(source).resolve(strict=True)
            if path not in seen_layers:
                before = time.perf_counter()
                seen_layers[path] = describe_raster(path)
                meta_seconds += time.perf_counter() - before
                layer_bytes += seen_layers[path]["bytes"]
            record["layers"][variable] = seen_layers[path]
    models = [describe_model(record) for record in models]
    script = project / "scripts/project_future_uint16_batch.py"
    jar = Path(settings["maxent"]["jar_path"])
    payload = {"schemaVersion": 1, "dataRoot": data.as_posix(), "scratch": scratch.as_posix(),
               "legacy": {"config": identity(config), "climateIndex": identity(index), "jar": identity(jar),
                          "script": identity(script), "common": identity(script.with_name("maxent_common.py"))},
               "scenarios": groups, "models": models, "datasets": datasets,
               "synthetic": {"fixtures": [[500, 500], [29, 257], [79, 10007], [10007, 79]], "global": [43200, 21600]}}
    path = output / "manifest.json"
    write_json(path, payload)
    rscript = lookup_rscript()
    r_terra = command_version([rscript, "--vanilla", "--slave", "-e", "cat(R.version.string, ' terra ', as.character(packageVersion('terra')))"]) if rscript else None
    volume, free = work_volume(scratch)
    largest_scenario = max(sum(layer["width"] * layer["height"] for layer in record["layers"].values()) for record in groups)
    # Budget 18 ASCII bytes per source cell and leave space for compression caches and projections.
    cold_minimum = largest_scenario * 18 + 4 * 1024**3
    preflight = {"manifestSha256": sha256_file(path), "shaAndRasterMetadataSeconds": meta_seconds, "inputBytes": layer_bytes,
                 "totalSeconds": time.perf_counter() - start, "scratchAvailableBytes": free, "scratchVolume": volume.as_posix(),
                 "baselineScratchEstimateBytes": cold_minimum, "scratchPassesEstimate": free >= cold_minimum,
                 "host": platform.platform(), "python": platform.python_version(), "java": command_version(["java", "-version"]),
                 "rasterio": rasterio.__version__, "gdal": rasterio.__gdal_version__, "numpy": np.__version__,
                 "rscript": rscript, "terra": r_terra, "cpu": cpu_layout()}
    write_json(output / "preflight.json", preflight)
    print(f"Manifest: {path} ({len(groups)} scenarios, {len(models)} models); SHA-256 {preflight['manifestSha256']}", flush=True)


if __name__ == "__main__":
    main()
