"""Shared portable utilities for the MaxEnt Turbo SoftwareX benchmark suite."""

from __future__ import annotations

import ctypes
from ctypes import wintypes
import glob
import hashlib
import json
import math
import os
from pathlib import Path
import platform
import shutil
import statistics
import subprocess
import sys
import threading
import time


ROOT = Path(__file__).resolve().parents[2]


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def write_json(path: Path, data: object) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")


def summarize(values: list[float]) -> dict:
    if not values:
        return {"n": 0}
    s = sorted(float(v) for v in values)
    n = len(s)
    med = statistics.median(s)
    if n >= 4:
        qs = statistics.quantiles(s, n=4, method="inclusive")
        p25, p75 = qs[0], qs[2]
    else:
        p25, p75 = s[0], s[-1]
    return {
        "n": n,
        "values": s,
        "median": med,
        "iqr": p75 - p25,
        "p25": p25,
        "p75": p75,
        "min": s[0],
        "max": s[-1],
        "mean": statistics.fmean(s),
        "stdev": statistics.stdev(s) if n > 1 else 0.0,
    }


def find_rscript(explicit: str | None = None) -> str | None:
    if explicit:
        return explicit if Path(explicit).is_file() else None
    found = shutil.which("Rscript")
    if found:
        return found
    if os.name == "nt":
        candidates = sorted(glob.glob(r"C:\Program Files\R\R-*\bin\x64\Rscript.exe"), reverse=True)
        if candidates:
            return candidates[0]
    return None


def find_java(explicit: str | None = None) -> str:
    if explicit:
        return str(Path(explicit).resolve(strict=True))
    java_home = os.environ.get("JAVA_HOME")
    suffix = ".exe" if os.name == "nt" else ""
    if java_home:
        cand = Path(java_home) / "bin" / f"java{suffix}"
        if cand.is_file():
            return str(cand.resolve())
    found = shutil.which("java")
    if found:
        return found
    raise FileNotFoundError("Cannot locate java executable; pass --java or set JAVA_HOME")


