#!/usr/bin/env python3
"""Exact oracle regression for projection I/O, parameters, and tiny training smoke cases."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
from datetime import datetime

from build import ROOT, compile_sources, java_tool


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def execute(command, directory, label):
    result = subprocess.run([str(x) for x in command], cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    (directory / (label + ".stdout.txt")).write_bytes(result.stdout)
    (directory / (label + ".stderr.txt")).write_bytes(result.stderr)
    if result.returncode:
        raise RuntimeError("Command failed (%d): %s\n%s" % (result.returncode, subprocess.list2cmdline([str(x) for x in command]), result.stderr.decode("utf-8", "replace")))
    return {"command": [str(x) for x in command], "exit_code": result.returncode,
            "stdout": label + ".stdout.txt", "stderr": label + ".stderr.txt"}


def fixtures(directory):
    layers = directory / "layers-asc"
    layers.mkdir()
    values = {
        "x": [-3, 0, 1, 2, 4, 8, -9999, 1, 2, 3, 4, 5, 0, 2, 2, 2, 4, 7, 1, 0, 4, 3, 2, 1],
        "y": [7, 0, 4, 2, 4, -1, 2, -9999, 1, 2, 3, 4, 0, 1, 2, 3, 4, 5, 1, 0, 4, 3, 2, 1],
        "cat": [0, 1, 2, 1, 0, 2, 1, 1, -9999, 0, 1, 2, 0, 1, 2, 1, 2, 0, 1, 1, 1, 0, 2, 1],
        "z": [0, 1, 2, 3, 4, 0, 1, 2, 3, -9999, 0, 1, 2, 3, 4, 0, 1, 2, 3, 4, 0, 1, 2, 3],
    }
    for name, data in values.items():
        text = "ncols 6\nnrows 4\nxllcorner 0\nyllcorner 0\ncellsize 1\nNODATA_value -9999\n"
        text += "\n".join(" ".join(str(x) for x in data[start:start + 6]) for start in range(0, 24, 6)) + "\n"
        (layers / (name + ".asc")).write_text(text, encoding="ascii")
    model = directory / "features.lambdas"
    model.write_text("x, 0.17, 0, 4\ny, -0.11, 0, 4\nz, 0.0, 0, 4\nx^2, 0.21, 0, 16\nx*y, -0.12, 0, 16\n(cat=1), 0.31, 0, 1\n(2<x), -0.19, 0, 1\n'x, 0.23, 1, 4\n`y, -0.29, 0, 3\nx^p, 0.03, 0, 4\nlinearPredictorNormalizer, 0.7\ndensityNormalizer, 20\nnumBackgroundPoints, 24\nentropy, 1.4\n", encoding="ascii")
    (directory / "features_omission.csv").write_text("Raw,Cumulative\n0.001,0\n0.01,10\n0.03,40\n0.1,80\n1,100\n", encoding="ascii")
    swd = directory / "inputs.csv"
    swd.write_text("species,longitude,latitude,x,y,cat,z\n" + "".join("p,%s,%s,%s\n" % (i % 6 + 0.5, 3.5 - i // 6, ",".join(str(values[name][i]) for name in ("x", "y", "cat", "z"))) for i in range(24)), encoding="ascii")
    return model, layers, swd


def normalized(path):
    # Only GRD header timestamps vary. Keep all dimensions, extrema and data names exact.
    data = path.read_bytes()
    if path.suffix == ".grd":
        return re.sub(rb"(?m)^Created=.*(?:\r?\n|$)", b"Created=<timestamp>\n", data)
    return data


def check_case(report, name, outputs, extension, write_clamping=True):
    compared = []
    expected = []
    for stem in (["prediction", "prediction_clamping"] if write_clamping else ["prediction"]):
        expected.append(stem + "." + extension)
        if extension == "grd":
            expected.append(stem + ".gri")
        elif extension == "bil":
            expected.append(stem + ".hdr")
    for directory in outputs:
        for filename in expected:
            required = directory / filename
            if not required.is_file() or required.stat().st_size == 0:
                raise AssertionError("%s: missing or empty expected output: %s" % (name, required))
    baseline = outputs[0]
    for variant in outputs[1:]:
        base_files = sorted(p.name for p in baseline.iterdir() if p.is_file() and p.suffix not in (".txt", ".json"))
        candidate_files = sorted(p.name for p in variant.iterdir() if p.is_file() and p.suffix not in (".txt", ".json"))
        if base_files != candidate_files:
            raise AssertionError("%s: output filenames differ: %s / %s" % (name, base_files, candidate_files))
        for filename in base_files:
            left, right = baseline / filename, variant / filename
            if normalized(left) != normalized(right):
                raise AssertionError("%s: output differs: %s / %s" % (name, left, right))
            compared.append({"variant": variant.name, "file": filename, "oracle_sha256": sha(left), "candidate_sha256": sha(right)})
    report["checks"].append({"case": name, "files": compared, "equal": True})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java")
    parser.add_argument("--javac")
    parser.add_argument("--output")
    parser.add_argument("--optimized", default=str(ROOT / "build/optimized/maxent.jar"))
    parser.add_argument("--original", default=str(ROOT / "build/original/maxent.jar"))
    parser.add_argument("--skip-training", action="store_true")
    parser.add_argument("--clamp-output", choices=("both", "yes", "no"), default="both", help="Compare projections with and/or without the auxiliary clamping grid")
    args = parser.parse_args()
    output = Path(args.output).resolve() if args.output else ROOT / "analysis/round1" / ("regression-" + datetime.now().strftime("%Y%m%d-%H%M%S"))
    output.mkdir(parents=True, exist_ok=False)
    java = java_tool("java", args.java)
    javac = java_tool("javac", args.javac)
    variants = [("release", ROOT / "distribution/maxent/maxent.jar"), ("source", Path(args.original).resolve()), ("optimized", Path(args.optimized).resolve())]
    helper = output / "helper-classes"
    helper.mkdir()
    helper_sources = [ROOT / "src/test/java/density/CompatibilityProbe.java", ROOT / "src/test/java/density/ProjectionOracleReview.java"]
    compile_sources(javac, helper_sources, helper, variants[0][1])
    report = {"jars": {name: {"path": str(jar), "sha256": sha(jar)} for name, jar in variants}, "commands": [], "checks": [],
              "comparison": "Exact bytes except GRD Created timestamp; probe outputs compare Float.floatToIntBits, no numeric tolerance."}
    model, layers, swd = fixtures(output)
    for extension in ("mxe", "grd", "bil"):
        destination = output / ("layers-" + extension)
        command = [java, "-Djava.awt.headless=true", "-cp", str(variants[0][1]) + os.pathsep + str(helper), "density.CompatibilityProbe", "convert", layers, destination, extension]
        report["commands"].append(execute(command, output, "convert-" + extension))
    formats = ["raw", "logistic", "cloglog", "cumulative"]
    cases = []
    for format_name in formats:
        for mask in range(8):
            flags = ["doclamp=" + str(bool(mask & 1)).lower(), "minclamping=" + str(bool(mask & 2)).lower(), "fadebyclamping=" + str(bool(mask & 4)).lower()]
            cases.append((format_name + "-flags" + str(mask), layers, "asc", format_name, flags))
        cases.append((format_name + "-strict", layers, "asc", format_name, ["extrapolate=false"]))
        for extension in ("mxe", "grd", "bil", "csv"):
            cases.append((format_name + "-output-" + extension, layers, extension, format_name, []))
    for extension in ("mxe", "grd", "bil"):
        cases.append(("input-" + extension, output / ("layers-" + extension), "asc", "cloglog", []))
    for format_name in formats:
        cases.append(("input-csv-" + format_name, swd, "csv", format_name, []))
    without_clamp = [(name + "-withoutclampgrid", inputs, extension, format_name, flags + ["writeclampgrid=false"])
                     for name, inputs, extension, format_name, flags in cases]
    if args.clamp_output == "no":
        cases = without_clamp
    elif args.clamp_output == "both":
        cases += without_clamp
    for case_name, inputs, extension, format_name, flags in cases:
        directories = []
        for variant, jar in variants:
            destination = output / case_name / variant
            destination.mkdir(parents=True)
            directories.append(destination)
            command = [java, "-Djava.awt.headless=true", "-Xmx256m", "-cp", jar, "density.Project", model, inputs,
                       destination / ("prediction." + extension), "visible=false", "warnings=false", "writeclampgrid=true", "outputformat=" + format_name] + flags
            report["commands"].append(execute(command, destination, "projection"))
        check_case(report, case_name, directories, extension, "writeclampgrid=false" not in flags)
    dynamic_outputs = []
    for variant, jar in variants:
        command = [java, "-Djava.awt.headless=true", "-cp", str(jar) + os.pathsep + str(helper), "density.CompatibilityProbe", "dynamic", model]
        report["commands"].append(execute(command, output, "dynamic-" + variant))
        dynamic_outputs.append((output / ("dynamic-" + variant + ".stdout.txt")).read_bytes())
    if not dynamic_outputs[0] == dynamic_outputs[1] == dynamic_outputs[2]:
        raise AssertionError("Dynamic Evaluate/Project float-bit oracle differs")
    report["checks"].append({"case": "dynamic-evaluate-project", "equal": True, "sha256": hashlib.sha256(dynamic_outputs[0]).hexdigest(), "lines": len(dynamic_outputs[0].splitlines())})
    independent_outputs = []
    for variant, jar in variants:
        command = [java, "-Djava.awt.headless=true", "-cp", str(jar) + os.pathsep + str(helper), "density.ProjectionOracleReview", output / "independent-fixtures"]
        report["commands"].append(execute(command, output, "independent-" + variant))
        independent_outputs.append((output / ("independent-" + variant + ".stdout.txt")).read_bytes())
    if not independent_outputs[0] == independent_outputs[1] == independent_outputs[2]:
        raise AssertionError("Independent projection oracle differs")
    report["checks"].append({"case": "independent-projection-oracle", "equal": True, "output": independent_outputs[0].decode("ascii").strip()})
    if not args.skip_training:
        for kind in ("swd", "raster"):
            directories = []
            for variant, jar in variants:
                destination = output / ("training-" + kind) / variant
                destination.mkdir(parents=True)
                directories.append(destination)
                samples = ROOT / "analysis/fixtures" / ("samples-swd.csv" if kind == "swd" else "samples-raster.csv")
                background = ROOT / "analysis/fixtures" / ("background.csv" if kind == "swd" else "layers")
                command = [java, "-Djava.awt.headless=true", "-Xmx256m", "-jar", jar, "visible=false", "warnings=false", "plots=false", "pictures=false", "askoverwrite=false", "randomseed=false", "threads=1", "cache=false", "appendtoresultsfile=false", "outputdirectory=" + str(destination), "samplesfile=" + str(samples), "environmentallayers=" + str(background)]
                report["commands"].append(execute(command, destination, "training"))
            files = ["synthetic_species.lambdas", "synthetic_species_samplePredictions.csv", "synthetic_species_omission.csv"]
            for filename in files:
                left = directories[0] / filename
                for right_dir in directories[1:]:
                    right = right_dir / filename
                    if left.read_bytes() != right.read_bytes():
                        raise AssertionError("Training differs: %s / %s" % (left, right))
            report["checks"].append({"case": "training-" + kind, "equal": True, "files": files})
    report["passed"] = True
    (output / "report.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print("PASS: %d exact oracle cases; %s" % (len(report["checks"]), output / "report.json"))


if __name__ == "__main__":
    main()
