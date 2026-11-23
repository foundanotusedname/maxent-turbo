"""Run the original MaxEnt pipeline against a frozen climate/model manifest."""

from __future__ import annotations

import argparse
from collections import defaultdict
import csv
import importlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time

from common import check_identity, cpu_layout, identity, pin_cores, read_json, sha256_file, write_json
from mxe import native_products, source_to_mxe
from process_stats import ProcessStats
from raster_audit import compare_raster


def read_inventory(path: Path) -> list[dict]:
    with path.open(encoding="utf-8-sig", newline="") as handle:
        return list(csv.DictReader(handle))


def data_selection(manifest: dict, key: str) -> tuple[list[dict], list[dict]]:
    selection = manifest["datasets"].get(key)
    if selection is None:
        raise ValueError(f"Dataset {key} is missing from this manifest")
    models = {model["id"]: model for model in manifest["models"]}
    scenarios = {scenario["id"]: scenario for scenario in manifest["scenarios"]}
    return [scenarios[id_] for id_ in selection["scenarios"]], [models[id_] for id_ in selection["models"]]


def verify_inputs(records: list[dict]) -> int:
    unique = {record["path"]: record for record in records}
    for record in unique.values():
        check_identity(record)
    return sum(record["bytes"] for record in unique.values())


def audited_tiffs(root: Path, scenario: dict, models: list[dict]) -> list[dict]:
    products = []
    geometry = next(iter(scenario["layers"].values()))
    for model in models:
        identifier = model["id"]
        for suffix in ("mean", "std", "binary"):
            path = root / "species" / identifier / f"{identifier}_{scenario['id']}_{suffix}_uint16.tif"
            record = compare_raster(path, binary=suffix == "binary")
            if (record["width"], record["height"], record["dtype"], record["noData"], record["epsg"]) != (
                    geometry["width"], geometry["height"], "uint16", 65535, geometry["epsg"]):
                raise ValueError(f"Invalid original product metadata: {path}")
            record.update(identity(path), scenario=scenario["id"], model=identifier, product=suffix)
            products.append(record)
    return products


def install_timing_wrappers(legacy) -> dict:
    phases = defaultdict(float)
    for method, phase in (
            ("prepare_environment_dir", "stageAsciiSeconds"),
            ("prime_environment_cache", "cacheAndFirstProjectionSeconds"),
            ("finalize_species", "aggregateAndCompressSeconds"),
            ("merge_summary_tables", "summarySeconds")):
        original = getattr(legacy, method)

        def measured(*args, original=original, phase=phase, **kwargs):
            before = time.perf_counter()
            try:
                return original(*args, **kwargs)
            finally:
                phases[phase] += time.perf_counter() - before

        setattr(legacy, method, measured)
    return phases


def verify_scenario(scenario: dict) -> int:
    layers = list(scenario["layers"].values())
    return verify_inputs([*layers, *(sidecar for record in layers for sidecar in record["sidecars"])])


