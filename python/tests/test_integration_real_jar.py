"""Real-JAR integration and parallel-determinism tests for the Python SDK."""

import hashlib
import importlib.util
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from maxent_matrix import MatrixProjector


def _sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _create_fixture_rasters(root: Path) -> dict[str, Path]:
    import numpy as np
    import rasterio
    from rasterio.transform import from_origin

    ys, xs = np.mgrid[0:12, 0:12]
    lon = xs.astype(np.float32) + 0.5
    lat = (11 - ys).astype(np.float32) + 0.5
    v1 = (0.75 * (lon - 0.5) + 0.1 * (lat - 0.5)).astype(np.float32)
    v2 = (0.3 * (lon - 0.5) + 0.1 * (lat - 0.5) ** 2).astype(np.float32)
    v1[11, 0] = -9999.0  # Inject NoData cell to verify joint mask handling

    paths = {}
    for name, arr in (("v1", v1), ("v2", v2)):
        target = root / f"{name}.tif"
        with rasterio.open(
            target, "w", driver="GTiff", width=12, height=12, count=1,
            dtype="float32", nodata=-9999.0, transform=from_origin(0, 12, 1, 1),
            crs="EPSG:4326", compress="deflate",
        ) as dst:
            dst.write(arr, 1)
        paths[name] = target
    return paths


@unittest.skipUnless(
    os.environ.get("MAXENT_MATRIX_JAR") and importlib.util.find_spec("rasterio"),
    "Set MAXENT_MATRIX_JAR and install rasterio to run real-JAR integration tests",
)
class RealJarIntegrationTest(unittest.TestCase):
    def test_train_project_and_parallel_determinism(self):
        jar = Path(os.environ["MAXENT_MATRIX_JAR"]).resolve(strict=True)
        projector = MatrixProjector(jar_path=jar)

        with tempfile.TemporaryDirectory(prefix="maxent-py-real-") as tmpdir:
            root = Path(tmpdir)
            layers = _create_fixture_rasters(root)

            # Build tiny SWD training fixtures matching v1/v2
            bg_lines = ["species,longitude,latitude,v1,v2"]
            sp_lines = ["species,longitude,latitude,v1,v2"]
            for row in range(12):
                for col in range(12):
                    if row == 11 and col == 0:
                        continue
                    lon = col + 0.5
                    lat = (11 - row) + 0.5
                    v1 = 0.75 * (lon - 0.5) + 0.1 * (lat - 0.5)
                    v2 = 0.3 * (lon - 0.5) + 0.1 * (lat - 0.5) ** 2
                    bg_lines.append(f"background,{lon},{lat},{v1:.6f},{v2:.6f}")
                    if 4.5 <= lon <= 9.5 and 5.5 <= lat <= 8.5:
                        sp_lines.append(f"fixture,{lon},{lat},{v1:.6f},{v2:.6f}")
            samples_csv = root / "samples.csv"
            background_csv = root / "background.csv"
            samples_csv.write_text("\n".join(bg_lines[:1] + sp_lines[1:]) + "\n", encoding="utf-8")
            background_csv.write_text("\n".join(bg_lines) + "\n", encoding="utf-8")

            train_req = root / "train.json"
            train_out = root / "training"
            import json
            train_req.write_text(json.dumps({
                "samples": str(samples_csv),
                "environment": str(background_csv),
                "outputDirectory": str(train_out),
                "options": {
                    "randomseed": False,
                    "threads": 1,
                    "maximumiterations": 50,
                    "pictures": False,
                },
            }), encoding="utf-8")
            train_proc = subprocess.run(
                [str(projector.java_path), "-Xmx256m", "-jar", str(jar), "train-archive", str(train_req)],
                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, check=True,
            )
            train_payload = json.loads(train_proc.stdout)
            self.assertTrue(train_payload["ok"])
            archive_dir = train_payload["result"]["models"][0]["directory"]

            # Run identical matrix projection at parallelism=1 and parallelism=4
            hashes = {}
            for p in (1, 4):
                events = []
                out_dir = root / f"proj_p{p}"
                request = {
                    "schemaVersion": 1,
                    "outputDirectory": str(out_dir),
                    "memoryBudgetMiB": 256,
                    "parallelism": p,
                    "outputScale": "cloglog",
                    "scenarios": [
                        {"id": "current", "layers": {k: str(v) for k, v in layers.items()}},
                    ],
                    "models": [{"id": "fixture", "package": archive_dir}],
                    "products": [
                        {"id": "suitability", "kind": "continuous", "statistic": "mean", "codec": "deflate", "predictor": 3},
                        {"id": "binary_p10", "kind": "binary", "statistic": "mean", "codec": "deflate", "level": 6, "threshold": "p10"},
                    ],
                }
                result = projector.run_streaming(request, on_progress=events.append)
                self.assertEqual(events[0]["event"], "task_start")
                self.assertEqual(events[-1]["event"], "task_complete")
                self.assertEqual(result.to_dict()["status"], "completed")
                with result.to_rasterio("suitability", model_id="fixture", scenario_id="current") as ds:
                    arr = ds.read(1, masked=True)
                    self.assertEqual(arr.shape, (12, 12))
                    self.assertTrue(arr.mask[11, 0])
                    self.assertEqual(int((~arr.mask).sum()), 143)
                hashes[p] = {
                    a["productId"]: _sha256(Path(a["path"]))
                    for a in result.to_dict()["artifacts"]
                }

            self.assertEqual(hashes[1], hashes[4], "Outputs must be SHA-256 identical across parallelism=1 and 4")


if __name__ == "__main__":
    unittest.main()
