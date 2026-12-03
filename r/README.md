# MaxEnt Turbo for R (`maxentturbo`)

`maxentturbo` provides a native, `rJava`-free R interface to the MaxEnt Turbo
(MaxEnt 2.0) Java backend CLI (`density.backend.BackendCli`). It requires R 4.0
or later, Java 8 or later, and the MaxEnt Turbo matrix CLI JAR. Install `terra`
for `SpatRaster` input and GeoTIFF output access (and optionally `sf` for `sf`
occurrence point inputs, or `cli` for styled progress messages).

## Install

Install the dependencies in R, then run `R CMD INSTALL r` from the repository or extracted CLI release directory. Install `terra` for raster access.

```r
install.packages(c("jsonlite", "processx"))
```

```r
library(maxentturbo)
```

The client discovers the JAR from `MAXENT_MATRIX_JAR`, `MAXENT_TURBO_JAR`, an
installed package JAR, the release's `bin/` directory, or the source checkout's
`build/` directory. Java is discovered from the release's bundled `runtime/`,
`MAXENT_JAVA_HOME`, `JAVA_HOME`, or `PATH`. Configure explicit paths to use the
package from any working directory:

```r
client <- maxent_client(jar_path = "/absolute/path/to/bin/maxent-matrix.jar")
maxent_help(client)
```

Use `maxent_configure(jar_path = ...)` to set the default client for the
current R session. To build the JAR from the source checkout, follow the
[matrix release build instructions](../docs/CLI_REFERENCE.zh-CN.md#从源码构建发布包).

## Train, inspect, or import a model

`maxent_train()` accepts CSV paths or in-memory R `data.frame` / `sf` point
objects for `samples`, and an aligned raster directory, background SWD CSV, or
SWD `data.frame` for `environment`. Use `maxent_options()` for validated,
IDE-discoverable MaxEnt Turbo training options (including fixed seeds via
`randomseedvalue`):

```r
opts <- maxent_options(
  replicates = 5,
  replicatetype = "Crossvalidate",
  randomseed = FALSE,
  randomseedvalue = 42,
  threads = 4
)

training <- maxent_train(
  samples = "data/presence.csv",          # or a data.frame / sf POINT object
  environment = "data/training-layers",   # or a background SWD CSV / data.frame
  output_directory = "jobs/training",
  options = opts
)

archive <- training$models[[1]]$directory
maxent_model_verify(archive)
maxent_variables(archive)
maxent_members(archive)
maxent_thresholds(archive)
maxent_results_table(archive)
```

To import a legacy MaxEnt output directory or a single `.lambdas` file, call
`maxent_model_import()`.

## Project across multiple scenarios and species

```r
request <- maxent_matrix_request(
  output_directory = "jobs/matrix",
  scenarios = list(
    maxent_scenario("current", "data/current"),
    maxent_scenario("future", c(bio01 = "data/future/bio01.tif",
                                bio12 = "data/future/bio12.tif"))
  ),
  models = as_maxent_models(training),
  products = list(
    maxent_product("mean", "continuous", statistic = "mean"),
    maxent_product("stddev", "continuous", statistic = "std"),
    maxent_product("binary_p10", "binary", statistic = "mean", threshold = "p10")
  ),
  parallelism = 4
)

preflight <- maxent_preflight(request, strict = TRUE)
plan <- maxent_matrix_plan(request)

# Pass on_progress = TRUE for built-in console progress, or a custom function(event)
result <- maxent_project(request, on_progress = TRUE)

suitability <- maxent_rast(result, "mean", scenario_id = "current")
current_stack <- maxent_rasters(result, scenario_id = "current", stack = TRUE)
maxent_artifact_table(result)
maxent_binary_products(result)
```

`maxent_scenario()` accepts a named vector of GeoTIFF/MXE/ASC/GRD/BIL paths, a
directory whose file stems match the model variables, or a named
`terra::SpatRaster`. Pass `product_ids` to override the top-level `products`
list for a specific scenario (for example, emitting only binary GeoTIFFs for
future scenarios). Use `input_verification = "none"` in
`maxent_matrix_request()` or `skip_input_audit = TRUE` in `maxent_train()` to
skip full source-raster SHA-256 hashing on very large grids. Use
`raster_directory` to export an in-memory or multiband `SpatRaster` as
single-band GeoTIFFs (keep those files intact for the lifetime of the job).

The preflight, plan, and project functions also accept a native request list or
the path to a JSON request file. For legacy single-model or shared-input
workflows, `maxent_inputs_prepare()`, `maxent_project_single()`, and
`maxent_batch()` expose the remaining backend CLI commands. See the
[matrix CLI reference](../docs/CLI_REFERENCE.zh-CN.md) for all schema fields
and NDJSON progress events.

## Run and manage persistent jobs

```r
request$outputDirectory <- file.path(getwd(), "jobs", "matrix-async")
job <- maxent_submit(request)
status <- maxent_wait(job, timeout = 600, on_status = function(s) message(s$status))

res <- maxent_result(job)
suitability <- maxent_rast(job, "mean", scenario_id = "current")
maxent_binary_products(job)
maxent_artifacts(job)
```

Use `maxent_status()` to poll once, `maxent_cancel()` to request a
safe-boundary cancellation, `maxent_resume(job, on_progress = TRUE)` to
continue a recoverable job, or `maxent_cleanup()` to apply the backend's
post-completion cleanup policy. These functions also accept a job directory
path directly from a new R session. CLI failures raise structured
`maxent_error` conditions (`maxent_invalid_request_error`,
`maxent_cancelled_error`) with fields `code`, `exit_status`, `stderr`,
`details`, and `command`.
