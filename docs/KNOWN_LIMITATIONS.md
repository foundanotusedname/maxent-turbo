# Known Limitations and Scope Boundaries

MaxEnt Turbo is intentionally scoped as a **bit-exact, high-throughput, restartable multi-scenario projection engine and workflow suite** built on top of Maxent 3.4.4. To maintain full transparency for scientific users and peer review, the following scope boundaries and inherited upstream behaviors are explicitly documented:

## 1. Model Training Solver Is Not Accelerated
- MaxEnt Turbo preserves the upstream Maxent 3.4.4 statistical optimization core (`Sequential.java`, `FeaturedSpace.java`, and `Feature*.java`) unchanged so that trained `.lambdas` models remain numerically identical to canonical Maxent 3.4.4.
- Consequently, single-model training speed is essentially unchanged relative to Maxent 3.4.4. Performance gains apply to raster I/O, projection/inference, multi-species shared-scenario GeoTIFF matrix projection, and workflow orchestration.

## 2. Seed Reproducibility Boundary vs. Upstream Maxent 3.4.4
- **Exact parity with upstream Maxent 3.4.4**: In all training modes where upstream Maxent 3.4.4 supports deterministic seeding (`randomseed=false` with default `randomseedvalue=0`), namely single runs (SWD or raster, with or without `randomtestpoints`) and $k$-fold cross-validation (`replicatetype=crossvalidate`), MaxEnt Turbo uses the exact same `java.util.Random(0)` / `java.util.Random(11111)` PRNG streams and produces SHA-256 byte-identical `.lambdas`, `_samplePredictions.csv`, and `_omission.csv` files.
- **Documented reproducibility extension**: In upstream Maxent 3.4.4, `bootstrap` and `subsample` runs with `replicates > 1` forcibly override `randomseed=false` to `randomseed=true` (`System.currentTimeMillis()`), making repeated runs non-deterministic. MaxEnt Turbo honors `randomseed=false` (with `randomseedvalue=0` or any user integer) across bootstrap and subsample replicates so repeated runs are deterministic while drawing distinct partitions across replicates. Setting `randomseed=true` retains wall-clock randomization.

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
