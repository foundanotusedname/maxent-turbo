#!/usr/bin/env python3
"""Interleaved standalone projection timings, OS memory/CPU, GC, and HPROF samples."""
import argparse
import ctypes
from ctypes import wintypes
from datetime import datetime
import hashlib
import json
import os
from pathlib import Path
import re
import statistics
import struct
import subprocess
import time

from build import ROOT, java_tool


def fixtures(output):
    """Recreate the historical 512-square fixtures without historical run outputs."""
    directory = output / "fixtures"
    asc, bil = directory / "layers", directory / "layers-bil"
    asc.mkdir(parents=True)
    bil.mkdir()
    for variable in ("v1", "v2"):
        values = []
        for row in range(512):
            latitude = 1.0 - row / 511.0
            values.append([float("%.5f" % (8.25 * column / 511.0 + 1.1 * latitude if variable == "v1" else 12.1 * latitude * latitude + 3.3 * column / 511.0)) for column in range(512)])
        header = "ncols 512\nnrows 512\nxllcorner 0\nyllcorner 0\ncellsize 1\nNODATA_value -9999\n"
        (asc / (variable + ".asc")).write_bytes((header + "".join(" ".join("%.5f" % value for value in row) + "\n" for row in values)).encode("ascii"))
        with (bil / (variable + ".bil")).open("wb") as binary:
            for row in values:
                binary.write(struct.pack("<512f", *row))
        (bil / (variable + ".hdr")).write_bytes(b"BYTEORDER I\nLAYOUT BIL\nNROWS 512\nNCOLS 512\nNBANDS 1\nNBITS 32\nBANDROWBYTES 2048\nTOTALROWBYTES 2048\nULXMAP 0.5\nULYMAP 511.5\nXDIM 1\nYDIM 1\nNODATA -9999\nPIXELTYPE FLOAT\n")
    return ROOT / "src/test/resources/models/inference-benchmark.lambdas", directory


class ProcessMetrics:
    """Read OS counters from the child process handle; no external Python packages."""
    def __init__(self, process):
        self.process = process
        self.peak = 0
        self.cpu_seconds = 0
        self.samples = 0
        if os.name == "nt":
            class Counters(ctypes.Structure):
                _fields_ = [("cb", wintypes.DWORD), ("PageFaultCount", wintypes.DWORD)] + [(name, ctypes.c_size_t) for name in ("PeakWorkingSetSize", "WorkingSetSize", "QuotaPeakPagedPoolUsage", "QuotaPagedPoolUsage", "QuotaPeakNonPagedPoolUsage", "QuotaNonPagedPoolUsage", "PagefileUsage", "PeakPagefileUsage")]
            self.counters_type = Counters
            self.memory = ctypes.WinDLL("psapi", use_last_error=True).GetProcessMemoryInfo
            self.memory.argtypes = [wintypes.HANDLE, ctypes.c_void_p, wintypes.DWORD]
            self.memory.restype = wintypes.BOOL
            self.times = ctypes.WinDLL("kernel32", use_last_error=True).GetProcessTimes
            self.times.argtypes = [wintypes.HANDLE] + [ctypes.POINTER(wintypes.FILETIME)] * 4
            self.times.restype = wintypes.BOOL

    def sample(self):
        self.samples += 1
        if os.name == "nt":
            counters = self.counters_type()
            counters.cb = ctypes.sizeof(counters)
            if self.memory(int(self.process._handle), ctypes.byref(counters), counters.cb):
                self.peak = max(self.peak, counters.PeakWorkingSetSize)
            created, ended, kernel, user = (wintypes.FILETIME() for _ in range(4))
            if self.times(int(self.process._handle), ctypes.byref(created), ctypes.byref(ended), ctypes.byref(kernel), ctypes.byref(user)):
                self.cpu_seconds = sum((value.dwHighDateTime << 32) + value.dwLowDateTime for value in (kernel, user)) / 10000000.0
        elif Path("/proc/%d/status" % self.process.pid).is_file():
            try:
                text = Path("/proc/%d/status" % self.process.pid).read_text()
                found = re.search(r"VmHWM:\s+(\d+) kB", text)
                if found:
                    self.peak = max(self.peak, int(found.group(1)) * 1024)
            except OSError:
                pass


