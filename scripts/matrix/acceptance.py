"""Run and independently verify a MaxEnt matrix projection against frozen inputs."""

from __future__ import annotations

import argparse
import math
import os
from pathlib import Path
import subprocess
import tempfile
import time

from baseline import data_selection
from common import cpu_layout, lookup_rscript, pin_cores, read_json, sha256_file, write_json
from process_stats import ProcessStats
from raster_audit import compare_raster

ROOT = Path(__file__).resolve().parents[2]


def run_cli(jar: Path, command: str, argument: Path, logs: Path) -> dict:
    logs.parent.mkdir(parents=True, exist_ok=True)
    with logs.with_suffix(".stdout.json").open("wb") as response, logs.with_suffix(".stderr.log").open("wb") as errors:
        exit_code = subprocess.call(["java", "-Djava.awt.headless=true", "-jar", str(jar), command, str(argument)],
                                    cwd=ROOT, stdout=response, stderr=errors)
    envelope = read_json(logs.with_suffix(".stdout.json"))
    if exit_code or not envelope.get("ok"):
        raise RuntimeError(f"{command} failed ({exit_code}): {envelope.get('error')}. See {logs}")
    return envelope["result"]


def products(profile: str, binary_level: int) -> list[dict]:
    float_predictor = 2 if profile == "legacy-uint16" else 3
    return [
        {"id": "mean", "kind": "continuous", "statistic": "mean", "codec": "deflate", "predictor": float_predictor},
        {"id": "std", "kind": "continuous", "statistic": "std", "codec": "deflate", "predictor": float_predictor},
        {"id": "binary", "kind": "binary", "statistic": "mean", "codec": "deflate", "level": binary_level,
         "threshold": {"rule": "training_presence_p10", "scope": "species-average", "scale": "cloglog"}},
    ]


def prepare(args, scenarios: list[dict], models: list[dict], scratch: Path, evidence: Path) -> Path:
    selected = []
    for model in models:
        package = scratch / "packages" / model["id"]
        import_json = evidence / "requests" / (model["id"] + ".json")
        write_json(import_json, {"sourceDirectory": model["directory"], "speciesId": model["id"],
                                 "outputDirectory": package.as_posix(), "defaults": {"outputformat": "cloglog"}})
        archived = run_cli(args.jar, "model-import", import_json, evidence / "logs/models" / model["id"])
        if archived["id"] != model["id"]:
            raise ValueError(f"Imported different species: {model['id']}")
        selected.append({"id": model["id"], "package": package.as_posix(),
                         "members": [member["id"] for member in model["members"]],
                         "reducer": "pipeline-float32-v1"})

    climate_layers = []
    for scenario in scenarios:
        item = {"id": scenario["id"], "layers": {name: value["path"] for name, value in scenario["layers"].items()}}
        if args.profile == "legacy-uint16" and scenario["group"] == "future":
            item["legacyPath"] = "/".join(scenario[key] for key in ("period", "scenario", "model"))
        climate_layers.append(item)
    request = {"schemaVersion": 1, "outputDirectory": (scratch / "outputs").as_posix(),
               "parallelism": args.parallelism, "memoryBudgetMiB": args.memory, "outputScale": "cloglog",
               "productProfile": args.profile, "models": selected, "scenarios": climate_layers,
               "products": products(args.profile, args.binary_deflate_level)}
    if args.source_seals is not None:
        request["sourceSealDirectory"] = args.source_seals.resolve(strict=True).as_posix()
    path = evidence / "request.json"
    write_json(path, request)
    return path


def terra_audit(path: Path, comparison: Path | None, binary: bool) -> dict:
    rscript = lookup_rscript()
    if rscript is None:
        raise RuntimeError("Rscript with terra is required for --terra")
    started = time.perf_counter()
    output = subprocess.check_output([rscript, "--vanilla", str(Path(__file__).with_name("check_terra.R")),
                                      str(path), str(comparison) if comparison else "-", "binary" if binary else "continuous"],
                                     text=True, encoding="utf-8")
    result = {}
    for line in output.splitlines():
        name, value = line.split("=", 1)
        result[name] = int(value) if value.isdecimal() else value
    result["auditSeconds"] = time.perf_counter() - started
    return result