def run_uint16_baseline(args, manifest: dict, scenarios: list[dict], models: list[dict], destination: Path, report: dict) -> None:
    # Disable bytecode emission before importing the source pipeline. It remains read-only.
    sys.dont_write_bytecode = True
    sys.path.insert(0, str(Path(manifest["legacy"]["script"]["path"]).parent))
    legacy = importlib.import_module("project_future_uint16_batch")
    cfg, _ = legacy.load_config(manifest["legacy"]["config"]["path"])
    cfg = legacy.with_java_xmx(cfg, args.java_xmx)
    phases = install_timing_wrappers(legacy)
    products, intervals = report["products"], report["scenarios"]
    serialized = destination / "run.json"
    jobs = [legacy.ModelJob(model["id"], Path(model["directory"]), [Path(member["weights"]["path"]) for member in model["members"]]) for model in models]
    workers = 1 if args.mode == "legacy-serial" else args.workers
    report["requestedWorkers"] = workers
    report["javaOptions"] = cfg["maxent"]["java_options"]
    for scenario in scenarios:
        staging_cells = sum(layer["width"] * layer["height"] for layer in scenario["layers"].values())
        scratch_minimum = staging_cells * 18 + 4 * 1024**3
        available = shutil.disk_usage(report["scratch"]).free
        if available < scratch_minimum:
            raise ValueError(f"Scratch has {available} bytes before {scenario['id']}; staging estimate is {scratch_minimum}")
        phases.clear()
        case_started = time.perf_counter()
        case = {"id": scenario["id"], "status": "running"}
        intervals.append(case)
        write_json(serialized, report)
        case["inputBytesVerified"] = verify_scenario(scenario)
        case["inputVerificationSeconds"] = time.perf_counter() - case_started
        layers_by_index = {int(name[3:]): Path(record["path"]) for name, record in sorted(scenario["layers"].items())}
        climate = legacy.ClimateSet(scenario["group"], scenario["period"], scenario["model"], scenario["scenario"], scenario["id"], layers_by_index)
        pipeline_started = time.perf_counter()
        legacy.process_scenario(cfg=cfg, root=Path(report["scratch"]), scenario=climate, jobs=jobs,
                                paths={"input_dir": Path(report["scratch"]) / "inputs"},
                                output_root=Path(report["scratch"]) / "outputs", temp_root=Path(report["scratch"]) / "temp",
                                workers=workers, overwrite=False, keep_temp=args.keep_temp,
                                delete_env_ascii_after=not args.keep_temp)
        case["wallPipelineSeconds"] = time.perf_counter() - pipeline_started
        root = Path(report["scratch"]) / "outputs" / climate.period / climate.scenario / climate.model
        rows = read_inventory(root / "summaries/run_report.csv")
        failures = [row for row in rows if row["status"] != "projected"]
        case["originalRows"] = rows
        case["phases"] = dict(phases)
        if failures or {row["species_slug"] for row in rows} != {model["id"] for model in models}:
            raise ValueError(f"Original pipeline did not finish the requested dataset: {failures[:3]}")
        case["sumMemberProjectionSeconds"] = sum(float(row["projection_seconds"]) for row in rows)
        validation_started = time.perf_counter()
        products.extend(audited_tiffs(root, scenario, models))
        case["validationSeconds"] = time.perf_counter() - validation_started
        case["wallEndToEndSeconds"] = time.perf_counter() - case_started
        case["status"] = "completed"
        write_json(serialized, report)
        write_json(destination / "products.json", {"products": products})


