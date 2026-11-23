"""Sample the concurrent working set and cumulative process-tree counters."""

from __future__ import annotations

import ctypes
from ctypes import wintypes
import os
import threading
import time


class WindowsProcessEntry(ctypes.Structure):
    _fields_ = [
        ("size", wintypes.DWORD), ("usage", wintypes.DWORD), ("pid", wintypes.DWORD),
        ("heap", ctypes.c_size_t), ("module", wintypes.DWORD), ("threads", wintypes.DWORD),
        ("parent", wintypes.DWORD), ("priority", wintypes.LONG), ("flags", wintypes.DWORD),
        ("name", wintypes.WCHAR * 260),
    ]


class WindowsMemory(ctypes.Structure):
    _fields_ = [
        ("size", wintypes.DWORD), ("faults", wintypes.DWORD),
        ("peak", ctypes.c_size_t), ("resident", ctypes.c_size_t),
        ("paged_peak", ctypes.c_size_t), ("paged", ctypes.c_size_t),
        ("nonpaged_peak", ctypes.c_size_t), ("nonpaged", ctypes.c_size_t),
        ("pagefile", ctypes.c_size_t), ("pagefile_peak", ctypes.c_size_t),
    ]


class WindowsIO(ctypes.Structure):
    _fields_ = [(name, ctypes.c_ulonglong) for name in ("read_count", "write_count", "other_count", "read_bytes", "write_bytes", "other_bytes")]


def windows_probe(root: int) -> list[tuple]:
    kernel = ctypes.windll.kernel32
    psapi = ctypes.windll.psapi
    kernel.CreateToolhelp32Snapshot.restype = wintypes.HANDLE
    kernel.OpenProcess.restype = wintypes.HANDLE
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]
    psapi.GetProcessMemoryInfo.argtypes = [wintypes.HANDLE, ctypes.POINTER(WindowsMemory), wintypes.DWORD]
    kernel.GetProcessTimes.argtypes = [wintypes.HANDLE] + [ctypes.POINTER(wintypes.FILETIME)] * 4
    kernel.GetProcessIoCounters.argtypes = [wintypes.HANDLE, ctypes.POINTER(WindowsIO)]

    def timestamp(ft):
        return (int(ft.dwHighDateTime) << 32) + int(ft.dwLowDateTime)

    snapshot = kernel.CreateToolhelp32Snapshot(2, 0)
    if snapshot == ctypes.c_void_p(-1).value:
        raise ctypes.WinError()
    try:
        kernel.Process32FirstW.argtypes = [wintypes.HANDLE, ctypes.POINTER(WindowsProcessEntry)]
        kernel.Process32NextW.argtypes = kernel.Process32FirstW.argtypes
        entry = WindowsProcessEntry()
        entry.size = ctypes.sizeof(entry)
        parents = {}
        valid = kernel.Process32FirstW(snapshot, ctypes.byref(entry))
        while valid:
            parents.setdefault(int(entry.parent), []).append(int(entry.pid))
            valid = kernel.Process32NextW(snapshot, ctypes.byref(entry))
    finally:
        kernel.CloseHandle(snapshot)
    pids = [root]
    seen = set(pids)
    for pid in pids:
        fresh = [child for child in parents.get(pid, []) if child not in seen]
        pids.extend(fresh)
        seen.update(fresh)

    found = []
    for pid in pids:
        handle = kernel.OpenProcess(0x1000, False, pid)  # PROCESS_QUERY_LIMITED_INFORMATION
        if not handle:
            continue
        try:
            birth, exit_time, system, user = [wintypes.FILETIME() for _ in range(4)]
            if not kernel.GetProcessTimes(handle, ctypes.byref(birth), ctypes.byref(exit_time), ctypes.byref(system), ctypes.byref(user)):
                continue
            memory, io = WindowsMemory(), WindowsIO()
            memory.size = ctypes.sizeof(memory)
            psapi.GetProcessMemoryInfo(handle, ctypes.byref(memory), memory.size)
            kernel.GetProcessIoCounters(handle, ctypes.byref(io))
            found.append(((pid, timestamp(birth)), memory.resident,
                          (timestamp(system) + timestamp(user)) / 10_000_000, io.read_bytes, io.write_bytes))
        finally:
            kernel.CloseHandle(handle)
    return found


def psutil_probe(root: int) -> list[tuple]:
    import psutil

    try:
        source = psutil.Process(root)
        children = source.children(recursive=True)
    except (psutil.NoSuchProcess, psutil.AccessDenied):
        return []
    found = []
    for process in [source, *children]:
        try:
            times = process.cpu_times()
            try:
                io = process.io_counters()
                read_bytes, write_bytes = io.read_bytes, io.write_bytes
            except (psutil.AccessDenied, AttributeError):
                read_bytes = write_bytes = 0
            found.append(((process.pid, process.create_time()), process.memory_info().rss,
                          times.user + times.system, read_bytes, write_bytes))
        except (psutil.NoSuchProcess, psutil.AccessDenied):
            pass
    return found


class ProcessStats:
    def __init__(self, pid: int, interval: float = 0.5):
        self.pid = pid
        self.interval = interval
        self.done = threading.Event()
        self.thread = threading.Thread(target=self._watch, daemon=True)
        self.first = {}
        self.last = {}
        self.peak = 0
        self.samples = 0
        self.error = None
        self.elapsed = None
        self.probe = windows_probe if os.name == "nt" else psutil_probe

    def __enter__(self):
        self.started = time.perf_counter()
        self._try_read(first=True)
        self.thread.start()
        return self

    def __exit__(self, *_):
        self.done.set()
        self.thread.join()
        self._try_read(first=False)
        self.elapsed = time.perf_counter() - self.started

    def _watch(self):
        while not self.done.wait(self.interval):
            self._try_read(first=False)

    def _try_read(self, first: bool):
        try:
            entries = self.probe(self.pid)
        except (OSError, ImportError) as error:
            self.error = str(error)
            return
        self.samples += 1
        if first and entries:
            for key, _, cpu, read, write in entries:
                if key[0] == self.pid:
                    self.first[key] = (cpu, read, write)
        self.peak = max(self.peak, sum(entry[1] for entry in entries))
        for key, _, cpu, read, write in entries:
            self.last[key] = (cpu, read, write)

    def result(self, cores: int | None = None) -> dict:
        measurement = {"sampleIntervalSeconds": self.interval, "samples": self.samples,
                       "observedProcesses": len(self.last), "wallSeconds": self.elapsed}
        if not self.last:
            measurement["status"] = "unavailable"
            measurement["error"] = self.error or "No live child process was sampled"
            return measurement
        cpu = sum(max(0.0, end[0] - self.first.get(key, (0.0, 0, 0))[0]) for key, end in self.last.items())
        read = sum(max(0, end[1] - self.first.get(key, (0.0, 0, 0))[1]) for key, end in self.last.items())
        write = sum(max(0, end[2] - self.first.get(key, (0.0, 0, 0))[2]) for key, end in self.last.items())
        measurement.update({"status": "sampled", "cpuSeconds": cpu, "peakConcurrentWorkingSetBytes": self.peak,
                            "approximateProcessReadBytes": read, "approximateProcessWriteBytes": write})
        if cores and self.elapsed:
            measurement["cores"] = cores
            measurement["cpuUsageFraction"] = cpu / (self.elapsed * cores)
        return measurement
