"""Compare a completed original serial prefix with grouped and separate matrix requests."""

from __future__ import annotations

import argparse
from datetime import datetime
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import time

from acceptance import compare_legacy_summaries, compare_products, prepare, run_cli
from baseline import audited_tiffs, read_inventory, verify_inputs, verify_scenario
from common import cpu_layout, pin_cores, read_json, sha256_file, write_json
from process_stats import ProcessStats


def retained_prefix(args) -> tuple[dict, list[dict], list[dict], dict]:
    previous = read_json(args.original_run)
    original = read_json(args.manifest)
    if previous["mode"] != "legacy-serial" or previous["status"] != "stopped" or len(previous["scenarios"]) != 1:
        raise ValueError("Expected a stopped original serial run with one started scenario")
    parent_digest = sha256_file(args.manifest)
    if parent_digest != previous["manifestSha256"]:
        raise ValueError("Original report and frozen inputs have different identities")
    scenario_id = previous["scenarios"][0]["id"]
    scenario = next(entry for entry in original["scenarios"] if entry["id"] == scenario_id)
    output = Path(previous["scratch"]) / "outputs" / scenario["period"] / scenario["scenario"] / scenario["model"]
    inventory = output / "summaries" / "run_report.csv"
    rows = read_inventory(inventory)
    if len(rows) != args.species or any(row["status"] != "projected" for row in rows):
        raise ValueError("The inventory must contain exactly the selected, successfully finalized serial prefix")
    ids = [row["species_slug"] for row in rows]
    lookup = {entry["id"]: entry for entry in original["models"]}
    models = [lookup[name] for name in ids]
    if len(set(ids)) != len(ids) or any(len(model["members"]) != 3 for model in models):
        raise ValueError("Expected distinct species with three original model members each")

    started = datetime.fromisoformat(args.original_start)
    if started.utcoffset() is None:
        raise ValueError("--original-start must include the time zone of the original process")
    cutoff = inventory.stat().st_mtime
    old_wall = cutoff - started.timestamp()
    measured_species = sum(float(row["elapsed_seconds"]) for row in rows)
    if old_wall < measured_species:
        raise ValueError("Original launch time and inventory cutoff do not enclose the recorded species timings")

    frozen = {**original, "datasets": {"retained-prefix": {"models": ids, "scenarios": [scenario_id]}},
              "scenarios": [scenario], "models": models, "parentManifestSha256": parent_digest}
    path = args.output / "manifest.json"
    write_json(path, frozen)
    checked = time.perf_counter()
    assets = [*original["legacy"].values(), *(model["results"] for model in models),
              *(member["weights"] for model in models for member in model["members"])]
    verified_bytes = verify_inputs(assets) + verify_scenario(scenario)
    input_seconds = time.perf_counter() - checked
    checked = time.perf_counter()
    outputs = audited_tiffs(output, scenario, models)
    audit_seconds = time.perf_counter() - checked
    baseline = {"status": "completed", "mode": "legacy-serial", "dataset": "retained-prefix",
                "manifestSha256": sha256_file(path), "retainedFrom": args.original_run.as_posix(),
                "wallClockStart": started.isoformat(),
                "inventoryCutoff": datetime.fromtimestamp(cutoff).astimezone().isoformat(),
                "wallPipelineSeconds": old_wall, "validationSeconds": audit_seconds,
                "wallEndToEndSeconds": old_wall + audit_seconds,
                "timingBasis": "Original launcher clock to the final selected CSV row, plus the new whole-raster audit",
                "inputReverificationBytes": verified_bytes, "inputReverificationSeconds": input_seconds,
                "memberProjectionSeconds": sum(float(row["projection_seconds"]) for row in rows),
                "aggregationSeconds": sum(float(row["finalization_seconds"]) for row in rows),
                "scenarioSetupAndOtherSeconds": old_wall - measured_species,
                "cpu": previous["cpu"], "products": outputs,
                "scenarios": [{"id": scenario_id, "originalRows": rows}]}
    write_json(args.output / "original-reference.json", baseline)
    return original, [scenario], models, baseline


def measure(args, base: dict, reference: dict, scratch: Path, label: str,
            groups: list[list[dict]], seals: str | None) -> tuple[dict, str]:
    requests = []
    for index, models in enumerate(groups, 1):
        case = scratch / label / f"job-{index}"
        request = {**base, "models": models, "outputDirectory": case.as_posix()}
        if seals:
            request["sourceSealDirectory"] = seals
        path = args.output / label / f"request-{index}.json"
        write_json(path, request)
        requests.append(path)
    started = time.perf_counter()
    stats = ProcessStats(os.getpid(), interval=.25)
    results = []
    job_seconds = []
    with stats:
        for index, path in enumerate(requests, 1):
            before = time.perf_counter()
            result = run_cli(args.jar, "matrix-project", path, args.output / label / f"job-{index}")
            results.append(result)
            job_seconds.append(time.perf_counter() - before)
            print(f"{label}: projection {index}/{len(requests)} finished in {job_seconds[-1]:.2f} s", flush=True)
    projection_seconds = time.perf_counter() - started
    audits = compare_products([item for result in results for item in result["artifacts"]], reference, False)
    scenes = [scene for result in results for scene in result["scenarios"]]
    summary_differences = compare_legacy_summaries(reference, scenes)
    elapsed = time.perf_counter() - started
    write_json(args.output / label / "comparison.json", {"products": audits, "summaryDifferences": summary_differences})
    rows = {"jobCount": len(requests), "wallProjectionSeconds": projection_seconds,
            "wallEndToEndSeconds": elapsed, "validationSeconds": elapsed - projection_seconds,
            "jobSeconds": job_seconds, "resources": stats.result(args.cores),
            "decodedNativeBlocks": sum(scene["decodedNativeBlocks"] for scene in scenes),
            "compressedBytesRead": sum(scene["compressedBytesRead"] for scene in scenes),
            "readMillis": sum(scene["timings"]["readMillis"] for scene in scenes),
            "inputAuditBytes": sum(result["inputAuditBytes"] for result in results),
            "sourceSealsReused": sum(result["sourceSealsReused"] for result in results),
            "productCount": len(audits),
            "mismatchedValues": sum(item["mismatchedValues"] for item in audits),
            "mismatchedMasks": sum(item["mismatchedMasks"] for item in audits),
            "summaryDifferences": summary_differences}
    if rows["mismatchedValues"] or rows["mismatchedMasks"] or summary_differences:
        raise ValueError(f"See {label}/comparison.json for the disagreements with the original outputs")
    return rows, results[0]["sourceSealDirectory"]