def run_native_baseline(args, manifest: dict, scenarios: list[dict], models: list[dict], destination: Path, report: dict) -> None:
    scratch = Path(report["scratch"])
    release = manifest["legacy"]["jar"]["path"]
    report["javaOptions"] = ["-Djava.awt.headless=true", f"-Xmx{args.java_xmx}"]
    for scenario in scenarios:
        start = time.perf_counter()
        case = {"id": scenario["id"], "status": "running", "inputs": [], "projections": []}
        report["scenarios"].append(case)
        write_json(destination / "run.json", report)
        case["inputBytesVerified"] = verify_scenario(scenario)
        case["inputVerificationSeconds"] = time.perf_counter() - start
        geometry = next(iter(scenario["layers"].values()))
        with tempfile.TemporaryDirectory(prefix="oracle-", dir=scratch) as staging:
            staged = Path(staging)
            inputs = staged / "inputs"
            inputs.mkdir()
            for name, layer in sorted(scenario["layers"].items()):
                before = time.perf_counter()
                target = inputs / f"{name}.mxe"
                source_to_mxe(Path(layer["path"]), target, geometry)
                case["inputs"].append({"name": name, "bytes": target.stat().st_size, "seconds": time.perf_counter() - before})
            for model in models:
                model_id = model["id"]
                threshold = model["legacyThreshold"]
                if threshold is None:
                    raise ValueError(f"Native P10 reference requires a frozen threshold: {model_id}")
                raw_mxe = []
                for member in model["members"]:
                    output = staged / f"{member['id']}.mxe"
                    log = destination / "logs" / scenario["id"] / f"{model_id}-{member['id']}.log"
                    log.parent.mkdir(parents=True, exist_ok=True)
                    command = ["java", *report["javaOptions"], "-cp", release, "density.Project",
                               member["weights"]["path"], str(inputs), str(output), "visible=false", "warnings=false", 
                               "cache=false", "outputformat=cloglog", "doclamp=true", "extrapolate=true", "writeclampgrid=false"]
                    before = time.perf_counter()
                    with log.open("wb") as log_file:
                        subprocess.run(command, cwd=staged, stdout=log_file, stderr=subprocess.STDOUT, check=True)
                    case["projections"].append({"model": model_id, "member": member["id"], "command": command,
                                                "path": log.as_posix(), "seconds": time.perf_counter() - before})
                    raw_mxe.append(output)
                products = scratch / "outputs" / scenario["id"] / model_id
                products.mkdir(parents=True, exist_ok=False)
                targets = {name: products / f"{name}.tif" for name in ("mean", "std", "binary")}
                native_products(raw_mxe, targets, geometry, threshold["value"])
                for name, path in targets.items():
                    record = compare_raster(path, binary=name == "binary")
                    record.update(identity(path), scenario=scenario["id"], model=model_id, product=name)
                    report["products"].append(record)
                for path in raw_mxe:
                    path.unlink()
        case["status"] = "completed"
        case["wallEndToEndSeconds"] = time.perf_counter() - start
        write_json(destination / "run.json", report)
        write_json(destination / "products.json", {"products": report["products"]})


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--dataset", default="real-one")
    parser.add_argument("--mode", choices=("legacy-serial", "legacy-production", "legacy-float32"), required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--workers", type=int, default=8)
    parser.add_argument("--physical-cores", type=int)
    parser.add_argument("--java-xmx", default="2g")
    parser.add_argument("--keep-temp", action="store_true")
    args = parser.parse_args()
    start = time.perf_counter()
    manifest = read_json(args.manifest)
    if manifest.get("schemaVersion") != 1:
        raise ValueError("Unknown manifest schema")
    if args.workers < 1 or (args.physical_cores is not None and args.physical_cores < 1):
        raise ValueError("Worker/core counts must be positive")
    scenarios, models = data_selection(manifest, args.dataset)
    data = Path(manifest["dataRoot"]).resolve(strict=True)
    scratch = Path(manifest["scratch"]).resolve()
    destination = args.output.resolve()
    if scratch.is_relative_to(data) or destination.is_relative_to(data) or data.is_relative_to(scratch):
        raise ValueError("Benchmark storage must be outside the source data tree")
    if args.physical_cores:
        pin_cores(args.physical_cores)
    destination.mkdir(parents=True, exist_ok=False)
    scratch.mkdir(parents=True, exist_ok=True)
    largest = max(sum(rec["width"] * rec["height"] for rec in scenario["layers"].values()) for scenario in scenarios)
    estimated = largest * 18 + 4 * 1024**3
    free = shutil.disk_usage(scratch).free
    if free < estimated:
        raise ValueError(f"Scratch needs approximately {estimated} bytes for the original stage, with {free} available: {scratch}")
    run_root = Path(tempfile.mkdtemp(prefix=f"{args.mode}-{args.dataset}-", dir=scratch))
    report = {"schemaVersion": 1, "status": "running", "manifest": args.manifest.resolve().as_posix(),
              "manifestSha256": sha256_file(args.manifest), "dataset": args.dataset, "mode": args.mode,
              "scratch": run_root.as_posix(), "cache": "cold-project-stage", "cpu": cpu_layout(),
              "scenarios": [], "products": [], "workItems": len(models) * len(scenarios),
              "memberWorkItems": sum(len(model["members"]) for model in models) * len(scenarios)}
    serialized = destination / "run.json"
    write_json(serialized, report)
    print(f"Scratch: {run_root}", flush=True)
    statistics = ProcessStats(os.getpid())
    try:
        with statistics:
            asset_started = time.perf_counter()
            records = [*manifest["legacy"].values()]
            records.extend(model["results"] for model in models)
            records.extend(member["weights"] for model in models for member in model["members"])
            report["assetBytesVerified"] = verify_inputs(records)
            report["assetVerificationSeconds"] = time.perf_counter() - asset_started
            compute = run_native_baseline if args.mode == "legacy-float32" else run_uint16_baseline
            compute(args, manifest, scenarios, models, destination, report)
        report["status"] = "completed"
    except (Exception, KeyboardInterrupt) as error:
        report["status"] = "failed"
        report["error"] = str(error)
        raise
    finally:
        report["wallEndToEndSeconds"] = time.perf_counter() - start
        report["resources"] = statistics.result(args.physical_cores)
        write_json(serialized, report)
    print(f"Complete: {serialized}, {report['wallEndToEndSeconds']:.3f} s", flush=True)


if __name__ == "__main__":
    main()
