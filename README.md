# MaxEnt Turbo (`maxent-turbo`)

[简体中文](README.zh-CN.md)

**MaxEnt Turbo (v2.0.4)** is a high-performance, bit-exact, restartable multi-scenario GeoTIFF matrix projection engine, desktop application, CLI, Python SDK, and R package built as an independent derivative of open-source **Maxent 3.4.4** (Phillips et al., 2006, 2017; MIT License). *MaxEnt Turbo is unaffiliated with the original Maxent authors.*

MaxEnt Turbo preserves the statistical optimization core of Maxent 3.4.4 so trained models remain numerically identical to canonical Maxent 3.4.4, while re-engineering raster I/O, multi-species projection scheduling, checkpoint recovery, archival packaging, and user workflows.

## Core Features

### 1. High-Performance Multi-Scenario Matrix Projection & Bit-Exact Fidelity

- **Zero-GDAL Native GeoTIFF / BigTIFF & MXE I/O**: Reads and writes uncompressed, Deflate (including integer/floating-point predictors 2 and 3), and LZW GeoTIFF / BigTIFF (`> 4 GiB`, compatible with Chunky and single-band Planar layouts) directly in Java 8+ bytecode, eliminating slow intermediate `.asc` text conversions.
- **Cross-Species Shared Decoding & Single-Pass Evaluation**: Decodes each environmental raster strip once per scenario and shares decompressed blocks and the joint NoData validity mask across species, replicate members, continuous summaries (`mean`, `std`, `member`, clamping), and multiple thresholded binary maps (`p10`, `maxss`, `mtp`, `eqss`, or custom thresholds).
- **Bit-Exact Compatibility with Maxent 3.4.4**: Matches all four output scales (`raw`, `logistic`, `cloglog`, `cumulative`), six feature classes, clamping, fade-by-clamping, and joint NoData masking with **0 IEEE-754 float32 bit discrepancies** across 122 legacy regression cases, 50 multi-feature fuzz models, and 34.83M-cell real-world rasters.

| Verified Benchmark | Baseline (Maxent 3.4.4) | MaxEnt Turbo | Speedup / Notes |
| --- | ---: | ---: | --- |
| **Single-species 3-replicate projection** (`8400×8400`, 12 layers, 34,829,706 valid cells, 8 cores; `mean`/`std`/`binary` + verification) | 1,716.84 s | 62.83 s | **~27.3× end-to-end** (native Float32+Byte projection vs. MXE ref: 636.37 s → 50.05 s, 0 bit diffs in `rasterio` & `terra`) |
| **4-species shared-scenario matrix** (12 models, `8400×8400`, 12 layers, 12 UInt16 GeoTIFFs + verification, 8 cores, 768 MiB budget) | 4,568.35 s | 125.21 s | **36.5×** (**29.2×** including 31.28 s model packaging); **75% less** compressed source read (431.73 MB / 100,800 strips vs. 1,726.93 MB / 403,200 strips) |
| **Global 30-arc-second scale & BigTIFF** (`43200×21600`, 933,120,000 cells/product, 768 MiB budget) | — | **687 MiB peak** | Bounded-memory window execution; **4,295,102,920-byte BigTIFF** verified across Java, `rasterio`, and `terra`; 1,000-model stress run at ~207 MiB peak |

### 2. Multi-Interface Ecosystem & Desktop Client

- **Desktop Client (`MaxEnt Turbo GUI v2.0.4`)**: Ready-to-use Windows x64 portable package with a bundled OpenJDK 21 runtime and adaptive high-DPI layout. Supports model training, standalone inference, preflight validation, projection concurrency and memory-budget controls, and live progress/log recovery (see [Desktop Guide](docs/DESKTOP.md)).
- **JSON / NDJSON CLI** (`bin/maxent` and `bin/maxent.bat`): Provides `preflight`, `matrix-plan`, `matrix-project --progress-events`, `submit`, `status`, `cancel`, `resume`, `artifacts`, plus legacy `density.Project` compatibility (see [CLI Reference](docs/CLI_REFERENCE.md)).
- **Python SDK (`maxent-matrix`)**: Provides typed requests, streaming NDJSON progress callbacks, and direct `rasterio` integration (see [python/](python/)).
- **R Package (`maxentturbo`)**: Zero-`rJava` process-isolated interface supporting training, matrix projection, persistent jobs, `sf` occurrence inputs, and native `terra::SpatRaster` interoperability (see [R Package Guide](r/README.md)).

