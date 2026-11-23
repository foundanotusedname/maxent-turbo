"""File identity and host information for the projection measurement scripts."""

from __future__ import annotations

import ctypes
import hashlib
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess


def sha256_file(path: Path) -> str:
    with path.open("rb") as handle:
        return hashlib.file_digest(handle, "sha256").hexdigest()


def identity(path: Path) -> dict:
    path = path.resolve(strict=True)
    before = path.stat()
    sha = sha256_file(path)
    after = path.stat()
    if (before.st_size, before.st_mtime_ns, before.st_ino) != (after.st_size, after.st_mtime_ns, after.st_ino):
        raise ValueError(f"File changed during hashing: {path}")
    return {"path": path.as_posix(), "bytes": before.st_size, "sha256": sha}


def check_identity(record: dict) -> None:
    path = Path(record["path"])
    if path.stat().st_size != record["bytes"] or sha256_file(path) != record["sha256"]:
        raise ValueError(f"Input differs from the manifest: {path}")


def write_json(path: Path, payload: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    pending = path.with_suffix(path.suffix + ".pending")
    with pending.open("w", encoding="utf-8", newline="\n") as handle:
        json.dump(payload, handle, ensure_ascii=False, allow_nan=False, indent=2, sort_keys=True)
        handle.write("\n")
        handle.flush()
        os.fsync(handle.fileno())
    pending.replace(path)


def read_json(path: Path) -> dict:
    with path.open(encoding="utf-8-sig") as handle:
        return json.load(handle)


def lookup_rscript() -> str | None:
    rscript = shutil.which("Rscript")
    if not rscript and os.name == "nt":
        programs = Path(os.environ.get("ProgramFiles", "C:/Program Files"))
        installed = list(programs.glob("R/R-*/bin/Rscript.exe"))
        if installed:
            rscript = str(max(installed, key=lambda path: tuple(int(x) for x in path.parents[1].name[2:].split("."))))
    return rscript


def command_version(command: list[str]) -> str | None:
    try:
        result = subprocess.run(command, capture_output=True, text=True, errors="replace", timeout=25)
        if result.returncode == 0:
            return (result.stdout or result.stderr).strip()
    except (OSError, subprocess.TimeoutExpired):
        pass
    return None


def cpu_layout() -> dict:
    """Record available hardware threads and identify physical core groups where possible."""
    logical = os.cpu_count() or 1
    if os.name != "nt":
        available = sorted(os.sched_getaffinity(0)) if hasattr(os, "sched_getaffinity") else list(range(logical))
        groups = {}
        for cpu in available:
            base = Path(f"/sys/devices/system/cpu/cpu{cpu}/topology")
            try:
                core = ((base / "physical_package_id").read_text(), (base / "core_id").read_text())
                groups.setdefault(core, []).append(cpu)
            except OSError:
                groups = {}
                break
        return {"logicalCpus": logical, "affinity": available, "physicalCoreGroups": list(groups.values())}

    kernel = ctypes.windll.kernel32
    process = ctypes.c_void_p(kernel.GetCurrentProcess())
    allowed = ctypes.c_size_t()
    system = ctypes.c_size_t()
    if not kernel.GetProcessAffinityMask(process, ctypes.byref(allowed), ctypes.byref(system)):
        return {"logicalCpus": logical, "affinity": list(range(logical)), "physicalCoreGroups": []}
    available = [cpu for cpu in range(allowed.value.bit_length()) if allowed.value & (1 << cpu)]
    size = ctypes.c_ulong()
    groups = []
    # Relationship type 0 lists processor cores and their hardware threads.
    kernel.GetLogicalProcessorInformationEx(0, None, ctypes.byref(size))
    if size.value:
        buffer = ctypes.create_string_buffer(size.value)
        if kernel.GetLogicalProcessorInformationEx(0, buffer, ctypes.byref(size)):
            pointer_size = ctypes.sizeof(ctypes.c_size_t)
            offset = 0
            while offset < size.value:
                _, record_size = struct.unpack_from("<II", buffer, offset)
                group_count = struct.unpack_from("<H", buffer, offset + 30)[0]
                for index in range(group_count):
                    group_offset = offset + 32 + (pointer_size + 8) * index
                    mask, group = struct.unpack_from("<QH" if pointer_size == 8 else "<IH", buffer, group_offset)
                    if group == 0:
                        active = [cpu for cpu in available if mask & (1 << cpu)]
                        if active:
                            groups.append(active)
                if record_size < 32:
                    break
                offset += record_size
    return {"logicalCpus": logical, "affinity": available, "physicalCoreGroups": groups}


def pin_cores(count: int) -> list[int]:
    groups = cpu_layout()["physicalCoreGroups"]
    if len(groups) < count:
        raise ValueError(f"Requested {count} physical cores, found {len(groups)}")
    chosen = sorted(group[0] for group in groups[:count])
    if os.name == "nt":
        kernel = ctypes.windll.kernel32
        process = ctypes.c_void_p(kernel.GetCurrentProcess())
        if not kernel.SetProcessAffinityMask(process, ctypes.c_size_t(sum(1 << cpu for cpu in chosen))):
            raise ctypes.WinError()
    else:
        os.sched_setaffinity(0, chosen)
    return chosen
