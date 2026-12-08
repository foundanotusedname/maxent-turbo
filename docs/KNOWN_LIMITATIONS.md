# Known Limitations and Scope Boundaries

MaxEnt Turbo is intentionally scoped as a **bit-exact, high-throughput, restartable multi-scenario projection engine and workflow suite** built on top of Maxent 3.4.4. To maintain full transparency for scientific users and peer review, the following scope boundaries and inherited upstream behaviors are explicitly documented:

## 1. Training and Projection Evidence
- MaxEnt Turbo re-engineers the Maxent 3.4.4 training and projection pipelines while preserving numerical equivalence with official Maxent 3.4.4. Fixed-seed training parity tests compare `.lambdas`, `_samplePredictions.csv`, `_omission.csv`, `maxentResults.csv`, and diagnostic plot outputs against official Maxent 3.4.4 across SWD and raster configurations. [Seed parity verifier](../scripts/verify_seed_parity.py)
- Paired training wall-clock benchmarks compare MaxEnt Turbo directly against official Maxent 3.4.4 on identical SWD inputs, thread counts, and diagnostic settings (see [README.md](../README.md#benchmark-summary)). Multi-species projection benchmarks start from archived model packages and measure projection and output writing. [Workstation benchmark data](projection-benchmark-workstation.json) · [Paired projection benchmark data](projection-benchmark-data.json)

## 2. Seed Reproducibility Boundary vs. Upstream Maxent 3.4.4
- **Tested upstream parity**. With the default fixed seed (`randomseed=false`, `randomseedvalue=0`), the tested SWD and raster cases for single runs, 25% holdout and three-fold cross-validation produced byte-identical `.lambdas`, `_samplePredictions.csv` and `_omission.csv` files.
- **Repeatable bootstrap and subsampling**. Upstream Maxent 3.4.4 switches to a wall-clock seed for repeated bootstrap and subsampling runs. Turbo honors the fixed seed and draws successive replicates from a reproducible sequence. Bootstrap samples with replacement and subsampling replicates can overlap. Setting `randomseed=true` uses a wall-clock seed.

## 3. Global Static State in Legacy Training Core
- Upstream `density.Utils` and `density.Extractor` store run configuration, RNG state, logging streams, and cancellation flags in process-global `static` fields.
- Therefore, concurrent `Runner` training tasks cannot safely share one JVM process. MaxEnt Turbo's `JobService`, `BatchRunner`, and `TrainingService` isolate training jobs in separate worker JVM processes.

## 4. Inherited Legacy CLI / Raster Quirks Preserved for Compatibility
- **Legacy CLI exit status**: In the untouched `density.MaxEnt` legacy entry point, certain validation failures (such as a missing output directory) report an error message while returning process exit code `0`. Users requiring strict programmatic exit codes (`0` success, `1` execution failure, `2` invalid request/preflight failure, `3` cancellation) should use `BackendCli` (`maxent-matrix.jar`), the Python SDK, or the R package.
- **Legacy SHORT / BIL quirks**: Round-1 buffered I/O intentionally retains upstream primitive decoding edge behavior for legacy DIVA/GRD `SHORT` rasters and upstream BIL header reader resource handling rather than silently altering historical binary decoding semantics. New workflows should use native GeoTIFF/BigTIFF.

## 5. Pure-Java GeoTIFF Codec Scope
- `GeoTiffWindowSource` and `GeoTiffWriter` are pure-Java implementations requiring zero GDAL/JNI native libraries. They support uncompressed, Deflate (with optional horizontal/floating-point predictors 2 and 3), and LZW compression, standard and BigTIFF (> 4 GiB) files, stripped and tiled layouts, and single-band Chunky or Planar layouts.
- Exotic TIFF compression schemes (e.g., ZSTD, JPEG, LERC, PackBits) or multi-band interleaved inputs must be converted to standard single-band uncompressed/Deflate/LZW GeoTIFFs before projection.

## 6. Scaling Ceiling Under I/O-Bound Regimes
- Because MaxEnt Turbo eliminates redundant decompression across species sharing a scenario and executes arithmetic in compact float loops, small-feature models on high-resolution rasters can become I/O-, compression-, or checkpoint-fsync-bound at high thread counts (e.g., `parallelism >= 8`). Strong-scaling efficiency therefore depends on model feature complexity, species count per shared job, and storage throughput.
