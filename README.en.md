# MaxEnt Turbo (`maxent-turbo`)

**MaxEnt Turbo (v2.0.3)** is a bit-exact, high-throughput, restartable multi-scenario GeoTIFF matrix projection engine and multi-language workflow suite built as an independent derivative of open-source **Maxent 3.4.4** (Phillips et al., 2006, 2017; MIT License). *MaxEnt Turbo is unaffiliated with the original Maxent authors.*

MaxEnt Turbo preserves the statistical optimization core of Maxent 3.4.4 unchanged so that trained models remain numerically identical to canonical Maxent 3.4.4, while re-engineering the raster I/O, projection kernel, multi-species scheduling, checkpoint recovery, archival packaging, and user interfaces (CLI, Python SDK, R package, and desktop GUI).

> 中文文档请见 [README.md](README.md)。

## Key Capabilities

- **Bit-Exact Compatibility with Maxent 3.4.4**: All four output scales (`raw`, `logistic`, `cloglog`, `cumulative`), all six feature classes (`linear`, `quadratic`, `product`, forward/reverse `hinge`, `threshold`, `categorical`), clamping, fade-by-clamping, and joint NoData masking match official Maxent 3.4.4 bit-for-bit (0 IEEE-754 float32 bit discrepancies across 122 regression cases, 50 randomized multi-feature fuzz models, and 34.8M-cell real-world rasters).
- **Deterministic Seed Reproducibility**: Produces SHA-256 byte-identical `.lambdas`, sample predictions, and omission tables relative to official Maxent 3.4.4 across all deterministic upstream modes (single runs, holdout splits, and $k$-fold cross-validation under `randomseed=false`), and extends fixed-seed determinism (`randomseedvalue`) to `bootstrap` and `subsample` replicates.
- **Zero-GDAL Pure-Java GeoTIFF & BigTIFF Streaming**: Reads and writes uncompressed, Deflate (with integer/floating-point predictors 2 and 3), and LZW GeoTIFF/BigTIFF (> 4 GiB) directly in Java 8+ bytecode without GDAL/JNI native dependencies, eliminating slow ASCII text conversions.
- **Shared-Scenario Multi-Species Matrix Engine**: Decodes each environmental raster strip once per scenario and shares the decompressed block and joint validity mask across all species, replicate members, continuous summaries (`mean`, `std`, `member`), clamping outputs, and multiple thresholded binary maps (`p10`, `maxss`, `mtp`, `eqss`, or fixed numeric thresholds).
- **Bounded-Memory Execution & Crash-Safe Checkpoint Resume**: Explicitly plans memory windows under a user-specified `memoryBudgetMiB` (verified on `43200×21600` global 30-arc-second grids), verifies compressed source blocks via SHA-256 seals, and commits durable window checkpoints so interrupted runs resume with bit-identical outputs.
- **Multi-Language Interfaces**:
  - **JSON / NDJSON CLI** (`bin/maxent` and `bin/maxent.bat`) with `preflight`, `matrix-plan`, `matrix-project --progress-events`, `submit`, `status`, `cancel`, `resume`, `artifacts`.
  - **Python SDK (`maxent-matrix`)**: Streaming progress callbacks, Pydantic support, and direct `.to_rasterio()` access (see [python/](python/)).
  - **R Package (`maxentturbo`)**: Zero-`rJava` process-isolated interface with native `terra::SpatRaster` interoperability (see [r/README.md](r/README.md)).
  - **Bilingual Desktop GUI**: Zero-setup Windows x64 client with bundled OpenJDK 21 runtime (see [docs/DESKTOP.md](docs/DESKTOP.md)).

## Quick Start (Build from Source)

Requirements: **Python 3.9+** and **JDK 8+** (zero external Maven/Gradle downloads required).

```bash
# 1. Build the matrix backend CLI JAR (Java 8 bytecode target)
python scripts/build.py --output build/matrix-release \
  --main-class density.backend.BackendCli \
  --artifact build/maxent-matrix.jar

# 2. Verify CLI entrypoint
java -jar build/maxent-matrix.jar help

# 3. Package portable release bundle (CLI + Python SDK + R package)
python scripts/package_matrix_release.py --jar build/maxent-matrix.jar

# 4. Install Python SDK (optional)
python -m pip install -e ./python

# 5. Install R package (optional)
Rscript -e 'install.packages("r", repos = NULL, type = "source")'
```

## Verification and Reproducibility

```bash
# Run seed parity verification against official MaxEnt 3.4.4 JAR
python scripts/build.py --output build/engine --artifact build/maxent-engine.jar
python scripts/verify_seed_parity.py --turbo-jar build/maxent-engine.jar

# Run independent NumPy reference predictor & 50-model fuzz equivalence suite
python scripts/verify_reference_equivalence.py \
  --matrix-jar build/maxent-matrix.jar \
  --engine-jar build/maxent-engine.jar

# Run Python SDK unit + real-JAR parallel determinism tests
MAXENT_MATRIX_JAR=$PWD/build/maxent-matrix.jar PYTHONPATH=python \
  python -m unittest discover -s python/tests -v

# Run R SDK integration tests
MAXENT_MATRIX_JAR=$PWD/build/maxent-matrix.jar \
  Rscript -e "pkgload::load_all('r', quiet=TRUE); testthat::test_dir('r/tests/testthat')"
```

## Documentation

- [CLI and SDK Reference (English)](docs/CLI_REFERENCE.md) · [中文版](docs/CLI_REFERENCE.zh-CN.md)
- [Binary Threshold Rules (English)](docs/THRESHOLD_RULES.md) · [中文版](docs/THRESHOLD_RULES.zh-CN.md)
- [Desktop Guide (English)](docs/DESKTOP.md) · [中文版](docs/DESKTOP.zh-CN.md)
- [R Package Guide](r/README.md)
- [Known Limitations and Scope Boundaries](docs/KNOWN_LIMITATIONS.md)
- [SoftwareX Benchmark & Reproduction Suite](benchmarks/softwarex/reproduce_paper.py)
- [Contributing Guide](CONTRIBUTING.md)

## Provenance and Citation

Upstream Maxent 3.4.4 sources are preserved unmodified in [upstream/Maxent/](upstream/Maxent/) (commit `963d0114e05a39f92f832dfbe800c22442d9d8a6`; see [upstream/provenance.json](upstream/provenance.json)), and the official release binary is archived in [distribution/maxent/](distribution/maxent/). License and third-party attributions are retained in [LICENSE.md](LICENSE.md), [license-summary.txt](license-summary.txt), and [license-3rd-party.txt](license-3rd-party.txt).

If you use MaxEnt Turbo in published work, please cite both this repository ([CITATION.cff](CITATION.cff)) and the canonical Maxent papers:
- Phillips, S. J., Anderson, R. P., & Schapire, R. E. (2006). Maximum entropy modeling of species geographic distributions. *Ecological Modelling*, 190(3–4), 231–259.
- Phillips, S. J., Anderson, R. P., Dudík, M., Schapire, R. E., & Blair, M. E. (2017). Opening the black box: an open-source release of Maxent. *Ecography*, 40(7), 887–893.
