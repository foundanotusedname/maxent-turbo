"""Process and result adapters for the MaxEnt 2.0 JAR."""

from __future__ import annotations

from collections.abc import Callable, Iterator, Mapping
from contextlib import contextmanager
from copy import deepcopy
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from typing import Any, BinaryIO, Optional, Protocol, TYPE_CHECKING, Union

if TYPE_CHECKING:
    from rasterio.io import DatasetReader


class _PydanticV2Model(Protocol):
    def model_dump(self, *, mode: str, by_alias: bool) -> Any: ...


class _PydanticV1Model(Protocol):
    def json(self, *, by_alias: bool) -> str: ...


_Path = Union[str, os.PathLike[str]]
_Request = Union[_Path, Mapping[str, Any], _PydanticV2Model, _PydanticV1Model]
_JsonObject = dict[str, Any]
_ProgressCallback = Callable[[_JsonObject], None]


class MatrixError(RuntimeError):
    """An unsuccessful matrix command or an invalid response from the JAR."""

    def __init__(self, code: str, message: str, *, returncode: Optional[int] = None,
                 stderr: str = "", details: Optional[_JsonObject] = None) -> None:
        super().__init__(message)
        self.code = code
        self.returncode = returncode
        self.stderr = stderr
        self.details = deepcopy(details) if details is not None else {}


class MatrixResult:
    """The completed projection result and its GeoTIFF inventory."""

    def __init__(self, data: Mapping[str, Any]) -> None:
        self._data = deepcopy(dict(data))

    def to_dict(self) -> _JsonObject:
        """Return a copy of the matrix CLI's result payload."""
        return deepcopy(self._data)

    def to_rasterio(self, product_id: str, *, model_id: Optional[str] = None,
                    scenario_id: Optional[str] = None) -> DatasetReader:
        """Open one GeoTIFF. Use its model or scenario ID to resolve repeated products.

        The caller owns the returned dataset and can close it with a with block.
        """
        matching = [
            artifact for artifact in self._data.get("artifacts", [])
            if artifact.get("productId") == product_id
            and (model_id is None or artifact.get("modelId") == model_id)
            and (scenario_id is None or artifact.get("scenarioId") == scenario_id)
        ]
        if not matching:
            raise KeyError(f"No raster for product {product_id!r} with model_id={model_id!r} "
                           f"and scenario_id={scenario_id!r}")
        if len(matching) != 1:
            raise ValueError(f"Product {product_id!r} matches {len(matching)} rasters. "
                             "Select a model_id or scenario_id to identify one raster.")

        try:
            import rasterio
        except ModuleNotFoundError as error:
            if error.name != "rasterio":
                raise
            raise ImportError("Install rasterio or the maxent-matrix[rasterio] extra to open GeoTIFFs") from error

        return rasterio.open(matching[0]["path"], "r")


class MatrixProjector:
    """Run a projection with Java from java_home, JAVA_HOME, or PATH.

    The JAR can be selected with jar_path or MAXENT_MATRIX_JAR. Editable installs
    also look in the release's bin directory and the repository's build directory.
    """

    def __init__(self, *, java_home: Optional[_Path] = None, jar_path: Optional[_Path] = None) -> None:
        self.java_path = _find_java(java_home)
        self.jar_path = _find_jar(jar_path)

    def run(self, request: _Request) -> MatrixResult:
        """Run a projection synchronously and return the completed result."""
        return self.run_streaming(request)

    def run_streaming(self, request: _Request, on_progress: Optional[_ProgressCallback] = None) -> MatrixResult:
        """Run with live NDJSON events delivered to on_progress on the calling thread.

        Requests may be dictionaries, Pydantic models, or JSON file paths. A relative
        JSON filename is resolved from the working directory. Paths inside the request
        must be absolute. Callback exceptions propagate after the CLI connection closes.
        """
        if on_progress is not None and not callable(on_progress):
            raise TypeError("on_progress must be callable")

        with _request_file(request) as request_path, tempfile.TemporaryFile() as diagnostic_log:
            try:
                process = subprocess.Popen(
                    self._command(request_path), stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                    stderr=diagnostic_log, creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0,
                )
            except OSError as error:
                raise MatrixError("JAVA_START_FAILED", f"Could not start Java at {self.java_path}. {error}") from error

            with process:
                stream = process.stdout
                assert stream is not None
                try:
                    envelope, error_event = _read_response(stream, on_progress)
                    returncode = process.wait()
                except BaseException:
                    stream.close()
                    _stop_after_disconnect(process)
                    raise

            stderr = _diagnostic_tail(diagnostic_log)
            return _result(envelope, error_event, returncode, stderr)

    def _command(self, request_path: Path) -> list[str]:
        return [str(self.java_path), "-jar", str(self.jar_path), "matrix-project", str(request_path), "--progress-events"]


