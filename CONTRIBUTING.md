# Contributing to MaxEnt Turbo

Thank you for your interest in contributing to **MaxEnt Turbo**. This project is an independent derivative of upstream Maxent 3.4.4 (MIT-licensed; unaffiliated with the original Maxent authors). Every contribution must preserve strict numerical compatibility with upstream Maxent 3.4.4 unless explicitly documented and verified as an opt-in or reproducibility-preserving extension.

## How to Contribute

- Open a GitHub issue to discuss significant architecture, codec, or CLI changes before submitting a large patch.
- Submit focused pull requests targeting `main` and include tests covering any new or modified behavior.
- By submitting a contribution, you agree that it will be licensed under the repository's MIT License ([LICENSE.md](LICENSE.md)).

## Prerequisites

- **JDK 8 or later** (bytecode target is Java 8 / class version 52; zero external build dependencies for the CLI/backend JAR).
- **Python 3.9+** (for offline build scripts, regression verification, and the `maxent-matrix` Python SDK).
- **R 4.0+** with `jsonlite`, `processx`, `terra`, and `testthat` (optional, for the `maxentturbo` R package).

## Build and Verification Workflow

1. **Build the matrix CLI JAR and run all Java tests:**

   ```bash
   python scripts/build.py --output build/matrix-release \
     --main-class density.backend.BackendCli \
     --artifact build/maxent-matrix.jar \
     --tests density.AsciiWriterTest density.MatrixMxeSourceTest \
       density.PreparedInputsTest density.ProjectionKernelTest \
       density.RasterIoTest density.ResumableProjectionTest \
       density.ScientificFormatterTest density.backend.BackendCliTest \
       density.backend.FixedSeedReplicateTest \
       density.backend.GeoTiffWindowSourceTest \
       density.backend.GeoTiffWriterTest \
       density.backend.MatrixProjectionTest \
       density.backend.MatrixReleaseCliTest \
       density.backend.MatrixResumeTest \
       density.backend.MatrixThresholdTest \
       density.backend.ModelBundleTest
   ```

2. **Build the legacy-compatible engine JAR and verify seed & numerical parity:**

   ```bash
   python scripts/build.py --output build/engine-verify --artifact build/maxent-engine.jar
   python scripts/test_build_guards.py
   python scripts/verify_seed_parity.py --turbo-jar build/maxent-engine.jar
   python scripts/verify_reference_equivalence.py --matrix-jar build/maxent-matrix.jar --engine-jar build/maxent-engine.jar
   ```

3. **Run Python SDK tests (unit + real-JAR integration):**

   POSIX (`bash`/`zsh`):
   ```bash
   MAXENT_MATRIX_JAR=build/maxent-matrix.jar PYTHONPATH=python \
     python -m unittest discover -s python/tests -v
   ```

   Windows PowerShell:
   ```powershell
   $env:MAXENT_MATRIX_JAR = "$PWD\build\maxent-matrix.jar"
   $env:PYTHONPATH = "python"
   py -m unittest discover -s python/tests -v
   ```

4. **Run R package tests and package checks:**

   POSIX (`bash`/`zsh`):
   ```bash
   MAXENT_MATRIX_JAR=build/maxent-matrix.jar \
     Rscript -e "pkgload::load_all('r', quiet=TRUE); testthat::test_dir('r/tests/testthat')"
   R CMD build r && R CMD check --no-manual --no-tests maxentturbo_*.tar.gz
   ```

   Windows PowerShell:
   ```powershell
   $env:MAXENT_MATRIX_JAR = "$PWD\build\maxent-matrix.jar"
   Rscript -e "pkgload::load_all('r', quiet=TRUE); testthat::test_dir('r/tests/testthat')"
   R CMD build r
   R CMD check --no-manual --no-tests maxentturbo_*.tar.gz
   ```

## Compatibility Rules

- Do **not** alter the statistical optimization kernel (`Sequential.java`, `FeaturedSpace.java`, `Feature*.java`) without an explicit proposal and oracle comparison.
- Never overwrite files inside `upstream/Maxent/` or `distribution/maxent/`.
- Any change touching projection arithmetic, clamping, GeoTIFF codecs, or checkpoint recovery must pass bit-exact comparison against upstream Maxent 3.4.4 and the independent NumPy reference predictor.
- Keep all scripts free of machine-specific absolute paths.