def execute(args) -> None:
    args.jar = args.jar.resolve(strict=True)
    args.output.mkdir(parents=True, exist_ok=False)
    record = args.output / "experiment.json"
    started = time.perf_counter()
    report = {"status": "running", "stage": "verify-original", "limitSeconds": args.limit_minutes * 60,
              "speciesCount": args.species, "conditions": {}}
    write_json(record, report)
    try:
        pin_cores(args.cores)
        original, scenarios, models, reference = retained_prefix(args)
        data = Path(original["dataRoot"]).resolve(strict=True)
        storage = Path(original["scratch"]).resolve(strict=True)
        if storage.is_relative_to(data) or data.is_relative_to(storage) or args.output.is_relative_to(data):
            raise ValueError("Experiment storage must be separate from the original input tree")
        working = Path(tempfile.mkdtemp(prefix="bounded-matrix-", dir=storage))
        report.update(stage="archive-models", scratch=working.as_posix(), cpu=cpu_layout(),
                      jarSha256=sha256_file(args.jar), legacy=reference["wallEndToEndSeconds"],
                      scenario=scenarios[0]["id"], models=[model["id"] for model in models],
                      legacyPipelineSeconds=reference["wallPipelineSeconds"])
        write_json(record, report)
        before = time.perf_counter()
        settings = argparse.Namespace(jar=args.jar, profile="legacy-uint16", parallelism=args.cores,
                                      memory=args.memory, source_seals=None, binary_deflate_level=1)
        request = read_json(prepare(settings, scenarios, models, working, args.output))
        report["archiveSeconds"] = time.perf_counter() - before
        group = request["models"]
        seals = None
        for label, jobs in (("cold-grouped", [group]), ("warm-separate", [[model] for model in group]),
                            ("warm-grouped", [group])):
            report["stage"] = label
            write_json(record, report)
            measured, generated_seals = measure(args, request, reference, working, label, jobs, seals)
            report["conditions"][label] = measured
            if seals is None:
                seals = generated_seals
            write_json(record, report)
        cold = report["conditions"]["cold-grouped"]["wallEndToEndSeconds"]
        warm = report["conditions"]["warm-grouped"]["wallEndToEndSeconds"]
        separate = report["conditions"]["warm-separate"]["wallEndToEndSeconds"]
        report.update(status="completed", stage="completed", legacySpeedup=report["legacy"] / cold,
                      legacySpeedupIncludingArchive=report["legacy"] / (report["archiveSeconds"] + cold),
                      warmSharingSpeedup=separate / warm)
    except Exception as error:
        report.update(status="failed", error=str(error))
        raise
    finally:
        report["experimentSeconds"] = time.perf_counter() - started
        if "legacyPipelineSeconds" in report:
            report["equivalentOriginalPlusExperimentSeconds"] = report["legacyPipelineSeconds"] + report["experimentSeconds"]
        write_json(record, report)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--original-run", type=Path, required=True)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--original-start", required=True, help="ISO timestamp including the original launch time zone")
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--species", type=int, default=4)
    parser.add_argument("--cores", type=int, default=8)
    parser.add_argument("--memory", type=int, default=768)
    parser.add_argument("--limit-minutes", type=int, default=180)
    parser.add_argument("--worker", action="store_true", help=argparse.SUPPRESS)
    args = parser.parse_args()
    args.output = args.output.resolve()
    if not 1 <= args.limit_minutes <= 180 or min(args.species, args.cores, args.memory) < 1:
        parser.error("Use positive resource values and a time limit of at most 180 minutes")
    if args.worker:
        execute(args)
        return
    if args.output.exists():
        parser.error("Choose a new experiment directory")
    child = subprocess.Popen([sys.executable, "-u", __file__, *sys.argv[1:], "--worker"],
                             start_new_session=os.name != "nt")
    try:
        raise SystemExit(child.wait(timeout=args.limit_minutes * 60))
    except subprocess.TimeoutExpired:
        if os.name == "nt":
            subprocess.run(["taskkill.exe", "/PID", str(child.pid), "/T", "/F"], check=False)
        else:
            os.killpg(child.pid, signal.SIGKILL)
        child.wait()
        path = args.output / "experiment.json"
        report = read_json(path) if path.exists() else {}
        report.update(status="timed-out", limitSeconds=args.limit_minutes * 60)
        write_json(path, report)
        raise SystemExit(f"Experiment reached its {args.limit_minutes}-minute wall limit")


if __name__ == "__main__":
    main()