def invoke(command, directory):
    stdout_path, stderr_path = directory / "stdout.txt", directory / "stderr.txt"
    start = time.perf_counter()
    with stdout_path.open("wb") as stdout, stderr_path.open("wb") as stderr:
        process = subprocess.Popen([str(x) for x in command], cwd=ROOT, stdout=stdout, stderr=stderr)
        metrics = ProcessMetrics(process)
        while process.poll() is None:
            metrics.sample()
            time.sleep(0.01)
        metrics.sample()
        code = process.wait()
    elapsed = time.perf_counter() - start
    if code:
        raise RuntimeError("Projection failed: " + stderr_path.read_text(errors="replace"))
    output_file = Path(command[command.index("density.Project") + 3])
    required = [output_file]
    if output_file.suffix == ".grd":
        required.append(output_file.with_suffix(".gri"))
    elif output_file.suffix == ".bil":
        required.append(output_file.with_suffix(".hdr"))
    for path in required:
        if not path.is_file() or path.stat().st_size == 0:
            raise RuntimeError("Projection did not create a nonempty expected output: " + str(path))
    gc = directory / "gc.log"
    gc_text = gc.read_text(errors="replace") if gc.exists() else ""
    return {"command": [str(x) for x in command], "exit_code": code, "wall_seconds": elapsed,
            "cpu_seconds": metrics.cpu_seconds, "peak_working_set_bytes": metrics.peak,
            "os_samples": metrics.samples, "gc_events": len(re.findall(r"\[(?:Full )?GC\b", gc_text)),
            "gc_pause_seconds": sum(float(value) for value in re.findall(r", ([0-9.]+) secs\]", gc_text)),
            "files": {p.name: {"bytes": p.stat().st_size, "sha256": hashlib.sha256(p.read_bytes()).hexdigest()} for p in directory.glob("prediction.*")}}


def profile_summary(path):
    text = path.read_text(errors="replace")
    section = text[text.find("CPU SAMPLES BEGIN"):]
    total = re.search(r"CPU SAMPLES BEGIN \(total = (\d+)\)", section)
    rows = []
    for line in section.splitlines():
        match = re.match(r"\s*(\d+)\s+([0-9.]+)%\s+([0-9.]+)%\s+(\d+)\s+(\d+)\s+(.+)", line)
        if match:
            rows.append({"rank": int(match.group(1)), "self_percent": float(match.group(2)), "count": int(match.group(4)), "trace": int(match.group(5)), "method": match.group(6)})
    sample_count = int(total.group(1)) if total else None
    read_samples = sum(row["count"] for row in rows if row["method"] == "java.io.FileInputStream.read0")
    write_samples = sum(row["count"] for row in rows if row["method"] == "java.io.FileOutputStream.write")
    return {"total_samples": sample_count, "top_methods": rows[:20], "single_byte_file_read_samples": read_samples,
            "single_byte_file_write_samples": write_samples,
            "single_byte_file_read_percent": 100.0 * read_samples / sample_count if sample_count else None,
            "single_byte_file_write_percent": 100.0 * write_samples / sample_count if sample_count else None}


