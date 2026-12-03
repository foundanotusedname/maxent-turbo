# MaxEnt Turbo CLI and SDK Reference

## Entry Points

From the extracted CLI ZIP, use `bin/maxent` on POSIX systems, `bin/maxent.bat` on Windows, or call the JAR directly with Java 8 or later. Set the input and output paths in the request templates before running a job.

```bash
java -jar bin/maxent-matrix.jar help
java -jar bin/maxent-matrix.jar train-archive templates/train_archive_template.json
java -jar bin/maxent-matrix.jar preflight templates/matrix_project_template.json
java -jar bin/maxent-matrix.jar matrix-project templates/matrix_project_template.json --progress-events
```

Every command writes a single UTF-8 JSON envelope (`{"ok":true|false, ...}`) to `stdout` (preceded by line-delimited NDJSON progress events when `--progress-events` is enabled) and operational logs to `stderr`. Process exit codes are standardized: `0` success, `1` execution error, `2` invalid request or failed preflight, `3` cancelled.

## Commands

| Command | Argument | Purpose |
| --- | --- | --- |
| `help` | none | Print supported commands, schema version, and exit codes. |
| `train-archive` | training JSON | Train models from SWD CSV or aligned raster directory and emit verified model packages with archived thresholds and diagnostics. |
| `model-import` | import JSON | Package an existing MaxEnt training directory (`sourceDirectory`, `speciesId`, `outputDirectory`, optional `includeDiagnostics`) or a single `.lambdas` file. |
| `model-inspect` | archive dir | Return manifest metadata: member IDs, required variables, archived thresholds, and file digests. |
| `model-verify` | archive dir | Re-verify manifest SHA-256 digests and diagnostic integrity. |
| `preflight` | matrix JSON | Validate model dependencies, per-scenario grid geometry/CRS alignment, output disk capacity, and memory budget without writing outputs. |
| `matrix-plan` | matrix JSON | Return planned strip/tile window geometry, block counts, product layout, and peak memory estimate. |
| `matrix-project` | matrix JSON | Execute a shared-input, restartable matrix projection synchronously (supports `--progress-events`). |
| `submit` | job JSON | Launch an isolated background worker JVM (`kind`: `train`, `project`, `batch`, or `matrix-project`). |
| `status` / `cancel` / `resume` / `artifacts` / `cleanup` | job dir | Inspect persistent state, request safe cancellation, resume from committed blocks, verify artifacts, or clean checkpoints. |

## Matrix Projection Request Schema

```json
{
  "schemaVersion": 1,
  "outputDirectory": "/path/to/jobs/run-001",
  "memoryBudgetMiB": 768,
  "parallelism": 8,
  "outputScale": "cloglog",
  "inputVerification": "blocks",
  "scenarios": [
    {
      "id": "current",
      "layers": {
        "bio01": "/path/to/current/bio01.tif",
        "bio12": "/path/to/current/bio12.tif"
      }
    }
  ],
  "models": [
    {
      "id": "species-a",
      "package": "/path/to/models/species-a",
      "members": ["rep-0", "rep-1", "rep-2"]
    }
  ],
  "products": [
    {"id": "mean", "kind": "continuous", "statistic": "mean", "codec": "deflate", "predictor": 3},
    {"id": "std", "kind": "continuous", "statistic": "std", "codec": "deflate", "predictor": 3},
    {"id": "binary_p10", "kind": "binary", "statistic": "mean", "codec": "deflate", "level": 6, "threshold": "p10"}
  ]
}
```

Key fields:
- **`outputScale`**: `cloglog` (default), `logistic`, `raw`, or `cumulative`.
- **`scenarios[]`**: each scenario maps variable names to GeoTIFF (`.tif`/`.tiff`), ASC (`.asc`), GRD (`.grd`), BIL (`.bil`), or MXE (`.mxe`) rasters. Optional `productIds` overrides the emitted product subset for that scenario (e.g., binary-only future outputs without allocating or writing Float32 rasters).
- **`products[]`**: `kind` in `continuous`, `binary`, `clamping`; `statistic` in `mean`, `std`, `member` (with `member: "rep-0"`). Codecs: `deflate` (`level` 0–9), `lzw`, or `none`; TIFF `predictor`: `1` (none), `2` (horizontal integer), `3` (floating-point). Optional `forceBigTiff: true`.
- **`inputVerification`**: `blocks` (default; records and verifies per-compressed-block SHA-256 digests in the read buffer before decompression), `sha256` (adds whole-file SHA-256 check), or `none` (skip content hashing and verify metadata only). Passing `sourceSealDirectory` from an earlier job reuses verified block seals across runs with zero rescanning.
- **`skipInputAudit`** (training requests): optional boolean (`false` by default) to skip full SHA-256 content hashing of training rasters. Training defaults to `outputgrids: false` (all user rasters are generated as Deflate GeoTIFFs via `matrix-project`).
- **`outputLayout`**: `scenario-first` (default) or `species-first` (writes products under `<productDirectory>/<species>/projections/<scenario>/`).
- **`productProfile`**: `native-float32` (default: Float32 continuous/clamping, UInt8 binary `0/1/255`) or `legacy-uint16` (compatibility profile for legacy UInt16 pipelines `0/10000/65535`).

## Streaming Progress Protocol (`--progress-events`)

When `--progress-events` is passed, `stdout` emits UTF-8 NDJSON events followed by the terminal JSON envelope:

```jsonl
{"event":"task_start","total_scenarios":2,"total_models":4,"total_strips":100800}
{"event":"progress","scenario":"ssp245","completed_strips":50400,"percent":50.0,"mpixels_per_sec":21.4,"eta_seconds":12}
{"event":"scenario_complete","scenario":"ssp245","elapsed_seconds":24.5}
{"event":"task_complete","total_elapsed_seconds":50.2,"result":{"status":"completed"}}
{"ok":true,"command":"matrix-project","result":{"status":"completed"}}
```

## Python SDK (`maxent-matrix`)

```python
from maxent_matrix import MatrixProjector

projector = MatrixProjector()
result = projector.run_streaming(
    "templates/matrix_project_template.json",
    on_progress=lambda ev: print(ev["event"], ev.get("percent")),
)
with result.to_rasterio("binary_p10", model_id="species-a", scenario_id="current") as ds:
    suitability = ds.read(1, masked=True)
```

## R Package (`maxentturbo`)

See [r/README.md](../r/README.md) for installation and full R / `terra::SpatRaster` workflow examples.
