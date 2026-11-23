"""Check the portable training archive against the original MaxEnt reports."""

from __future__ import annotations

import argparse
import csv
from pathlib import Path
import re
import shutil
import subprocess

from acceptance import run_cli
from common import read_json, sha256_file, write_json

ROOT = Path(__file__).resolve().parents[2]


def scientific_csv(path: Path) -> list[dict]:
    with path.open(encoding="utf-8-sig", newline="") as file:
        return [{key: value for key, value in row.items()
                 if key is not None and not re.search(r"time|seconds|path", key, flags=re.I)} for row in csv.DictReader(file)]


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    args.jar = args.jar.resolve(strict=True)
    result = args.output.resolve()
    result.mkdir(parents=True, exist_ok=False)
    original = result / "original"
    original.mkdir()
    options = {"randomseed": False, "threads": 1, "replicates": 3, "replicatetype": "crossvalidate",
               "maximumiterations": 60, "warnings": False, "pictures": True}
    fixture = ROOT / "analysis/fixtures"
    samples = fixture / "samples-raster.csv"
    environment = fixture / "layers"
    full = dict(options, visible=False, autorun=True, askoverwrite=False, skipifexists=False, cache=False,
                appendtoresultsfile=False, outputgrids=True, projectionlayers="", outputfiletype="mxe",
                responsecurves=True, jackknife=True, plots=True, writeplotdata=True, perspeciesresults=False,
                samplesfile=str(samples), environmentallayers=str(environment), outputdirectory=str(original), logfile="maxent.log")
    command = ["java", "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8", "-jar", str(ROOT / "distribution/maxent/maxent.jar"),
               *(f"{key}={str(value).lower() if isinstance(value, bool) else value}" for key, value in full.items())]
    with (result / "original.log").open("wb") as log:
        subprocess.run(command, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT, check=True)
    request = result / "request.json"
    write_json(request, {"samples": samples.as_posix(), "environment": environment.as_posix(),
                         "outputDirectory": (result / "archive-job").as_posix(), "options": options})
    generated = run_cli(args.jar, "train-archive", request, result / "logs/archive")
    report = {"models": []}
    for model in generated["models"]:
        directory = Path(model["directory"])
        verified = run_cli(args.jar, "model-verify", directory, result / "logs/verify")
        if verified["diagnostics"]["mode"] != "complete":
            raise ValueError(f"Training archive diagnostics missing: {verified['diagnostics']}")
        manifest = read_json(directory / "model.json")
        moved = result / "relocated" / model["id"]
        moved.parent.mkdir(exist_ok=True)
        shutil.copytree(directory, moved)
        second = run_cli(args.jar, "model-verify", moved, result / "logs/relocated")
        if second["packageId"] != verified["packageId"]:
            raise ValueError("Archive identity changed when relocated")
        plots, tables, weights = [], [], []
        for relative in manifest["files"]:
            if not relative.startswith("diagnostics/"):
                continue
            path = relative.removeprefix("diagnostics/")
            before = original / path
            after = directory / relative
            if not before.is_file():
                raise ValueError(f"No original file for archived diagnostic: {path}")
            if path.endswith(".png") or path.endswith(".lambdas"):
                if sha256_file(before) != sha256_file(after):
                    raise ValueError(f"Original diagnostic payload differs: {path}")
                (plots if path.endswith(".png") else weights).append(path)
            if path.endswith(".csv"):
                if scientific_csv(before) != scientific_csv(after):
                    raise ValueError(f"Original diagnostic CSV differs: {path}")
                tables.append(path)
        sections = ("Response curves", "Jackknife", "omission", "ROC")
        for relative in verified["diagnostics"]["reports"]:
            after = (directory / relative).read_text(encoding="utf-8")
            before = (original / relative.removeprefix("diagnostics/")).read_text(encoding="utf-8")
            for section in sections:
                if (section.casefold() in after.casefold()) != (section.casefold() in before.casefold()):
                    raise ValueError(f"Changed original report section {section}: {relative}")
        report["models"].append({"id": model["id"], "archive": directory.as_posix(), "relocated": moved.as_posix(),
                                 "packageId": verified["packageId"], "html": verified["diagnostics"]["reports"],
                                 "exactPlots": plots, "scientificCsv": tables, "exactLambdas": weights})
    report["status"] = "completed"
    write_json(result / "report.json", report)
    print(f"Checked training diagnostics and archive relocation: {result / 'report.json'}", flush=True)


if __name__ == "__main__":
    main()