def collect_environment(java: str, rscript: str | None = None, jars: dict[str, Path] | None = None) -> dict:
    env: dict = {
        "timestamp": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "platform": platform.platform(),
        "system": platform.system(),
        "machine": platform.machine(),
        "processor": platform.processor(),
        "logical_cpus": os.cpu_count(),
        "python": sys.version.split()[0],
    }
    try:
        jv = subprocess.run([java, "-version"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        env["java"] = jv.stdout.strip().splitlines()[0]
    except OSError:
        env["java"] = "unknown"

    if os.name == "nt":
        class MEMORYSTATUSEX(ctypes.Structure):
            _fields_ = [
                ("dwLength", wintypes.DWORD),
                ("dwMemoryLoad", wintypes.DWORD),
                ("ullTotalPhys", ctypes.c_ulonglong),
                ("ullAvailPhys", ctypes.c_ulonglong),
                ("ullTotalPageFile", ctypes.c_ulonglong),
                ("ullAvailPageFile", ctypes.c_ulonglong),
                ("ullTotalVirtual", ctypes.c_ulonglong),
                ("ullAvailVirtual", ctypes.c_ulonglong),
                ("ullAvailExtendedVirtual", ctypes.c_ulonglong),
            ]
        st = MEMORYSTATUSEX()
        st.dwLength = ctypes.sizeof(st)
        if ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(st)):
            env["total_ram_gib"] = round(st.ullTotalPhys / (1024 ** 3), 2)
    else:
        try:
            for line in Path("/proc/meminfo").read_text().splitlines():
                if line.startswith("MemTotal:"):
                    env["total_ram_gib"] = round(int(line.split()[1]) / (1024 ** 2), 2)
                    break
        except OSError:
            pass

    for mod in ("numpy", "scipy", "sklearn", "rasterio", "matplotlib"):
        try:
            m = __import__(mod)
            env[f"py_{mod}"] = getattr(m, "__version__", "installed")
        except ImportError:
            pass

    if rscript:
        try:
            r = subprocess.run(
                [rscript, "-e", "cat(R.version.string, '| terra:', as.character(packageVersion('terra')), '\\n')"],
                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=15,
            )
            if r.returncode == 0:
                env["r"] = r.stdout.strip()
        except Exception:
            pass

    if jars:
        env["jars"] = {k: {"path": str(v), "sha256": sha256_file(v)} for k, v in jars.items() if v.is_file()}
    return env


# --- Cross-platform process-tree resource monitor (zero third-party dependencies) ---

if os.name == "nt":
    class _WinProcessEntry(ctypes.Structure):
        _fields_ = [
            ("size", wintypes.DWORD), ("usage", wintypes.DWORD), ("pid", wintypes.DWORD),
            ("heap", ctypes.c_size_t), ("module", wintypes.DWORD), ("threads", wintypes.DWORD),
            ("parent", wintypes.DWORD), ("priority", wintypes.LONG), ("flags", wintypes.DWORD),
            ("name", wintypes.WCHAR * 260),
        ]

    class _WinMem(ctypes.Structure):
        _fields_ = [
            ("size", wintypes.DWORD), ("faults", wintypes.DWORD),
            ("peak", ctypes.c_size_t), ("resident", ctypes.c_size_t),
            ("paged_peak", ctypes.c_size_t), ("paged", ctypes.c_size_t),
            ("nonpaged_peak", ctypes.c_size_t), ("nonpaged", ctypes.c_size_t),
            ("pagefile", ctypes.c_size_t), ("pagefile_peak", ctypes.c_size_t),
        ]

    class _WinIO(ctypes.Structure):
        _fields_ = [
            (n, ctypes.c_ulonglong)
            for n in ("read_count", "write_count", "other_count", "read_bytes", "write_bytes", "other_bytes")
        ]

    def _probe_tree(root_pid: int) -> list[tuple]:
        kernel = ctypes.windll.kernel32
        psapi = ctypes.windll.psapi
        kernel.CreateToolhelp32Snapshot.restype = wintypes.HANDLE
        kernel.OpenProcess.restype = wintypes.HANDLE
        kernel.CloseHandle.argtypes = [wintypes.HANDLE]
        psapi.GetProcessMemoryInfo.argtypes = [wintypes.HANDLE, ctypes.POINTER(_WinMem), wintypes.DWORD]
        kernel.GetProcessTimes.argtypes = [wintypes.HANDLE] + [ctypes.POINTER(wintypes.FILETIME)] * 4
        kernel.GetProcessIoCounters.argtypes = [wintypes.HANDLE, ctypes.POINTER(_WinIO)]

        def ts(ft):
            return (int(ft.dwHighDateTime) << 32) + int(ft.dwLowDateTime)

        snap = kernel.CreateToolhelp32Snapshot(2, 0)
        if snap == ctypes.c_void_p(-1).value:
            return []
        try:
            kernel.Process32FirstW.argtypes = [wintypes.HANDLE, ctypes.POINTER(_WinProcessEntry)]
            kernel.Process32NextW.argtypes = kernel.Process32FirstW.argtypes
            entry = _WinProcessEntry()
            entry.size = ctypes.sizeof(entry)
            children_map: dict[int, list[int]] = {}
            ok = kernel.Process32FirstW(snap, ctypes.byref(entry))
            while ok:
                children_map.setdefault(int(entry.parent), []).append(int(entry.pid))
                ok = kernel.Process32NextW(snap, ctypes.byref(entry))
        finally:
            kernel.CloseHandle(snap)

        pids = [root_pid]
        seen = {root_pid}
        for p in pids:
            for c in children_map.get(p, []):
                if c not in seen:
                    seen.add(c)
                    pids.append(c)

        out = []
        for pid in pids:
            h = kernel.OpenProcess(0x1000, False, pid)
            if not h:
                continue
            try:
                birth, ext, sys_t, usr_t = [wintypes.FILETIME() for _ in range(4)]
                if not kernel.GetProcessTimes(h, ctypes.byref(birth), ctypes.byref(ext), ctypes.byref(sys_t), ctypes.byref(usr_t)):
                    continue
                mem, io = _WinMem(), _WinIO()
                mem.size = ctypes.sizeof(mem)
                psapi.GetProcessMemoryInfo(h, ctypes.byref(mem), mem.size)
                kernel.GetProcessIoCounters(h, ctypes.byref(io))
                out.append(((pid, ts(birth)), mem.resident, mem.peak,
                            (ts(sys_t) + ts(usr_t)) / 10_000_000.0, io.read_bytes, io.write_bytes))
            finally:
                kernel.CloseHandle(h)
        return out
else:
    _CLK_TCK = os.sysconf(os.sysconf_names["SC_CLK_TCK"])

    def _probe_tree(root_pid: int) -> list[tuple]:
        children_map: dict[int, list[int]] = {}
        stats: dict[int, tuple[int, float, int]] = {}
        for entry in Path("/proc").iterdir():
            if not entry.name.isdigit():
                continue
            pid = int(entry.name)
            try:
                raw = (entry / "stat").read_text()
                rparen = raw.rfind(")")
                fields = raw[rparen + 2:].split()
                ppid = int(fields[1])
                utime = int(fields[11])
                stime = int(fields[12])
                starttime = int(fields[19])
                children_map.setdefault(ppid, []).append(pid)
                stats[pid] = (starttime, (utime + stime) / _CLK_TCK, ppid)
            except (OSError, ValueError, IndexError):
                continue
        if root_pid not in stats:
            return []
        pids = [root_pid]
        seen = {root_pid}
        for p in pids:
            for c in children_map.get(p, []):
                if c not in seen:
                    seen.add(c)
                    pids.append(c)
        out = []
        for pid in pids:
            if pid not in stats:
                continue
            starttime, cpu_s, _ = stats[pid]
            rss = peak = rbytes = wbytes = 0
            try:
                for line in Path(f"/proc/{pid}/status").read_text().splitlines():
                    if line.startswith("VmRSS:"):
                        rss = int(line.split()[1]) * 1024
                    elif line.startswith("VmHWM:"):
                        peak = int(line.split()[1]) * 1024
            except OSError:
                continue
            try:
                for line in Path(f"/proc/{pid}/io").read_text().splitlines():
                    if line.startswith("read_bytes:"):
                        rbytes = int(line.split()[1])
                    elif line.startswith("write_bytes:"):
                        wbytes = int(line.split()[1])
            except OSError:
                pass
            out.append(((pid, starttime), rss, max(rss, peak), cpu_s, rbytes, wbytes))
        return out


class ProcessTreeMonitor:
    """Monitors peak concurrent resident memory, CPU time, and I/O of a subprocess tree."""

    def __init__(self, pid: int, interval: float = 0.1):
        self.pid = pid
        self.interval = interval
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._loop, daemon=True)
        self.peak_concurrent_bytes = 0
        self.peak_single_hwm_bytes = 0
        self.last: dict[tuple, tuple[float, int, int]] = {}
        self.samples = 0

    def start(self) -> "ProcessTreeMonitor":
        self._sample()
        self._thread.start()
        return self

    def stop(self) -> dict:
        self._stop.set()
        self._thread.join()
        self._sample()
        cpu_s = sum(v[0] for v in self.last.values())
        read_b = sum(v[1] for v in self.last.values())
        write_b = sum(v[2] for v in self.last.values())
        return {
            "samples": self.samples,
            "observed_processes": len(self.last),
            "peak_rss_mib": round(max(self.peak_concurrent_bytes, self.peak_single_hwm_bytes) / (1024 ** 2), 2),
            "peak_concurrent_rss_mib": round(self.peak_concurrent_bytes / (1024 ** 2), 2),
            "cpu_seconds": round(cpu_s, 3),
            "read_bytes": read_b,
            "write_bytes": write_b,
        }

    def _loop(self) -> None:
        while not self._stop.wait(self.interval):
            self._sample()

    def _sample(self) -> None:
        entries = _probe_tree(self.pid)
        if not entries:
            return
        self.samples += 1
        concurrent = sum(e[1] for e in entries)
        if concurrent > self.peak_concurrent_bytes:
            self.peak_concurrent_bytes = concurrent
        for key, rss, peak, cpu_s, rb, wb in entries:
            if peak > self.peak_single_hwm_bytes:
                self.peak_single_hwm_bytes = peak
            self.last[key] = (cpu_s, rb, wb)


