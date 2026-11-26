# MaxEnt Turbo (`maxent-turbo`)

[简体中文](README.zh-CN.md)

**MaxEnt Turbo (v2.0.5)** is an independent derivative of **Maxent 3.4.4** (Phillips et al., 2006, 2017; MIT License). It supports model training, multi-scenario GeoTIFF projection, and checkpoint recovery through a desktop application, CLI, Python SDK, and R package. *MaxEnt Turbo is unaffiliated with the original Maxent authors.*

Training uses the Maxent 3.4.4 statistical solver. In the tested fixed-seed SWD and raster configurations, weights and selected training outputs matched the upstream release. The performance benchmarks below measure projection from existing models. A matched training-speed benchmark remains to be run.

## Core Features

### 1. Multi-Scenario Matrix Projection

- **Zero-GDAL Native GeoTIFF / BigTIFF & MXE I/O**: Reads and writes uncompressed, Deflate (including integer/floating-point predictors 2 and 3), and LZW GeoTIFF / BigTIFF (`> 4 GiB`, compatible with Chunky and single-band Planar layouts) directly in Java 8+ bytecode, eliminating slow intermediate `.asc` text conversions.
- **Shared raster decoding** reuses decoded environmental blocks across models in the same scenario. Each model uses the NoData mask of its required layers. Continuous summaries and binary thresholds can be generated in the same projection job.
- **Numerical checks** cover agreement with Maxent 3.4.4 under the tested legacy and real-grid conditions. The independent projection verifier also checks 50 generated models against NumPy, including 10 models compared with Maxent 3.4.4. [Projection verifier](scripts/verify_reference_equivalence.py) · [Seed parity verifier](scripts/verify_seed_parity.py)

#### Paired projection benchmarks

These Windows measurements compared Maxent 3.4.4 with Turbo **v2.0.1** using the same Java runtime. The batch tests used 10 species, three pre-trained model replicates per species, and two scenarios. Both workflows produced Float32 mean and population standard deviation rasters, plus Byte P10 maps. The baseline projected individual replicates with Maxent and then aggregated and wrote GeoTIFFs with NumPy and GDAL. Turbo used its matrix projection command. Each pair used the same number of physical cores.

| Projection workload | Maxent 3.4.4 | Turbo v2.0.1 | Baseline time ÷ Turbo time |
| --- | ---: | ---: | --- |
| Batch, 1024 × 1024 crop, inputs ready (8 cores, median of 3 pairs) | 43.12 s | 22.26 s | 1.94× |
| Batch, full 8400 × 8400 grid, inputs ready (4 cores, 1 pair) | 2,087.58 s | 574.72 s | 3.63× |
| Same-format MXE, one model replicate on two full grids (1 pair) | 217.90 s | 87.59 s | 2.49× |

Adding the separately timed preparation steps gives first-use estimates of 47.48 s for the baseline and 97.44 s for Turbo on the crop, and 2,293.47 s and 655.21 s on the full grids. The crop estimate includes Turbo v2.0.1's legacy model import. The batch timings include output writing. An independent pixel comparison, timed separately, found identical output values and NoData masks for all 60 GeoTIFFs per pair. File-cache state and TIFF block layouts could differ. [Paired benchmark data and scope](docs/projection-benchmark-data.json)

Historical reports describe the larger ratios from legacy ASC/UInt16 workflow migration and from an eight-core shared job compared with a historical serial baseline. [Single-species migration](docs/performance-matrix.zh-CN.md) · [Four-species historical comparison](docs/performance-bounded.zh-CN.md)

### 2. Multi-Interface Ecosystem & Desktop Client

- **Windows desktop.** The portable x64 editions bundle OpenJDK 21 and provide model training, standalone inference, preflight, projection resource controls, and progress reporting. [Desktop guide](docs/DESKTOP.md)
- **JSON / NDJSON CLI** (`bin/maxent` and `bin/maxent.bat`): Provides `preflight`, `matrix-plan`, `matrix-project --progress-events`, `submit`, `status`, `cancel`, `resume`, `artifacts`, plus legacy `density.Project` compatibility (see [CLI Reference](docs/CLI_REFERENCE.md)).
- **Python SDK (`maxent-matrix`)**: Provides typed requests, streaming NDJSON progress callbacks, and direct `rasterio` integration (see [python/](python/)).
- **R Package (`maxentturbo`)**: Zero-`rJava` process-isolated interface supporting training, matrix projection, persistent jobs, `sf` occurrence inputs, and native `terra::SpatRaster` interoperability (see [R Package Guide](r/README.md)).

### 3. Standalone Inference, Reproducibility & Fault Tolerance

- **Standalone Model Inference**: Project archived model bundles or imported legacy MaxEnt outputs directly onto new environmental scenarios without retraining.
- **Deterministic random seeds.** A fixed seed (`randomseedvalue`, default `0`) reproduces the sampling sequence. Cross-validation partitions the data into folds. Bootstrap draws with replacement, and training or test sets from different subsampling replicates can overlap.
- **Block-Level Checkpoint Resume**: Durable window checkpoints and SHA-256 input seals enable interrupted or power-lost matrix jobs to resume cleanly from the last committed block without recomputing finished work.

## Quick Start

Download the archive for your environment from [GitHub Releases](https://github.com/foundanotusedname/maxent-turbo/releases).

| Distribution | Runtime | Automated test environments |
| --- | --- | --- |
| English and Simplified Chinese desktop ZIPs | Windows x64, OpenJDK 21 included | Desktop startup and package integrity are checked before release |
| `maxent-turbo-cli-v2.0.5.zip` | Java 8 or later, with Windows and POSIX launchers | Windows and Ubuntu with Java 8 and 21 |
| Python SDK in the CLI ZIP | Python 3.9 or later, plus Java | Python 3.12 against the CLI on Windows and Ubuntu |
| R package in the CLI ZIP | R 4.0 or later, plus Java | R against Java 21 on Windows and Ubuntu |

[GitHub Actions results](https://github.com/foundanotusedname/maxent-turbo/actions/workflows/ci.yml)

### Desktop Release (Windows x64)

Extract the portable Windows x64 release archive and double-click `MaxEnt Turbo.bat` in the root folder. No separate Java installation is required.

### Command line

Extract the CLI ZIP, make Java available on `PATH` or set `JAVA_HOME`, then run from the extracted directory.

```powershell
.\bin\maxent.bat help
```

```sh
sh bin/maxent help
```

### Python SDK

From the extracted CLI directory, install with `python -m pip install "./python[rasterio]"`. Pass `bin/maxent-matrix.jar` as `jar_path` to `MatrixProjector` when working from that directory. [Python SDK reference](docs/CLI_REFERENCE.md)

### R Package (`maxentturbo`)

Install `jsonlite` and `processx` in R, plus `terra` for raster access. Run `R CMD INSTALL r` from the extracted CLI directory. Pass `bin/maxent-matrix.jar` as `jar_path` to `maxent_client()` when working from that directory. [R package guide](r/README.md)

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