def compare_products(current: list[dict], oracle: dict | None, use_terra: bool) -> list[dict]:
    def key(record):
        return (record["scenarioId"], record["modelId"], record["productId"])

    reference = {} if oracle is None else {(item["scenario"], item["model"], item["product"]): Path(item["path"])
                                           for item in oracle["products"]}
    if oracle is not None:
        actual = {key(item) for item in current}
        if actual != reference.keys():
            raise ValueError(f"Comparison product sets differ: {sorted(actual ^ reference.keys())[:10]}")

    evidence = []
    for item in current:
        path = Path(item["path"])
        matched = reference.get(key(item))
        is_binary = item["kind"] == "binary"
        audit = compare_raster(path, matched, binary=is_binary,
                               require_nodata=matched is not None and (is_binary or item["sampleType"] == "UINT16"))
        if path.stat().st_size != item["bytes"] or sha256_file(path) != item["sha256"]:
            raise ValueError(f"Published GeoTIFF checksum mismatch: {path}")
        if use_terra:
            audit["terra"] = terra_audit(path, matched, is_binary)
            for field in ("validCells", "missingCells", "mismatchedValues", "mismatchedMasks"):
                if audit["terra"][field] != audit[field]:
                    raise ValueError(f"Raster readers disagree on {field}: {path}")
        evidence.append({**item, **audit})
        print(f"{item['scenarioId']} {item['modelId']} {item['productId']}: "
              f"{audit['mismatchedValues']} values / {audit['mismatchedMasks']} masks differ", flush=True)
    return evidence


def compare_legacy_summaries(reference: dict, scenarios: list[dict]) -> list[dict]:
    original = {(scenario["id"], row["species_slug"]): row
                for scenario in reference["scenarios"] for row in scenario["originalRows"]}
    differences = []
    for scene in scenarios:
        for summary in scene["legacySummaries"]:
            row = original.pop((scene["id"], summary["species_slug"]))
            for field, current in summary.items():
                if field in ("species_slug", "scenario_slug"):
                    continue
                reference_value = float(row[field])
                expected = reference_value if math.isfinite(reference_value) else None
                if expected != current:
                    differences.append({"scenario": scene["id"], "model": summary["species_slug"],
                                        "field": field, "observed": current, "reference": expected})
    for scenario, model in original:
        differences.append({"scenario": scenario, "model": model, "error": "missing summary"})
    return differences


