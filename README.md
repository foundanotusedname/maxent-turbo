# MaxEnt Turbo (`maxent-turbo`)

[简体中文](README.zh-CN.md) · [Releases](https://github.com/foundanotusedname/maxent-turbo/releases) · [CI Status](https://github.com/foundanotusedname/maxent-turbo/actions/workflows/ci.yml)

**MaxEnt Turbo** is a high-performance species distribution modeling (SDM) engine and multi-interface software suite compatible with **Maxent 3.4.4**. Built as an independent MIT-licensed re-engineering of Maxent 3.4.4 (Phillips et al., 2006, 2017; *unaffiliated with the original Maxent authors*), it delivers **6.6×–11.2×** faster model training than official Maxent 3.4.4 and up to **36.5×** faster multi-species GeoTIFF matrix projection compared with traditional serial GeoTIFF/ASC workflows—under bounded memory, with direct threshold binarization and zero GDAL dependency—while preserving strict numerical equivalence with official Maxent 3.4.4. It ships as a portable Windows desktop application, a JSON/NDJSON CLI, a Python SDK, and an R package.

## What MaxEnt Turbo Does

### 1. Fast, Numerically Equivalent Model Training & Diagnostics
- **Low-Allocation Feature Engine & Shared Diagnostics**: Eliminates hot-loop temporary object allocation in feature generation and shares one-variable diagnostics across runs, dramatically reducing JVM GC overhead while reproducing official Maxent 3.4.4 training results byte-for-byte in deterministic modes (`.lambdas`, `_omission.csv`, `_samplePredictions.csv`, `_sampleAverages.csv`, `maxentResults.csv`, `plots/*.dat`, and `plots/*.png`).
- **Flattened Multi-Core Scheduling**: Uses a flattened species/fold priority scheduler combined with intra-model parallelism to avoid nested fold barriers and keep multi-core CPUs busy across training, jackknife, and response-curve workloads.
- **Decoupled Archival Workflow & Configurable Diagnostics**: Decouples training from legacy `.mxe` raster generation (`outputgrids=false` by default), outputting verified, self-contained model packages (`.lambdas`, `model.json`, archived thresholds, and diagnostics). Jackknife tests, response curves, and diagnostic plots can be toggled independently, with compute-weighted progress and smoothed ETA reporting.
- **Deterministic Random Seeds**: Matches official Maxent 3.4.4 byte-for-byte in upstream deterministic modes (`randomseed=false` for single runs, holdouts, and cross-validation), and extends fixed-seed (`randomseedvalue`) reproducibility across `bootstrap` and `subsample` replicates.

### 2. Multi-Scenario GeoTIFF Matrix Projection & Direct Binarization
- **Pure-Java Native Raster I/O (No GDAL/JNI)**: Reads GeoTIFF and BigTIFF (`> 4 GiB`; uncompressed, Deflate with predictors 1/2/3, and LZW; Chunky and single-band Planar layouts) alongside `.asc`, `.grd`, `.bil` (with `.prj` CRS), and `.mxe` directly in Java 8+ bytecode, and writes ArcGIS/QGIS-ready Deflate-compressed GeoTIFFs ([codec scope](docs/KNOWN_LIMITATIONS.md#5-pure-java-geotiff-codec-scope)).
- **Shared-Scenario Decoding Under Bounded Memory**: Decodes each environmental strip once per scenario and shares it in memory across all species and replicate members within an explicit `memoryBudgetMiB` cap, combining Structure-of-Arrays (SoA) compiled prediction kernels, double-buffered I/O, and parallel chunk compression.
- **Direct In-Memory Threshold Binarization**: Classifies suitability directly in memory during projection without writing intermediate Float32 or ASC rasters. Supports simultaneous emission of multiple threshold rules (`p10`, `maxss`, `mtp`, `eqss`, or fixed numeric cutoffs) alongside optional continuous summaries (`mean`, `std`, `member`, `clamping`), automatic scale matching (`cloglog`, `logistic`, `raw`, `cumulative`), UInt8 (`0/1/255`) or legacy UInt16 (`0/10000/65535`) output profiles, and per-scenario product overrides—including **binary-only** scenarios that allocate only 1-byte UInt8 buffers with zero Float32 writes ([Threshold Rules](docs/THRESHOLD_RULES.md)).

### 3. Standalone Inference, Fault Tolerance & Multi-Interface Suite
- **Standalone Model Inference & Legacy Migration**: Project archived model packages—or import existing Maxent 3.4.4 output directories and standalone `.lambdas` files via `model-import`—onto new environmental scenarios without retraining.
- **Block-Level Checkpoint Resume & Responsive Cancellation**: Commits durable window checkpoints backed by optional block- or file-level SHA-256 input verification so interrupted projection jobs resume cleanly from the last committed block. Supports low-overhead in-memory cancellation across auditing, archiving, reading, and projection, plus full child process-tree cleanup on Windows.
- **Four Interfaces Sharing One Engine**:
  - **Windows Desktop App (`zh-CN` / `en`)**: Portable Windows x64 client with bundled OpenJDK 21 runtime and high-DPI UI, covering model training, auto-linked `current` scenarios, per-scenario enable & output-mode overrides (`Continuous + Binary` / `Continuous only` / `Binary only`), standalone inference, preflight checks, live ETA/log streaming, and force-termination cleanup ([Desktop Guide](docs/DESKTOP.md)).
  - **CLI (`bin/maxent` / `bin/maxent.bat`)**: Structured UTF-8 JSON/NDJSON interface (`train-archive`, `model-import`, `model-inspect`, `model-verify`, `preflight`, `matrix-plan`, `matrix-project`, `submit`, `status`, `cancel`, `resume`, `artifacts`, `cleanup`) with standardized exit codes (`0`/`1`/`2`/`3`), while retaining `density.Project` class compatibility ([CLI Reference](docs/CLI_REFERENCE.md)).
  - **Python SDK (`maxent-matrix`)**: Runs matrix projections from dictionaries, Pydantic models, or JSON files with live NDJSON progress callbacks and `.to_rasterio()` output access ([python/](python/)).
  - **R Package (`maxentturbo`)**: Zero-`rJava`, process-isolated R interface supporting model training, model import/inspection, matrix projection, async jobs, `sf` occurrence inputs, and native `terra::SpatRaster` interoperability ([R Package Guide](r/README.md)).

## Accuracy & Verified Performance

### Numerical Equivalence & Reproducibility
- **Training parity vs. official Maxent 3.4.4**: In upstream deterministic modes, `.lambdas`, `_omission.csv`, `_samplePredictions.csv`, `_sampleAverages.csv`, `maxentResults.csv`, `plots/*.dat`, and `plots/*.png` match official Maxent 3.4.4 with **100% identical SHA-256 hashes** (verified across single-fold, 5-fold CV, 4-species × 3-fold CV, and the 6-case CI seed-parity suite).
- **Projection parity vs. official Maxent 3.4.4**: Same-format `.asc` and `.mxe` outputs produce identical SHA-256 file hashes; GeoTIFF outputs (a format official Maxent 3.4.4 does not write natively) match official Maxent 3.4.4 predictions with **0 float32 bit differences and 0 NoData mask differences** (verified across 34.83M valid pixels on an `8400×8400` real-species grid, and in CI across all 4 output scales plus 50 randomized models against both official 3.4.4 and an independent NumPy reference).
- **Cross-platform & recovery determinism**: Produces identical combined prediction SHA-256 digests across Windows and Ubuntu (Java 8 & 21), thread counts, memory budgets, and **30/30** randomized forced-termination resume trials (`512×12288` grid, 48 blocks, 2 models × 2 products).

### Benchmark Summary

#### Model Training (Direct Head-to-Head vs. Official Maxent 3.4.4)
Measured on an 8-core / 16-thread Windows workstation (12 environmental layers, SWD background, OpenJDK 21):

| Training Workload | Official Maxent 3.4.4 | MaxEnt Turbo | Speedup | Verified Parity |
| --- | ---: | ---: | ---: | --- |
| 1 species × 1-fold, full diagnostics (1 thread) | `265.0 s` | **`33.8 s`** | **7.8×** | 100% SHA-256 (`.lambdas`, CSVs, 24/24 `.dat`, 53/53 `.png`) |
| 1 species × 5-fold CV, full diagnostics (8 threads) | `232.5 s` (`4.4/8` cores) | **`35.0 s`** (`8.15/8` cores) | **6.6×** | 100% SHA-256 (5/5 `.lambdas`, CSVs, 144/144 `.dat`, 318/318 `.png`) |
| 4 species × 3-fold CV, fast mode (8 threads, diagnostics off) | `138.2 s` | **`12.4 s`** | **11.2×** | 100% SHA-256 (12/12 `.lambdas`, CSVs, `maxentResults.csv`) |

#### Matrix Projection & Bounded-Memory Scaling
Measured on an 8-core / 16-thread Windows workstation ([Workstation JSON](docs/projection-benchmark-workstation.json) · [Bounded 4-Species Report](docs/performance-bounded.zh-CN.md) · [Matrix Report](docs/performance-matrix.zh-CN.md)):

| Projection Workload | Baseline / Budget | MaxEnt Turbo | Key Result |
| --- | --- | ---: | --- |
| **4 species × 3-fold CV projection** (`8400×8400`, 12 layers, 8 cores; mean + std + binary UInt16 GeoTIFFs) | Legacy serial GeoTIFF→ASC→Maxent 3.4.4→UInt16 GeoTIFF pipeline (`4,568 s`) | **`125 s`** (`< 768 MiB` RAM) | **36.5× faster** projection (`29.2×` incl. model archival); 12/12 GeoTIFFs exact pixel & mask match |
| **64 species × 3-fold CV shared-scenario projection** (`8400×8400`, 12 layers, 8 cores; 128 GeoTIFFs) | `768 MiB` memory budget | **`14 min 19 s`** (`691 MiB` peak RSS) | Environmental strips decoded once across all 64 species (**93.8%** less source reading at 16 species vs. separate jobs) |
| **Global 30-arc-sec memory-bound test** (`43200×21600`, 933M pixels, 2 synthetic Deflate layers, 4 cores; 2 GeoTIFFs) | `512 MiB` memory budget | **`2 min 16 s`** (`488 MiB` peak RSS) | Completes inside `512 MiB` RAM; identical output SHA-256 across `512`–`3072 MiB` budgets |

> The `8400×8400` and `43200×21600` projection rows come from the archived workstation benchmark suite linked above (recorded as conservative baselines prior to later parallel-compression and SoA kernel optimizations).

## Quick Start

Download prebuilt releases from [GitHub Releases](https://github.com/foundanotusedname/maxent-turbo/releases).

| Distribution | Runtime Requirement | Verified Environments |
| --- | --- | --- |
| Desktop ZIPs (`zh-CN` / `en`) | Windows x64 (OpenJDK 21 bundled) | Package manifest & launch verified per release |
| CLI ZIP (`maxent-turbo-cli-v*.zip`) | Java 8+, Windows & POSIX launchers | Windows & Ubuntu (Java 8 & 21) |
| Python SDK (`maxent-matrix`) | Python 3.9+ & Java 8+ | Python 3.12 on Windows & Ubuntu |
| R Package (`maxentturbo`) | R 4.0+ & Java 8+ | R on Windows & Ubuntu (Java 21) |

### Desktop (Windows x64)

Extract the portable Windows x64 archive and double-click `MaxEnt Turbo.bat` in the root folder.

### CLI (`preflight` + matrix projection)

Extract the CLI release archive, ensure `java` is on `PATH` (or set `JAVA_HOME`), and run:

```powershell
# Windows
.\bin\maxent.bat preflight templates\matrix_project_template.json
.\bin\maxent.bat matrix-project templates\matrix_project_template.json --progress-events
```

```sh
# Linux / POSIX
sh bin/maxent preflight templates/matrix_project_template.json
sh bin/maxent matrix-project templates/matrix_project_template.json --progress-events
```

### Python SDK (`maxent-matrix`)

```bash
python -m pip install "./python[rasterio]"
```

```python
from maxent_matrix import MatrixProjector

projector = MatrixProjector(jar_path="bin/maxent-matrix.jar")
result = projector.run_streaming(
    "templates/matrix_project_template.json",
    on_progress=lambda ev: print(ev["event"], ev.get("percent")),
)
with result.to_rasterio("binary_p10", model_id="species-a", scenario_id="current") as ds:
    suitable_mask = ds.read(1, masked=True)
```

### R Package (`maxentturbo`)

```r
install.packages(c("jsonlite", "processx", "terra"))
```

```sh
R CMD INSTALL r
```

```r
library(maxentturbo)

maxent_configure(jar_path = "bin/maxent-matrix.jar")
request <- maxent_matrix_request(
  output_directory = "jobs/matrix",
  scenarios = list(maxent_scenario("ssp245", c(bio01 = "data/ssp245/bio01.tif", bio12 = "data/ssp245/bio12.tif"))),
  models = list(maxent_model("species-a", "models/species-a")),
  products = list(
    maxent_product("binary_p10", "binary", statistic = "mean", threshold = "p10")
  ),
  parallelism = 4
)
maxent_preflight(request, strict = TRUE)
result <- maxent_project(request, on_progress = TRUE)
maxent_binary_products(result)
```

### Build from Source

Requires **Python 3.9+** and **JDK 8+** (targets Java 8 bytecode; no Maven/Gradle download needed):

```bash
# 1. Build the matrix CLI JAR
python scripts/build.py --output build/matrix-release \
  --main-class density.backend.BackendCli \
  --artifact build/maxent-matrix.jar

# 2. Verify the CLI entry point
java -jar build/maxent-matrix.jar help

# 3. Package the portable CLI + Python SDK + R package bundle (optional)
python scripts/package_matrix_release.py --jar build/maxent-matrix.jar
```

If `javac` or `java` is not on `PATH`, pass `--javac` and `--java` explicitly. Full Java, Python, R, and bit-exact verification commands are documented in [CONTRIBUTING.md](CONTRIBUTING.md).

## Documentation

- [Desktop Guide (English)](docs/DESKTOP.md) · [桌面端中文文档](docs/DESKTOP.zh-CN.md)
- [CLI and SDK Reference (English)](docs/CLI_REFERENCE.md) · [中文版](docs/CLI_REFERENCE.zh-CN.md)
- [Binary Threshold Rules (English)](docs/THRESHOLD_RULES.md) · [中文版](docs/THRESHOLD_RULES.zh-CN.md)
- [R Package Guide (`maxentturbo`)](r/README.md)
- [Matrix Projection & Archival Guide (中文)](docs/matrix-projection.zh-CN.md)
- [Performance Reports (中文): Matrix](docs/performance-matrix.zh-CN.md) · [Bounded 4-Species](docs/performance-bounded.zh-CN.md) · [Real-Grid Re-Benchmark](docs/performance-real-grid.zh-CN.md)
- [Known Limitations and Scope Boundaries](docs/KNOWN_LIMITATIONS.md)
- [Contributing Guide](CONTRIBUTING.md)

## License, Provenance & Citation

- **License**: Released under the MIT License ([LICENSE.md](LICENSE.md)), with third-party and bundled desktop runtime notices in [license-summary.txt](license-summary.txt) and [license-3rd-party.txt](license-3rd-party.txt).
- **Upstream Reference**: An unmodified snapshot of Maxent 3.4.4 (`963d0114e05a39f92f832dfbe800c22442d9d8a6`) is preserved in [upstream/Maxent/](upstream/Maxent/) solely for provenance and bit-exact regression verification (see [upstream/provenance.json](upstream/provenance.json)).
- **Citation**: If you use MaxEnt Turbo in academic work, please cite both this repository ([CITATION.cff](CITATION.cff)) and the original Maxent papers:
  - Phillips, S. J., Anderson, R. P., & Schapire, R. E. (2006). Maximum entropy modeling of species geographic distributions. *Ecological Modelling*, 190(3–4), 231–259.
  - Phillips, S. J., Anderson, R. P., Dudík, M., Schapire, R. E., & Blair, M. E. (2017). Opening the black box: an open-source release of Maxent. *Ecography*, 40(7), 887–893.
