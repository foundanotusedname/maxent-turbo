#!/usr/bin/env python3
"""Reproducibly overlay the tested performance changes on the frozen round-one engine."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import os
import zipfile
from build import ROOT, compile_sources, java_tool

BASE_SHA = "dfb9c414104acd88adf2ec1d2d4e2e134bdac6cc9087d636893d126f8e23fdb1"
SOURCES = ("density/GridWriter.java", "density/LazyGrid.java", "density/ExactScientificFormatter.java")
TESTS = ("density.RasterIoTest", "density.ProjectionKernelTest", "density.AsciiWriterTest", "density.ScientificFormatterTest")


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", default=str(ROOT / "build/performance"))
    parser.add_argument("--artifact", default=str(ROOT / "build/maxent-performance.jar"))
    parser.add_argument("--skip-tests", action="store_true")
    parser.add_argument("--javac")
    parser.add_argument("--java")
    args = parser.parse_args()
    output, artifact = Path(args.output).resolve(), Path(args.artifact).resolve()
    if ROOT / "build" not in output.parents or ROOT / "build" not in artifact.parents:
        raise SystemExit("Performance outputs must be inside the workspace build directory")
    base = ROOT / "build/maxent-round1.jar"
    if artifact == base or output == base.parent or sha(base) != BASE_SHA:
        raise SystemExit("Frozen round-one engine must remain unchanged")
    output.mkdir(parents=True, exist_ok=True)
    javac, java = java_tool("javac", args.javac), java_tool("java", args.java)
    compiler, diagnostics = compile_sources(javac, [ROOT / "src/main/java" / p for p in SOURCES], output / "classes", base)
    expected = {name.replace(".java", ".class") for name in SOURCES}
    generated = {p.relative_to(output / "classes").as_posix(): p for p in (output / "classes").rglob("*.class")}
    if set(generated) != expected:
        raise SystemExit("Unexpected overlay class set; use a new build output directory")
    with zipfile.ZipFile(base) as original:
        entries = {name: original.read(name) for name in original.namelist()}
    for name, path in generated.items():
        entries[name] = path.read_bytes()
    jar = output / "maxent.jar"
    with zipfile.ZipFile(jar, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        for name, data in sorted(entries.items()):
            info = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            info.compress_type = zipfile.ZIP_DEFLATED
            archive.writestr(info, data, compresslevel=9)
    results = []
    if not args.skip_tests:
        tests = [ROOT / "src/test/java" / (name.replace(".", "/") + ".java") for name in TESTS]
        compile_sources(javac, tests, output / "test-classes", jar)
        for name in TESTS:
            command = [java, "-Xmx256m", "-Djava.awt.headless=true", "-cp", str(jar) + os.pathsep + str(output / "test-classes"), name]
            run = subprocess.run(command, cwd=str(ROOT), capture_output=True, text=True)
            results.append({"class": name, "command": command, "exit_code": run.returncode, "stdout": run.stdout, "stderr": run.stderr})
            print(run.stdout, end="", flush=True)
            if run.returncode:
                print(run.stderr)
                raise SystemExit("Performance test failed: " + name)
    artifact.parent.mkdir(parents=True, exist_ok=True)
    artifact.write_bytes(jar.read_bytes())
    report = {"base_jar": str(base), "base_sha256": BASE_SHA, "jar": str(jar), "artifact": str(artifact),
              "sha256": sha(jar), "compiler": compiler, "compiler_diagnostics": diagnostics,
              "source_sha256": {p: sha(ROOT / "src/main/java" / p) for p in SOURCES},
              "class_count": len([n for n in entries if n.endswith(".class")]), "tests": results,
              "method": "Only three named source classes are compiled and overlaid; all other frozen engine entries remain unchanged. Independent clean-source verification is separate."}
    (output / "build-report.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print("Built " + str(artifact) + " SHA-256 " + report["sha256"], flush=True)


if __name__ == "__main__":
    main()