### 3. Standalone Inference, Reproducibility & Fault Tolerance

- **Standalone Model Inference**: Project archived model bundles or imported legacy MaxEnt outputs directly onto new environmental scenarios without retraining.
- **Deterministic Random Seeds**: Supports fixed (`randomseedvalue`, default `0` or any integer) or variable random seeds with deterministic, non-overlapping replicate draws across cross-validation, bootstrap, and subsample runs, preserving SHA-256 parity with Maxent 3.4.4 in all upstream deterministic modes.
- **Block-Level Checkpoint Resume**: Durable window checkpoints and SHA-256 input seals enable interrupted or power-lost matrix jobs to resume cleanly from the last committed block without recomputing finished work.

## Quick Start

### Desktop Release (Windows x64)

Extract the portable Windows x64 release archive and double-click `MaxEnt Turbo.bat` in the root folder. No separate Java installation is required.

### Python SDK

```bash
python -m pip install -e ./python
```

### R Package (`maxentturbo`)

```r
install.packages("r", repos = NULL, type = "source")
```

### Build from Source

Requirements: **Python 3.9+** and **JDK 8+** (targets Java 8 bytecode; no Maven/Gradle downloads required).

```bash
# 1. Build the matrix CLI JAR
python scripts/build.py --output build/matrix-release \
  --main-class density.backend.BackendCli \
  --artifact build/maxent-matrix.jar

# 2. Verify CLI entrypoint
java -jar build/maxent-matrix.jar help

# 3. Package portable CLI + Python SDK + R package bundle (optional)
python scripts/package_matrix_release.py --jar build/maxent-matrix.jar

# 4. Build legacy-compatible engine JAR (optional)
python scripts/build.py --output build/backend-engine --artifact build/maxent-engine.jar
```

If `javac` or `java` is not on `PATH`, pass `--javac` and `--java` explicitly.

## Documentation

- [Desktop Guide (English)](docs/DESKTOP.md) · [桌面端中文文档](docs/DESKTOP.zh-CN.md)
- [CLI and SDK Reference (English)](docs/CLI_REFERENCE.md) · [中文版](docs/CLI_REFERENCE.zh-CN.md)
- [Binary Threshold Rules (English)](docs/THRESHOLD_RULES.md) · [中文版](docs/THRESHOLD_RULES.zh-CN.md)
- [R Package Guide (`maxentturbo`)](r/README.md)
- [Matrix Projection & Archival Migration (中文)](docs/matrix-projection.zh-CN.md)
- [Performance Reports (中文): Matrix](docs/performance-matrix.zh-CN.md) · [Bounded 4-Species](docs/performance-bounded.zh-CN.md) · [Real-Grid Re-Benchmark](docs/performance-real-grid.zh-CN.md)
- [Known Limitations and Scope Boundaries](docs/KNOWN_LIMITATIONS.md)
- [Contributing Guide](CONTRIBUTING.md)

## License, Provenance & Citation

- **License**: Released under the MIT License ([LICENSE.md](LICENSE.md)), with third-party and bundled desktop runtime notices documented in [license-summary.txt](license-summary.txt) and [license-3rd-party.txt](license-3rd-party.txt).
- **Upstream Provenance**: Unmodified Maxent 3.4.4 sources are preserved in [upstream/Maxent/](upstream/Maxent/) (`963d0114e05a39f92f832dfbe800c22442d9d8a6`; see [upstream/provenance.json](upstream/provenance.json)).
- **Citation**: If you use MaxEnt Turbo in academic work, please cite both this repository ([CITATION.cff](CITATION.cff)) and the canonical Maxent papers:
  - Phillips, S. J., Anderson, R. P., & Schapire, R. E. (2006). Maximum entropy modeling of species geographic distributions. *Ecological Modelling*, 190(3–4), 231–259.
  - Phillips, S. J., Anderson, R. P., Dudík, M., Schapire, R. E., & Blair, M. E. (2017). Opening the black box: an open-source release of Maxent. *Ecography*, 40(7), 887–893.