def release_gates(report: dict, details: list[dict], memory: int) -> dict:
    def minimum(observed, required):
        return {"value": observed, "minimum": required, "passed": None if observed is None else observed >= required}

    def maximum(observed, required):
        return {"value": observed, "maximum": required, "passed": None if observed is None else observed <= required}

    native = report["profile"] == "native-float32"
    full = report["dataset"] == "real-full"
    continuous = [item["reduction"] for item in details if native and item["sampleType"] == "FLOAT32"]
    binary = [item["reduction"] for item in details if native and item["sampleType"] == "UINT8"]
    return {"dataset": report["dataset"], "manifestSha256": report["manifestSha256"],
            "sourceBlocksReadOnce": {"passed": report["sharedDecode"]},
            "referenceValuesAndMasks": {"passed": (report["matchingValues"] and report["matchingMasks"]
                and not report.get("legacySummaryDifferences")) if report["referenceCompared"] else None},
            "peakBytes": maximum(report["resources"].get("peakConcurrentWorkingSetBytes"), memory * 2**20),
            "openAndFirstWindowSeconds": maximum(max(item["firstOpenAndReadSeconds"] for item in details), 2),
            "continuousReductionMinimum": minimum(min(continuous, default=None), .9),
            "byteReductionMinimum": minimum(min(binary, default=None), .99),
            "peakThroughputMpixelsPerSecond": minimum(report["computeAndWriteMpixelsPerSecond"], 15),
            "cpuUsageFraction": minimum(report["resources"].get("cpuUsageFraction"), .85),
            "fullMatrixSpeedup": minimum(report.get("speedup") if full else None, 100),
            "fullMatrixWallSeconds": maximum(report["wallEndToEndSeconds"] if full else None, 3600)}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--stage", choices=("geotiff", "semantics", "scale-and-resume", "full-matrix"), default="semantics")
    parser.add_argument("--manifest", required=True, type=Path)
    parser.add_argument("--jar", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--scratch", type=Path)
    parser.add_argument("--dataset")
    parser.add_argument("--profile", choices=("native-float32", "legacy-uint16"), default="native-float32")
    parser.add_argument("--baseline", type=Path)
    parser.add_argument("--parallelism", type=int, default=8)
    parser.add_argument("--physical-cores", type=int, default=8)
    parser.add_argument("--memory", type=int, default=768)
    parser.add_argument("--source-seals", type=Path)
    parser.add_argument("--binary-deflate-level", type=int, choices=range(10), default=1)
    parser.add_argument("--scale-sources", type=Path)
    parser.add_argument("--stress-model-count", type=int, default=1)
    parser.add_argument("--terra", action="store_true")
    args = parser.parse_args()
    args.jar = args.jar.resolve(strict=True)
    args.manifest = args.manifest.resolve(strict=True)
    manifest = read_json(args.manifest)
    if args.stage == "scale-and-resume" and args.dataset is None:
        if args.stress_model_count < 1:
            raise ValueError("--stress-model-count must be positive")
        from scale import run_scale
        run_scale(args, manifest)
        return
    dataset = args.dataset or ("real-full" if args.stage == "full-matrix" else "real-one")
    scenarios, models = data_selection(manifest, dataset)
    oracle = read_json(args.baseline) if args.baseline else None
    if oracle is not None:
        if oracle.get("status") != "completed" or oracle.get("manifestSha256") != sha256_file(args.manifest) or oracle["dataset"] != dataset:
            raise ValueError("Baseline must be complete and match the selected manifest and dataset")
        if (oracle["mode"] == "legacy-float32") != (args.profile == "native-float32"):
            raise ValueError("Baseline and candidate output profiles differ")
    pin_cores(args.physical_cores)
    storage = (args.scratch or Path(manifest["scratch"])).resolve()
    data = Path(manifest["dataRoot"]).resolve(strict=True)
    output = args.output.resolve()
    if storage.is_relative_to(data) or data.is_relative_to(storage) or output.is_relative_to(data):
        raise ValueError("Output and scratch must be separate from the input tree")
    storage.mkdir(parents=True, exist_ok=True)
    output.mkdir(parents=True, exist_ok=False)
    scratch = Path(tempfile.mkdtemp(prefix=f"matrix-{dataset}-", dir=storage))
    report = {"schemaVersion": 1, "status": "running", "dataset": dataset, "profile": args.profile,
              "manifestSha256": sha256_file(args.manifest), "jarSha256": sha256_file(args.jar), "stage": args.stage,
              "scratch": scratch.as_posix(), "cpu": cpu_layout()}
    write_json(output / "report.json", report)
    begin = time.perf_counter()
    try:
        request = prepare(args, scenarios, models, scratch, output)
        planned = run_cli(args.jar, "matrix-plan", request, output / "logs/plan")
        write_json(output / "plan.json", planned)
        report["prepareAssetsSeconds"] = time.perf_counter() - begin
        started = time.perf_counter()
        stats = ProcessStats(os.getpid(), interval=0.25)
        with stats:
            evaluation = run_cli(args.jar, "matrix-project", request, output / "logs/project")
        report["wallProjectionSeconds"] = time.perf_counter() - started
        report["engine"] = evaluation
        report["resources"] = stats.result(args.physical_cores)
        validated = time.perf_counter()
        details = compare_products(evaluation["artifacts"], oracle, args.terra)
        write_json(output / "comparisons.json", {"products": details})
        report["validationSeconds"] = time.perf_counter() - validated
        report["terraValidationSeconds"] = sum(item.get("terra", {}).get("auditSeconds", 0) for item in details)
        report["productBytes"] = sum(item["bytes"] for item in details)
        report["matchingMasks"] = all(item["mismatchedMasks"] == 0 for item in details)
        report["matchingValues"] = all(item["mismatchedValues"] == 0 for item in details)
        report["referenceCompared"] = oracle is not None
        report["sharedDecode"] = all(s["decodedNativeBlocks"] == s["uniqueNativeBlocks"] for s in evaluation["scenarios"])
        if oracle is not None and args.profile == "legacy-uint16":
            report["legacySummaryDifferences"] = compare_legacy_summaries(oracle, evaluation["scenarios"])
        cells = sum(item["width"] * item["height"] for item in details if item["productId"] == "mean")
        report["computeAndWriteMpixelsPerSecond"] = cells / max(.001, evaluation["timings"]["computeAndWriteMillis"] / 1000) / 1e6
        report["wallEndToEndSeconds"] = time.perf_counter() - started
        if oracle is not None:
            report["baselineEndToEndSeconds"] = oracle["wallEndToEndSeconds"]
            report["speedup"] = oracle["wallEndToEndSeconds"] / report["wallEndToEndSeconds"]
        write_json(output / "release-gates.json", release_gates(report, details, args.memory))
        write_json(output / "resource-peaks.json", report["resources"])
        write_json(output / "timings.json", {"wallProjectionSeconds": report["wallProjectionSeconds"],
                    "wallEndToEndSeconds": report["wallEndToEndSeconds"], "validationSeconds": report["validationSeconds"],
                    "terraValidationSeconds": report["terraValidationSeconds"], "engine": evaluation["timings"]})
        if not report["matchingMasks"] or not report["matchingValues"] or not report["sharedDecode"] or report.get("legacySummaryDifferences"):
            raise ValueError("One or more numerical or shared-input checks failed, see comparisons.json")
        report["status"] = "completed"
    except (Exception, KeyboardInterrupt) as error:
        report["status"] = "failed"
        report["error"] = str(error)
        raise
    finally:
        write_json(output / "report.json", report)


if __name__ == "__main__":
    main()