def _find_java(java_home: Optional[_Path]) -> Path:
    executable = "java.exe" if os.name == "nt" else "java"
    home = java_home if java_home is not None else os.environ.get("JAVA_HOME")
    if home is not None:
        candidate = Path(home).expanduser() / "bin" / executable
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return candidate.resolve()
        if java_home is not None:
            raise FileNotFoundError(f"Expected an executable Java runtime at {candidate}")
    system_java = shutil.which(executable)
    if system_java is not None:
        return Path(system_java).resolve()
    raise FileNotFoundError("A Java runtime is required. Set java_home or JAVA_HOME, or put Java on PATH.")


def _find_jar(jar_path: Optional[_Path]) -> Path:
    selected = jar_path if jar_path is not None else os.environ.get("MAXENT_MATRIX_JAR") or None
    if selected is not None:
        candidate = Path(selected).expanduser().resolve()
        if not candidate.is_file():
            raise FileNotFoundError(f"No MaxEnt matrix JAR at {candidate}")
        return candidate

    root = Path(__file__).resolve().parents[2]
    for directory in ("bin", "build"):
        candidate = root / directory / "maxent-matrix.jar"
        if candidate.is_file():
            return candidate.resolve()
    raise FileNotFoundError("Could not find maxent-matrix.jar. Set jar_path or MAXENT_MATRIX_JAR.")


@contextmanager
def _request_file(request: _Request) -> Iterator[Path]:
    if isinstance(request, (str, os.PathLike)):
        path = Path(request).expanduser().resolve()
        if not path.is_file():
            raise FileNotFoundError(f"No matrix request JSON file at {path}")
        yield path
        return

    data = _request_data(request)
    stream = tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", newline="\n", prefix="maxent-matrix-",
                                         suffix=".json", delete=False)
    path = Path(stream.name)
    try:
        with stream:
            json.dump(data, stream, ensure_ascii=False, allow_nan=False, default=_encode_path)
            stream.write("\n")
        yield path
    finally:
        path.unlink(missing_ok=True)


def _request_data(request: Any) -> _JsonObject:
    data = request
    if not isinstance(data, Mapping):
        dump = getattr(request, "model_dump", None)
        if callable(dump):
            data = dump(mode="json", by_alias=True)
        else:
            legacy_json = getattr(request, "json", None)
            if callable(legacy_json):
                data = json.loads(legacy_json(by_alias=True))
    if not isinstance(data, Mapping):
        raise TypeError("Supply a matrix request dictionary, Pydantic object model, or path to a JSON file")
    return dict(data)


def _encode_path(value: Any) -> str:
    if isinstance(value, os.PathLike):
        return os.fsdecode(value)
    raise TypeError(f"Object of type {type(value).__name__} is not JSON serializable")


def _read_response(stream: BinaryIO, callback: Optional[_ProgressCallback]
                   ) -> tuple[Optional[_JsonObject], Optional[_JsonObject]]:
    envelope = None
    error_event = None
    for line in stream:
        if not line.strip():
            continue
        try:
            message = json.loads(line.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as error:
            raise MatrixError("INVALID_RESPONSE", "The matrix CLI did not send valid UTF-8 NDJSON") from error
        if not isinstance(message, dict) or envelope is not None:
            raise MatrixError("INVALID_RESPONSE", "Unexpected message in the matrix CLI response")

        if isinstance(message.get("event"), str):
            if message["event"] == "error":
                error_event = dict(message)
            if callback is not None:
                callback(message)
        elif isinstance(message.get("ok"), bool) and message.get("command") == "matrix-project":
            envelope = message
        else:
            raise MatrixError("INVALID_RESPONSE", "Expected a matrix progress event or result envelope")
    return envelope, error_event


def _stop_after_disconnect(process: subprocess.Popen[bytes]) -> None:
    # Give the Java coordinator time to request cancellation at a checkpoint when its event pipe closes.
    try:
        process.wait(timeout=2)
    except subprocess.TimeoutExpired:
        process.terminate()
        try:
            process.wait(timeout=2)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


def _diagnostic_tail(log: BinaryIO) -> str:
    log.seek(0, os.SEEK_END)
    log.seek(max(0, log.tell() - 65_536))
    return log.read().decode("utf-8", errors="replace")


def _result(envelope: Optional[_JsonObject], error_event: Optional[_JsonObject], returncode: int,
            stderr: str) -> MatrixResult:
    if envelope is None and error_event is None:
        code = "JAVA_EXITED" if returncode else "INVALID_RESPONSE"
        raise MatrixError(code, "The matrix CLI exited without a result envelope", returncode=returncode, stderr=stderr)

    if envelope is None or not envelope["ok"]:
        detail = error_event if envelope is None else envelope.get("error")
        detail = detail if isinstance(detail, dict) else {}
        raise MatrixError(str(detail.get("code") or "EXECUTION_FAILED"),
                          str(detail.get("message") or "MaxEnt matrix projection failed"),
                          returncode=returncode, stderr=stderr, details=detail)

    result = envelope.get("result")
    if returncode or not isinstance(result, dict):
        raise MatrixError("INVALID_RESPONSE", "The matrix CLI did not finish with a successful result",
                          returncode=returncode, stderr=stderr)
    return MatrixResult(result)
