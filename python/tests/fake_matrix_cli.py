import json
import os
from pathlib import Path
import sys
import time


def emit(message):
    sys.stdout.buffer.write(json.dumps(message, ensure_ascii=False).encode("utf-8") + b"\n")
    sys.stdout.buffer.flush()


def main():
    request_file = Path(sys.argv[1])
    request = json.loads(request_file.read_text(encoding="utf-8"))
    mode = request.get("test_mode")
    if mode == "fail":
        sys.stderr.buffer.write(b"x" * 256_000 + "\n后端诊断\n".encode("utf-8"))
        detail = {"code": "INVALID_REQUEST", "message": "缺少场景"}
        emit({"event": "error", **detail})
        emit({"ok": False, "command": "matrix-project", "error": detail})
        return 2
    if mode == "invalid_protocol":
        sys.stdout.write("not an NDJSON message\n")
        return 0

    emit({"event": "task_start", "total_scenarios": 1, "total_models": 2, "total_strips": 1})
    if request.get("inputVerification") == "none":
        emit({
            "event": "log",
            "message": "Skipped source raster SHA-256 audit for scenario [current] (metadata check only).",
        })
    if mode == "wait":
        time.sleep(6)
        Path(request["unexpected_exit_marker"]).touch()

    if "callback_marker" in request:
        marker = Path(request["callback_marker"])
        deadline = time.monotonic() + 8
        while not marker.is_file() and time.monotonic() < deadline:
            time.sleep(0.025)
        if not marker.is_file():
            raise RuntimeError("No live progress callback")

    emit({"event": "progress", "scenario": "当前", "completed_strips": 1, "percent": 100.0})
    emit({"event": "scenario_complete", "scenario": "当前"})
    result = {
        "request": request,
        "request_file": os.fspath(request_file),
        "artifacts": request.get("artifacts", []),
    }
    emit({"event": "task_complete", "result": result})
    emit({"ok": True, "command": "matrix-project", "result": result})
    return 0


if __name__ == "__main__":
    sys.exit(main())
