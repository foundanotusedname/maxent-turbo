# MaxEnt Turbo (`maxent-turbo`)

[简体中文](README.zh-CN.md) · [Download v2.2.0](https://github.com/foundanotusedname/maxent-turbo/releases/tag/v2.2.0)

**MaxEnt Turbo (v2.2.0)** is a high-performance GeoTIFF matrix projection engine and multi-interface suite for species distribution modeling (SDM) that projects multiple species with direct threshold binarization under bounded memory and without GDAL, achieving up to **36.5×** speedup over official **Maxent 3.4.4** while preserving identical output file hashes. Built as an independent MIT-licensed derivative around the unmodified Maxent 3.4.4 solver (Phillips et al., 2006, 2017; *unaffiliated with the original Maxent authors*), it ships as a Windows desktop app, CLI, Python SDK, and R package.

## What's New in v2.2.0

- **Zero-Allocation Lossless Training Engine (6.6×–11.2× Faster vs Official 3.4.4)**: Eliminates hot-loop object allocation in `SortedFeatureGenerator` / `ThrFeatureGenerator` / `HingeFeatureGenerator` and shares one-variable diagnostics (`SharedOneVarMetrics`), cutting GC churn by **73×–231×** (`153.3 GiB` → `0.66 GiB` on 1T full diagnostics, **7.83×** faster than Official 3.4.4; **11.15×** faster on 4-species × 3-fold CV fast mode) while maintaining **100% SHA-256 byte-exact parity** across `.lambdas`, CSVs, `plots/*.dat`, and `plots/*.png`.
- **Flattened Multi-Core Training Pipeline (~50% → ~100% Core Utilization)**: Replaces nested fold barriers with a species-level flattened priority scheduler, intra-model `ForkJoinPool`, and unified `replicatedProfiles` execution, raising 8-core utilization from ~50% to ~100% (`8.17/8` cores) and cutting 4-species × 3-fold full-diagnostics wall time **6.42×** vs v2.1.0 (`490.4 s` → `76.4 s`).
- **Compute-Weighted Progress, Smoothed ETA & Diagnostic Toggles**: Tracks training completion by actual compute weight with wave-1 parallel EMA calibration (eliminating early ETA spikes and backwards jumps) and exposes independent Desktop switches for Jackknife, Response Curves, and Plots.
- **SoA Projection Kernel & Double-Buffered Strip Pipeline**: Compiles projection evaluation into Structure-of-Arrays (`CompiledBufferProgram`) with double-buffered scenario strip decoding and parallel compression, accelerating `3000×3000` multi-scenario GeoTIFF projection an additional **1.30×** over v2.1.0 (`34.7 s` → `26.6 s`) with `16/16` SHA-256 & 0-bit pixel match.
- **Concurrency & Memory Safety Hardening**: Adds thread-safe regularization/log formatting, per-instance `PlotBox` color isolation for concurrent plotting, and eager `FeaturedSpace` optimization-buffer release after model completion.

## Performance Highlights

| Full-Workflow Scenario | Official Maxent 3.4.4 | MaxEnt Turbo (v2.0.5 baseline) | Key Gain |
| --- | ---: | ---: | --- |
| **4-species full workflow (train + project + direct P10 binarization)** (4 species × 3-fold CV, `8400×8400`, 12 layers, 8 cores; Float32 mean + UInt8 binary) | `22 min 5 s` (`1,325 s`, `1,832 MiB` RAM) | **`3 min 55 s`** (`235 s`: `180 s` train + `55 s` project, `723 MiB` RAM) | **5.6× faster end-to-end** (**21.9×** faster on projection/export); **2.5× less RAM**; 12/12 `.lambdas` SHA-256 & 8/8 GeoTIFF 0-bit match |
| **4-species full workflow (train + direct binary-only output)** (skip continuous maps; emit 4 P10 binary GeoTIFFs) | `22 min 5 s` (`1,325 s`) | **`3 min 35 s`** (`215 s`: `180 s` train + `35 s` direct binary, `723 MiB` RAM) | **6.2× faster end-to-end** (**34.0×** faster on projection/binarization); 4 compressed binary GeoTIFFs total **1.57 MiB** (~`413 KB`/map) |
| **10-species × 2-scenario full workflow (train + current/future projection + direct binarization)** (30 models, 40 GeoTIFFs, `8400×8400`, 12 layers, 8 cores) | — | **`11 min 1 s`** (`661 s`: `433 s` train + `228 s` project, `758 MiB` RAM) | Complete multi-species modeling + 20 mean & 20 P10 binary GeoTIFFs in one workflow under **< 760 MiB** RAM |
| **Global ~1 km grid (933M pixels) & crash recovery** (`43200×21600`, 4 cores) | — | **`2 min 16 s`** (`488 MiB` RAM) | Completes inside a **512 MiB** memory budget; **30/30** forced-stop tests resumed with identical SHA-256 hashes |

> **Zero-drift accuracy & projection scaling**: Trained models and projected rasters match official Maxent 3.4.4 bit-for-bit (`12/12` `.lambdas` SHA-256 match, `0` float32 bit differences across 34.83M valid pixels and 50 test models, `6/6` fixed-seed training parity, and identical Windows/Linux CI digests). On multi-species GeoTIFF projection alone, MaxEnt Turbo reaches **36.5× faster** (`29.2×` incl. archival) on 4 species and projects **64 species (128 GeoTIFFs)** in **14 min 19 s** (`691 MiB` RAM; **93.8%** less source reading across 16 species). Full benchmark records: [Workstation JSON](docs/projection-benchmark-workstation.json) · [Matrix Report (中文)](docs/performance-matrix.zh-CN.md) · [4-Species Report (中文)](docs/performance-bounded.zh-CN.md).

## Core Features

### High-Performance Matrix Projection & Direct Binarization

- **Direct Multi-Threshold Binarization**: Classifies suitability directly in memory during projection—no intermediate Float32/ASC rasters or external GIS/R/Python post-processing required. Supports **binary-only mode** (up to **9.4×** faster than official ASC with **99.3%** Deflate L6 compression to `464,620 bytes` on an `8400×8400` grid) or simultaneous emission of multiple rules (`p10`, `maxss`, `mtp`, `eqss`, or fixed cutoffs) alongside optional continuous summaries (`mean`, `std`, `member`, `clamping`). Archived `maxentResults.csv` thresholds are automatically matched to the active `outputScale` (`cloglog`, `logistic`, `raw`, `cumulative`), emitting UInt8 (`0/1/255`) or legacy UInt16 (`0/10000/65535`) GeoTIFFs and recording exact `threshold_value` and `suitable_cells` summaries in `matrix.json` ([Threshold Rules](docs/THRESHOLD_RULES.md)).
- **Pure-Java Native GeoTIFF / BigTIFF & Legacy Grid I/O**: Reads uncompressed, Deflate (`predictor=2/3`), and LZW GeoTIFF / BigTIFF (`> 4 GiB`, Chunky and single-band Planar layouts) as well as `.mxe`, `.asc`, `.grd`, and `.bil` (with `.prj` CRS) directly in Java 8+ bytecode, writing ArcGIS/QGIS-ready Deflate GeoTIFFs with zero GDAL/JNI dependency ([supported formats](docs/KNOWN_LIMITATIONS.md#5-pure-java-geotiff-codec-scope)).
- **Shared Scenario Decoding & Bounded Memory**: Decodes each environmental raster strip once per scenario across all species and replicate members under an explicit `memoryBudgetMiB` cap, with double-buffered I/O and parallel chunk compression.

### Multi-Interface Ecosystem & Desktop Client

- **Desktop Client (`MaxEnt Turbo GUI v2.2.0`)**: Portable Windows x64 client with bundled OpenJDK 21 runtime and adaptive high-DPI layout, covering MXE-free model training, independent Jackknife/Response-Curve/Plot toggles, compute-weighted smoothed ETA, auto-linked `current` scenarios, per-scenario enable & output-mode overrides (`Continuous + Binary` / `Continuous only` / `Binary only`), standalone inference, preflight validation, optional input-audit bypass, responsive log tailing, and process-tree cancellation (see [Desktop Guide](docs/DESKTOP.md)).
- **JSON / NDJSON CLI** (`bin/maxent` and `bin/maxent.bat`): Exposes `train-archive`, `model-import`, `preflight`, `matrix-plan`, `matrix-project --progress-events`, `submit`, `status`, `cancel`, `resume`, `artifacts`, plus legacy `density.Project` compatibility (see [CLI Reference](docs/CLI_REFERENCE.md)).
- **Python SDK (`maxent-matrix`)**: Typed requests, streaming NDJSON progress callbacks, and direct `.to_rasterio()` integration (see [python/](python/)).
- **R Package (`maxentturbo`)**: Zero-`rJava` process-isolated interface supporting training, matrix projection, persistent jobs, `sf` occurrence inputs, and native `terra::SpatRaster` interoperability (see [R Package Guide](r/README.md)).

### Standalone Inference, Reproducibility & Fault Tolerance

- **Standalone Model Inference & Legacy Migration**: Project archived model bundles or import existing Maxent 3.4.4 outputs and standalone `.lambdas` files (`model-import`) directly onto new environmental scenarios without retraining.
- **Deterministic Random Seeds**: Preserves byte-identical parity with Maxent 3.4.4 in all upstream deterministic modes (`randomseed=false` for single runs, holdouts, and cross-validation) and extends deterministic `randomseedvalue` sequences across `bootstrap` and `subsample` replicates.
- **Block-Level Checkpoint Resume**: Commits durable window checkpoints backed by SHA-256 input seals so interrupted jobs resume cleanly from the last committed block.

## Quick Start

Download prebuilt archives from [GitHub Releases](https://github.com/foundanotusedname/maxent-turbo/releases) ([CI workflow](https://github.com/foundanotusedname/maxent-turbo/actions/workflows/ci.yml)).

| Distribution | Runtime | Verified Environments |
| --- | --- | --- |
| Desktop ZIPs (`zh-CN` / `en`) | Windows x64, OpenJDK 21 included | Startup & package manifest verified before release |
| `maxent-turbo-cli-v2.2.0.zip` | Java 8+, Windows & POSIX launchers | Windows & Ubuntu (Java 8 & 21) |
| Python SDK (`maxent-matrix`) | Python 3.9+ & Java 8+ | Python 3.12 on Windows & Ubuntu |
| R Package (`maxentturbo`) | R 4.0+ & Java 8+ | R on Windows & Ubuntu (Java 21) |

### Desktop (Windows x64)

Extract the portable Windows x64 archive and double-click `MaxEnt Turbo.bat` in the root folder.

### CLI (`preflight` + direct binary projection)

Extract `maxent-turbo-cli-v2.2.0.zip`, ensure `java` is on `PATH` (or set `JAVA_HOME`), and run:

```powershell
# Windows
.\bin\maxent.bat preflight templates\matrix_project_template.json
.\bin\maxent.bat matrix-project templates\matrix_project_template.json --progress-events
```

```sh
# Linux / macOS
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

### Build & Verify from Source

Requires **Python 3.9+** and **JDK 8+** (Java 8 bytecode target; zero external Maven/Gradle downloads).

```bash
# 1. Build the matrix CLI JAR
python scripts/build.py --output build/matrix-release \
  --main-class density.backend.BackendCli \
  --artifact build/maxent-matrix.jar

# 2. Verify CLI entrypoint
java -jar build/maxent-matrix.jar help

# 3. Package portable CLI + Python SDK + R package bundle (optional)
python scripts/package_matrix_release.py --jar build/maxent-matrix.jar
```

If `javac` or `java` is not on `PATH`, pass `--javac` and `--java` explicitly. Full Java, Python, R, and bit-exact verification suites are documented in [CONTRIBUTING.md](CONTRIBUTING.md).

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
