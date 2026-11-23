"""Check raster coordinates, footprint, masks and values with independent GDAL bindings."""

from __future__ import annotations

from contextlib import ExitStack
from hashlib import sha256
import math
from pathlib import Path
import time

import numpy as np
import rasterio
from rasterio.windows import Window


def no_data_metadata(value):
    return str(value) if value is not None and not math.isfinite(value) else value


def row_windows(width: int, height: int, max_cells: int = 2_000_000):
    if max_cells < width:
        raise ValueError("Comparison window budget is smaller than one row")
    rows = max_cells // width
    for row in range(0, height, rows):
        yield Window(0, row, width, min(height - row, rows))


def compare_coordinates(candidate, reference) -> float:
    if (candidate.width, candidate.height, candidate.count, candidate.crs) != (
            reference.width, reference.height, reference.count, reference.crs):
        raise ValueError(f"Raster shape or CRS differs: {candidate.name}, {reference.name}")
    from_geo = ~reference.transform
    max_error = 0.0
    for point in ((0, 0), (candidate.width, 0), (0, candidate.height), (candidate.width, candidate.height)):
        mapped = from_geo * (candidate.transform * point)
        max_error = max(max_error, abs(mapped[0] - point[0]), abs(mapped[1] - point[1]))
    if max_error > 1e-8:
        raise ValueError(f"Raster alignment differs by {max_error:.12g} pixels: {candidate.name}, {reference.name}")
    a_ref = candidate.tags().get("AREA_OR_POINT", "Area")
    b_ref = reference.tags().get("AREA_OR_POINT", "Area")
    if a_ref != b_ref:
        raise ValueError(f"Pixel reference differs: {a_ref}, {b_ref}")
    return max_error


def compare_raster(candidate_path: Path, reference_path: Path | None = None, *,
                   binary: bool = False, require_nodata: bool = True) -> dict:
    started = time.perf_counter()
    with ExitStack() as resources:
        resources.enter_context(rasterio.Env(GDAL_CACHEMAX=64 * 1024**2))
        start_read = time.perf_counter()
        candidate = resources.enter_context(rasterio.open(candidate_path))
        candidate.read(1, window=Window(0, 0, min(512, candidate.width), min(512, candidate.height)))
        first_read = time.perf_counter() - start_read
        if candidate.count != 1:
            raise ValueError(f"Expected a one-band product: {candidate_path}")
        dtype = candidate.dtypes[0]
        nodata = no_data_metadata(candidate.nodata)
        reference = None
        geometry_delta = None
        if reference_path is not None:
            reference = resources.enter_context(rasterio.open(reference_path))
            geometry_delta = compare_coordinates(candidate, reference)
            if dtype != reference.dtypes[0]:
                raise ValueError(f"Raster sample type differs: {dtype}, {reference.dtypes[0]}")
            if require_nodata and nodata != no_data_metadata(reference.nodata):
                raise ValueError(f"Raster NoData tags differ: {nodata}, {reference.nodata}")
        valid_count = suitable_count = wrong_masks = wrong_values = 0
        first_difference = None
        mask_hash, value_hash = sha256(), sha256()
        digest_dtype = np.dtype(dtype).newbyteorder("<")
        for window in row_windows(candidate.width, candidate.height):
            data = candidate.read(1, window=window)
            valid = candidate.read_masks(1, window=window) != 0
            mask_hash.update(valid.tobytes())
            value_hash.update(data[valid].astype(digest_dtype, copy=False).tobytes())
            valid_count += int(np.count_nonzero(valid))
            if binary:
                positive = 10000 if dtype == "uint16" else 1
                if dtype not in ("uint8", "uint16") or np.any(valid & (data != 0) & (data != positive)):
                    raise ValueError(f"Unexpected category in {candidate_path}: starting row {window.row_off}")
                suitable_count += int(np.count_nonzero(valid & (data == positive)))
            if reference is None:
                continue
            expected = reference.read(1, window=window)
            expected_valid = reference.read_masks(1, window=window) != 0
            mask_delta = valid != expected_valid
            both_valid = valid & expected_valid
            if dtype == "float32":
                value_delta = (data.view(np.uint32) != expected.view(np.uint32)) & both_valid
            else:
                value_delta = (data != expected) & both_valid
            mask_count = int(np.count_nonzero(mask_delta))
            data_count = int(np.count_nonzero(value_delta))
            wrong_masks += mask_count
            wrong_values += data_count
            if first_difference is None and (mask_count or data_count):
                row, col = np.argwhere(mask_delta | value_delta)[0]
                first_difference = {"row": int(window.row_off + row), "column": int(col),
                                    "candidate": no_data_metadata(data[row, col].item()), "reference": no_data_metadata(expected[row, col].item()),
                                    "candidateValid": bool(valid[row, col]), "referenceValid": bool(expected_valid[row, col])}
        size = candidate_path.stat().st_size
        cells = candidate.width * candidate.height
        result = {"path": candidate_path.as_posix(), "reference": reference_path.as_posix() if reference_path else None,
                  "name": candidate_path.name, "width": candidate.width, "height": candidate.height, "dtype": dtype,
                  "epsg": candidate.crs.to_epsg() if candidate.crs is not None else None,
                  "transform": list(candidate.transform)[:6], "noData": nodata,
                  "pixelReference": candidate.tags().get("AREA_OR_POINT", "Area"), "geometryDeltaPixels": geometry_delta,
                  "bytes": size, "compression": candidate.compression.value if candidate.compression else "none",
                  "validCells": valid_count, "missingCells": cells - valid_count,
                  "maskSha256": mask_hash.hexdigest(), "validDataSha256": value_hash.hexdigest(),
                  "firstOpenAndReadSeconds": first_read, "validationSeconds": time.perf_counter() - started,
                  "reduction": 1 - size / (cells * digest_dtype.itemsize), "mismatchedMasks": wrong_masks,
                  "mismatchedValues": wrong_values, "firstDifference": first_difference}
        if binary:
            result["suitableCells"] = suitable_count
        return result
