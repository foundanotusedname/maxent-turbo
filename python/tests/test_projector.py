import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from maxent_matrix import MatrixError, MatrixProjector, MatrixResult


class StubProjector(MatrixProjector):
    def _command(self, request_path):
        fake_cli = Path(__file__).with_name("fake_matrix_cli.py")
        return [sys.executable, str(fake_cli), str(request_path)]


class MatrixProjectorTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory(prefix="maxent-sdk-test-")
        self.addCleanup(directory.cleanup)
        self.directory = Path(directory.name)
        self.java_home = self.directory / "java home"
        self.java = self.java_home / "bin" / ("java.exe" if os.name == "nt" else "java")
        self.java.parent.mkdir(parents=True)
        self.java.touch()
        self.java.chmod(0o755)
        self.jar = self.directory / "maxent-matrix.jar"
        self.jar.touch()
        self.projector = StubProjector(java_home=self.java_home, jar_path=self.jar)

    def test_detects_java_home_and_jar_environment(self):
        with patch.dict(os.environ, {"JAVA_HOME": str(self.java_home), "MAXENT_MATRIX_JAR": str(self.jar)}):
            projector = MatrixProjector()
        self.assertEqual(projector.java_path, self.java.resolve())
        self.assertEqual(projector.jar_path, self.jar.resolve())
        self.assertEqual(
            projector._command(self.directory / "request.json"),
            [str(self.java.resolve()), "-jar", str(self.jar.resolve()), "matrix-project",
             str(self.directory / "request.json"), "--progress-events"],
        )

    def test_run_accepts_dictionary_and_releases_temp_file(self):
        output_directory = self.directory / "中文 目录"
        result = self.projector.run({"outputDirectory": output_directory, "products": [{"id": "p10"}]})
        self.assertIsInstance(result, MatrixResult)
        snapshot = result.to_dict()
        self.assertEqual(snapshot["request"]["outputDirectory"], str(output_directory))
        self.assertFalse(Path(snapshot["request_file"]).exists())
        snapshot["request"]["products"].clear()
        self.assertEqual(result.to_dict()["request"]["products"], [{"id": "p10"}])

    def test_run_reads_existing_json_file_without_rewriting_it(self):
        request_path = self.directory / "配置 文件.json"
        source = '{"scenarios": [{"id": "当前"}]}\n'
        request_path.write_text(source, encoding="utf-8")
        nested = self.directory / "nested"
        nested.mkdir()
        alias = nested / ".." / request_path.name
        for argument in (str(request_path), request_path, alias):
            data = self.projector.run(argument).to_dict()
            self.assertTrue(Path(data["request_file"]).samefile(request_path))
            self.assertEqual(data["request"], json.loads(source))
        self.assertEqual(request_path.read_text(encoding="utf-8"), source)

    @unittest.skipUnless(importlib.util.find_spec("pydantic"), "Pydantic is optional")
    def test_serializes_pydantic_models_with_json_conversions(self):
        from pydantic import BaseModel, Field

        class V2Request(BaseModel):
            output_directory: Path = Field(alias="outputDirectory")

        output_directory = self.directory / "输出"
        data = self.projector.run(V2Request(outputDirectory=output_directory)).to_dict()
        self.assertEqual(data["request"], {"outputDirectory": str(output_directory)})

        try:
            from pydantic.v1 import BaseModel as LegacyBaseModel, Field as LegacyField
        except ImportError:
            return

        class V1Request(LegacyBaseModel):
            output_directory: Path = LegacyField(alias="outputDirectory")

        data = self.projector.run(V1Request(outputDirectory=output_directory)).to_dict()
        self.assertEqual(data["request"], {"outputDirectory": str(output_directory)})

    def test_streaming_delivers_live_utf8_events_in_order(self):
        marker = self.directory / "callback.marker"
        events = []

        def on_progress(event):
            events.append(event)
            marker.touch()

        result = self.projector.run_streaming({"callback_marker": marker}, on_progress=on_progress)
        self.assertEqual([event["event"] for event in events],
                         ["task_start", "progress", "scenario_complete", "task_complete"])
        self.assertEqual(events[1]["scenario"], "当前")
        self.assertEqual(events[-1]["result"], result.to_dict())

    def test_streaming_forwards_skip_audit_events_product_ids_and_asc_layers(self):
        events = []
        request = {
            "schemaVersion": 1,
            "outputDirectory": str(self.directory / "out"),
            "inputVerification": "none",
            "scenarios": [
                {"id": "current", "layers": {"bio01": str(self.directory / "bio01.asc")}},
                {
                    "id": "future",
                    "layers": {"bio01": str(self.directory / "future_bio01.asc")},
                    "productIds": ["binary_p10"],
                },
            ],
            "products": [
                {"id": "mean", "kind": "continuous", "statistic": "mean"},
                {"id": "binary_p10", "kind": "binary", "statistic": "mean", "threshold": "p10"},
            ],
        }
        result = self.projector.run_streaming(request, on_progress=events.append)
        self.assertEqual([e["event"] for e in events],
                         ["task_start", "log", "progress", "scenario_complete", "task_complete"])
        self.assertIn("Skipped source raster SHA-256 audit", events[1]["message"])
        forwarded = result.to_dict()["request"]
        self.assertEqual(forwarded["inputVerification"], "none")
        self.assertEqual(forwarded["scenarios"][1]["productIds"], ["binary_p10"])
        self.assertTrue(forwarded["scenarios"][0]["layers"]["bio01"].endswith(".asc"))

    def test_reports_backend_error_without_stderr_pipe_deadlock(self):
        events = []
        with self.assertRaises(MatrixError) as raised:
            self.projector.run_streaming({"test_mode": "fail"}, on_progress=events.append)
        self.assertEqual(events, [{"event": "error", "code": "INVALID_REQUEST", "message": "缺少场景"}])
        error = raised.exception
        self.assertEqual(error.code, "INVALID_REQUEST")
        self.assertEqual(error.returncode, 2)
        self.assertEqual(str(error), "缺少场景")
        self.assertTrue(error.stderr.strip().endswith("后端诊断"))

    def test_rejects_malformed_backend_protocol(self):
        with self.assertRaises(MatrixError) as raised:
            self.projector.run({"test_mode": "invalid_protocol"})
        self.assertEqual(raised.exception.code, "INVALID_RESPONSE")

    def test_callback_error_reaps_cli_and_propagates_original_exception(self):
        marker = self.directory / "backend-must-not-finish.marker"
        request = {"test_mode": "wait", "unexpected_exit_marker": marker}
        processes = []
        popen = subprocess.Popen

        def track(*args, **kwargs):
            process = popen(*args, **kwargs)
            processes.append(process)
            return process

        def fail(_event):
            raise LookupError("callback failed")

        with patch("subprocess.Popen", side_effect=track):
            with self.assertRaisesRegex(LookupError, "callback failed"):
                self.projector.run_streaming(request, on_progress=fail)
        self.assertEqual(len(processes), 1)
        self.assertIsNotNone(processes[0].poll())
        self.assertFalse(marker.exists())


