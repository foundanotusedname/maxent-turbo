"""Bounded MXE interoperability for the independent original-Java oracle."""

from __future__ import annotations

from contextlib import ExitStack
import gzip
import math
from pathlib import Path
import struct
import warnings

import numpy as np
import rasterio
from rasterio.transform import Affine

from raster_audit import row_windows


_STREAM_MAGIC = bytes.fromhex("ac ed 00 05")
_HEADER = struct.Struct(">dddiiii")
_NODATA = -9999
_FLOAT32 = 1


class FloatMxe:
    def __init__(self, path: Path):
        self.path = path
        self.handle = None
        self.remaining = 0

    def __enter__(self):
        self.handle = gzip.open(self.path, "rb")
        try:
            if self.handle.read(4) != _STREAM_MAGIC:
                raise ValueError(f"Missing MXE stream signature: {self.path}")
            self.left, self.bottom, self.cell, self.height, self.width, self.nodata, code = _HEADER.unpack(self._payload(_HEADER.size))
            if self.width <= 0 or self.height <= 0 or code != _FLOAT32:
                raise ValueError(f"Expected a nonempty Float32 MXE: {self.path}")
        except BaseException:
            self.handle.close()
            raise
        return self

    def __exit__(self, *_):
        self.handle.close()

    def _payload(self, size: int) -> bytearray:
        result = bytearray(size)
        position = 0
        while position < size:
            if not self.remaining:
                tag = self.handle.read(1)
                if tag == b"\x77":
                    self.remaining = int.from_bytes(self.handle.read(1), "big")
                elif tag == b"\x7a":
                    self.remaining = int.from_bytes(self.handle.read(4), "big")
                else:
                    raise ValueError(f"Unexpected block tag in MXE: {tag.hex()} in {self.path}")
                if not self.remaining or self.remaining > 1024:
                    raise ValueError(f"Invalid block length in MXE: {self.path}")
            count = min(size - position, self.remaining)
            chunk = self.handle.read(count)
            if len(chunk) != count:
                raise ValueError(f"Truncated MXE payload: {self.path}")
            result[position:position + count] = chunk
            position += count
            self.remaining -= count
        return result

    def read(self, rows: int) -> np.ndarray:
        values = np.frombuffer(self._payload(rows * self.width * 4), dtype=">f4")
        return values.reshape(rows, self.width).astype(np.float32, copy=False)

    def verify_end(self):
        if self.remaining or self.handle.read(1):
            raise ValueError(f"MXE has extra payload: {self.path}")


def write_blocks(handle, raw) -> None:
    records = bytearray()
    data = memoryview(raw).cast("B")
    for offset in range(0, len(data), 1024):
        part = data[offset:offset + 1024]
        records.extend(b"\x7a")
        records.extend(struct.pack(">I", len(part)))
        records.extend(part)
    handle.write(records)


def source_to_mxe(source_path: Path, target_path: Path, geometry: dict) -> None:
    """Keep the exact source Float32 values and use the same grid header for all layers."""
    a, b, c, d, e, f = geometry["transform"]
    if b or d or a <= 0 or not math.isclose(a, -e, rel_tol=1e-12):
        raise ValueError("The legacy MXE input reference needs north-up square pixels")
    width, height = geometry["width"], geometry["height"]
    header = _HEADER.pack(c, f + height * e, a, height, width, _NODATA, _FLOAT32)
    with rasterio.Env(GDAL_CACHEMAX=64 * 1024**2), rasterio.open(source_path) as source, target_path.open("xb") as raw:
        if (source.width, source.height) != (width, height):
            raise ValueError(f"Input dimensions differ: {source_path}")
        reference = Affine(a, b, c, d, e, f)
        to_pixel = ~reference
        for point in ((0, 0), (width, 0), (0, height), (width, height)):
            actual = to_pixel * (source.transform * point)
            if any(abs(actual[i] - point[i]) > 1e-8 for i in (0, 1)):
                raise ValueError(f"Legacy input does not align with the scenario: {source_path}")
        with gzip.GzipFile(fileobj=raw, filename="", mode="wb", mtime=0, compresslevel=1) as target:
            target.write(_STREAM_MAGIC)
            write_blocks(target, header)
            for window in row_windows(width, height):
                observed = source.read(1, window=window, masked=True).astype(np.float32, copy=False)
                mask = np.ma.getmaskarray(observed) | ~np.isfinite(observed.data)
                if np.any((observed.data == _NODATA) & ~mask):
                    raise ValueError(f"A valid source pixel collides with the legacy MXE sentinel: {source_path}")
                cells = np.where(mask, _NODATA, observed.data).astype(">f4")
                write_blocks(target, cells)


def native_products(paths: list[Path], targets: dict[str, Path], geometry: dict, threshold: float) -> None:
    """Independently reduce original MXE member values in float32 intervals."""
    width, height = geometry["width"], geometry["height"]
    recipe = {"driver": "GTiff", "width": width, "height": height, "count": 1,
              "transform": Affine(*geometry["transform"]), "crs": f"EPSG:{geometry['epsg']}",
              "compress": "deflate", "tiled": True, "blockxsize": 256, "blockysize": 256, "BIGTIFF": "IF_SAFER"}
    with ExitStack() as scope:
        scope.enter_context(rasterio.Env(GDAL_CACHEMAX=64 * 1024**2))
        readers = [scope.enter_context(FloatMxe(path)) for path in paths]
        if any((reader.width, reader.height) != (width, height) for reader in readers):
            raise ValueError("Original MXE projections do not share the frozen grid")
        writers = {}
        for key, path in targets.items():
            dtype, nodata = ("uint8", 255) if key == "binary" else ("float32", _NODATA)
            writers[key] = scope.enter_context(rasterio.open(path, "w", **recipe, dtype=dtype, nodata=nodata))
            writers[key].update_tags(AREA_OR_POINT=geometry["pixelReference"])
        for window in row_windows(width, height, max_cells=500_000):
            values = []
            for reader in readers:
                data = reader.read(int(window.height))
                values.append(np.where(np.isfinite(data) & (data != reader.nodata), data, np.float32(np.nan)))
            stack = np.stack(values)
            with warnings.catch_warnings():
                warnings.simplefilter("ignore", RuntimeWarning)
                mean = np.nanmean(stack, axis=0, dtype=np.float32)
                std = np.nanstd(stack, axis=0, dtype=np.float32)
            good = np.isfinite(mean)
            writers["mean"].write(np.where(good, mean, _NODATA), 1, window=window)
            writers["std"].write(np.where(good, std, _NODATA), 1, window=window)
            binary = np.where(good, mean.astype(np.float64) >= threshold, 255).astype(np.uint8)
            writers["binary"].write(binary, 1, window=window)
        for reader in readers:
            reader.verify_end()