def compare_outputs(left, right):
    left_files = sorted(path.name for path in left.glob("prediction.*"))
    right_files = sorted(path.name for path in right.glob("prediction.*"))
    if not left_files or left_files != right_files:
        raise AssertionError("Benchmark output set differs: %s / %s" % (left, right))
    for filename in left_files:
        def data(directory):
            value = (directory / filename).read_bytes()
            return re.sub(rb"(?m)^Created=.*(?:\r?\n|$)", b"Created=<timestamp>\n", value) if filename.endswith(".grd") else value
        if data(left) != data(right):
            raise AssertionError("Benchmark output bytes differ: %s / %s" % (left / filename, right / filename))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java")
    parser.add_argument("--original", default=str(ROOT / "build/original/maxent.jar"))
    parser.add_argument("--optimized", default=str(ROOT / "build/optimized/maxent.jar"))
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--output")
    parser.add_argument("--skip-profiles", action="store_true")
    args = parser.parse_args()
    java = java_tool("java", args.java)
    version = subprocess.run([java, "-version"], stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    runtime = (version.stdout + version.stderr).decode("utf-8", "replace").strip()
    if version.returncode or not re.search(r'(?:java|openjdk) version "1\.8\.', runtime):
        raise SystemExit("The benchmark requires Java 8 for its GC logging flags and optional HPROF agent. Pass --java with a Java 8 executable. Detected: " + runtime)
    requested_java = java
    properties = subprocess.run([java, "-XshowSettings:properties", "-version"], stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    settings = (properties.stdout + properties.stderr).decode("utf-8", "replace")
    home = re.search(r"(?m)^\s*java\.home\s*=\s*(.+?)\s*$", settings)
    if home:
        actual_java = Path(home.group(1)) / "bin" / ("java.exe" if os.name == "nt" else "java")
        if actual_java.is_file():
            java = str(actual_java)
    output = Path(args.output).resolve() if args.output else ROOT / "analysis/round1" / ("benchmark-" + datetime.now().strftime("%Y%m%d-%H%M%S"))
    output.mkdir(parents=True, exist_ok=False)
    variants = [("original", Path(args.original).resolve()), ("optimized", Path(args.optimized).resolve())]
    model, fixture_directory = fixtures(output)
    cases = [("asc-clamp", "layers", "asc", []), ("asc-no-clamp", "layers", "asc", ["doclamp=false"]),
             ("mxe-clamp", "layers", "mxe", []), ("grd-clamp", "layers", "grd", []),
             ("bil-input-asc", "layers-bil", "asc", []), ("bil-input-bil", "layers-bil", "bil", [])]
    report = {"pixels": 512 * 512, "java": java, "requested_java": requested_java, "runtime": runtime,
              "process_monitor": "The java.home/bin/java executable is launched directly so wrapper launchers are not mistaken for the JVM process.",
              "model": {"path": str(model), "sha256": hashlib.sha256(model.read_bytes()).hexdigest()},
              "fixtures": {str(p.relative_to(fixture_directory)): hashlib.sha256(p.read_bytes()).hexdigest() for p in fixture_directory.rglob("*") if p.is_file()},
              "jars": {name: {"path": str(jar), "sha256": hashlib.sha256(jar.read_bytes()).hexdigest()} for name, jar in variants},
              "method": "Fresh JVM each run; one excluded warmup per case/variant, then alternating paired order each repeat; wall includes JVM startup and file I/O. Project automatically caches ASC inputs as MXE during warmup, so cases using layers/ measure cached MXE reads and the named output format. BIL inputs bypass this cache. GC logging in every measured run. OS PeakWorkingSet via GetProcessMemoryInfo and CPU via GetProcessTimes. HPROF profiles are separate and excluded from timing statistics.",
              "runs": [], "profiles": [], "summary": []}
    def command_for(jar, inputs, extension, flags, destination, profile=False):
        command = [java, "-Djava.awt.headless=true", "-Xms32m", "-Xmx256m"]
        if profile:
            command += ["-agentlib:hprof=cpu=samples,interval=5,depth=24,thread=y,file=" + str(destination / "cpu.hprof.txt")]
        else:
            command += ["-verbose:gc", "-XX:+PrintGCDetails", "-XX:+PrintGCTimeStamps", "-Xloggc:" + str(destination / "gc.log")]
        return command + ["-cp", jar, "density.Project", model, fixture_directory / inputs, destination / ("prediction." + extension), "visible=false", "warnings=false", "writeclampgrid=false"] + flags
    for case_name, inputs, extension, flags in cases:
        for name, jar in variants:
            destination = output / case_name / (name + "-warmup")
            destination.mkdir(parents=True)
            result = invoke(command_for(jar, inputs, extension, flags, destination), destination)
            report["runs"].append(dict(result, case=case_name, variant=name, warmup=True))
        for repeat in range(args.repeats):
            order = variants if repeat % 2 == 0 else list(reversed(variants))
            for name, jar in order:
                destination = output / case_name / (name + "-" + str(repeat + 1))
                destination.mkdir(parents=True)
                result = invoke(command_for(jar, inputs, extension, flags, destination), destination)
                report["runs"].append(dict(result, case=case_name, variant=name, repeat=repeat + 1, warmup=False))
            compare_outputs(output / case_name / ("original-" + str(repeat + 1)), output / case_name / ("optimized-" + str(repeat + 1)))
        medians = {}
        for name, _ in variants:
            runs = [run for run in report["runs"] if run["case"] == case_name and run["variant"] == name and not run["warmup"]]
            medians[name] = {"median_wall_seconds": statistics.median(run["wall_seconds"] for run in runs),
                             "median_cpu_seconds": statistics.median(run["cpu_seconds"] for run in runs),
                             "median_peak_working_set_bytes": statistics.median(run["peak_working_set_bytes"] for run in runs),
                             "median_gc_events": statistics.median(run["gc_events"] for run in runs)}
        report["summary"].append({"case": case_name, **medians, "outputs_equal_except_grd_created": True,
                                  "wall_speedup": medians["original"]["median_wall_seconds"] / medians["optimized"]["median_wall_seconds"]})
        print(case_name + ": " + json.dumps(report["summary"][-1]), flush=True)
        (output / "report.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    if not args.skip_profiles:
        for case_name, inputs, extension, flags in [cases[0], cases[4], cases[3]]:
            for name, jar in variants:
                destination = output / ("profile-" + case_name) / name
                destination.mkdir(parents=True)
                result = invoke(command_for(jar, inputs, extension, flags, destination, profile=True), destination)
                report["profiles"].append(dict(result, case=case_name, variant=name, **profile_summary(destination / "cpu.hprof.txt")))
            compare_outputs(output / ("profile-" + case_name) / "original", output / ("profile-" + case_name) / "optimized")
    report["completed"] = True
    (output / "report.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print("Benchmark report: " + str(output / "report.json"))


if __name__ == "__main__":
    main()