class MatrixResultTest(unittest.TestCase):
    def test_checks_for_missing_and_ambiguous_product_ids(self):
        result = MatrixResult({"artifacts": [
            {"productId": "binary_p10", "modelId": "sp1", "scenarioId": "baseline", "path": "one.tif"},
            {"productId": "binary_p10", "modelId": "sp2", "scenarioId": "baseline", "path": "two.tif"},
        ]})
        with self.assertRaisesRegex(KeyError, "unavailable"):
            result.to_rasterio("unavailable")
        with self.assertRaisesRegex(ValueError, "model_id"):
            result.to_rasterio("binary_p10")

    @unittest.skipUnless(importlib.util.find_spec("rasterio"), "rasterio is optional")
    def test_opens_the_requested_geotiff(self):
        import numpy as np
        import rasterio
        from rasterio.io import DatasetReader
        from rasterio.transform import from_origin

        with tempfile.TemporaryDirectory(prefix="maxent-raster-test-") as temp:
            target = Path(temp) / "raster.tif"
            with rasterio.open(target, "w", driver="GTiff", width=2, height=2, count=1,
                               dtype="uint8", transform=from_origin(5, 8, 1, 1), crs="EPSG:4326") as dataset:
                dataset.write(np.array([[0, 1], [1, 0]], dtype="uint8"), 1)

            result = MatrixResult({"artifacts": [
                {"productId": "binary_p10", "modelId": "sp1", "scenarioId": "baseline", "path": str(target)},
                {"productId": "binary_p10", "modelId": "sp1", "scenarioId": "future", "path": "absent.tif"},
            ]})
            with result.to_rasterio("binary_p10", model_id="sp1", scenario_id="baseline") as dataset:
                self.assertIsInstance(dataset, DatasetReader)
                self.assertEqual(dataset.read(1).tolist(), [[0, 1], [1, 0]])


if __name__ == "__main__":
    unittest.main()
