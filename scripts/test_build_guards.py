"""Regression for source-safe build cleanup path validation."""
from pathlib import Path
import shutil
import unittest
import uuid
from build import ROOT, validate_build_paths
from regression import check_case


class BuildPathGuards(unittest.TestCase):
    def test_output_ancestor_cannot_delete_sources(self):
        (ROOT / "build").mkdir(exist_ok=True)
        base = (ROOT / "build" / ("guard-" + uuid.uuid4().hex)).resolve()
        base.mkdir()
        try:
            source = base / "classes"
            source.mkdir()
            marker = source / "Keep.java"
            marker.write_bytes(b"class Keep {}\n")
            with self.assertRaises(ValueError):
                validate_build_paths(source, base)
            self.assertEqual(marker.read_bytes(), b"class Keep {}\n")
            with self.assertRaises(ValueError):
                validate_build_paths(source, source)
            with self.assertRaises(ValueError):
                validate_build_paths(source, source / "build")
            validate_build_paths(source, base / "safe-build")
            self.assertTrue(marker.is_file())
        finally:
            assert ROOT / "build" in base.parents
            shutil.rmtree(base)

    def test_empty_oracle_outputs_cannot_pass(self):
        base = (ROOT / "build" / ("oracle-guard-" + uuid.uuid4().hex)).resolve()
        base.mkdir(parents=True)
        try:
            outputs = [base / name for name in ("release", "source", "optimized")]
            for directory in outputs:
                directory.mkdir()
            with self.assertRaises(AssertionError):
                check_case({"checks": []}, "empty", outputs, "grd")
        finally:
            assert ROOT / "build" in base.parents
            shutil.rmtree(base)


if __name__ == "__main__":
    unittest.main()