def run_monitored(cmd: list[str], cwd: Path | None = None, env: dict | None = None, interval: float = 0.1) -> dict:
    t0 = time.perf_counter()
    proc = subprocess.Popen(
        [str(c) for c in cmd],
        cwd=str(cwd) if cwd else None,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    mon = ProcessTreeMonitor(proc.pid, interval=interval).start()
    stdout, stderr = proc.communicate()
    stats = mon.stop()
    wall = time.perf_counter() - t0
    return {
        "returncode": proc.returncode,
        "wall_seconds": round(wall, 4),
        "stdout": stdout.decode("utf-8", "replace"),
        "stderr": stderr.decode("utf-8", "replace"),
        "resources": stats,
    }


def stage_model_archive(
    java: str,
    matrix_jar: Path,
    source_dir: Path,
    species_id: str,
    target_dir: Path,
    include_diagnostics: bool = False,
) -> Path:
    """Import a legacy MaxEnt output directory into a verified ModelArchive if not already staged."""
    if (target_dir / "model.json").is_file():
        return target_dir
    target_dir.parent.mkdir(parents=True, exist_ok=True)
    req_file = target_dir.parent / f".import_{species_id}.json"
    req_file.write_text(json.dumps({
        "sourceDirectory": str(source_dir),
        "speciesId": species_id,
        "outputDirectory": str(target_dir),
        "includeDiagnostics": include_diagnostics,
        "defaults": {"outputformat": "cloglog", "doclamp": True},
    }), encoding="utf-8")
    try:
        res = subprocess.run(
            [java, "-Xmx256m", "-jar", str(matrix_jar), "model-import", str(req_file)],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, check=True,
        )
        payload = json.loads(res.stdout)
        if not payload.get("ok"):
            raise RuntimeError(f"model-import failed for {species_id}: {payload}")
    finally:
        if req_file.exists():
            req_file.unlink()
    return target_dir
