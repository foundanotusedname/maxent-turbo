test_that("the R SDK trains, inspects, imports, projects, resumes, and manages real backend jobs", {
  jar <- Sys.getenv("MAXENT_MATRIX_JAR")
  skip_if(!nzchar(jar), "Set MAXENT_MATRIX_JAR to run the backend integration test")
  skip_if_not_installed("terra", minimum_version = "1.7.0")

  java_options <- Sys.getenv("JAVA_TOOL_OPTIONS", unset = NA_character_)
  if (.Platform$OS.type == "windows" && (is.na(java_options) || !nzchar(java_options))) {
    # The tiny fixture needs little memory, including in independently launched workers.
    Sys.setenv(JAVA_TOOL_OPTIONS = "-XX:+UseSerialGC")
    on.exit({
      if (is.na(java_options)) Sys.unsetenv("JAVA_TOOL_OPTIONS")
      else Sys.setenv(JAVA_TOOL_OPTIONS = java_options)
    }, add = TRUE)
  }
  client <- maxent_client(jar_path = jar, java_opts = c("-Xms16m", "-Xmx128m"))
  help_info <- maxent_help(client = client)
  expect_identical(help_info$schemaVersion, 1L)
  expect_true("matrix-project" %in% unlist(help_info$commands))

  parent <- tempfile(pattern = "maxent-r-")
  dir.create(parent)
  on.exit(unlink(parent, recursive = TRUE), add = TRUE)
  name <- "\u6d4b\u8bd5 folder"
  if (is.na(iconv(name, from = "UTF-8", to = ""))) name <- "test folder"
  root <- file.path(parent, name)
  dir.create(root)
  covariates <- function(x, y) {
    data.frame(v1 = 0.75 * (x - 0.5) + 0.1 * (y - 0.5),
               v2 = 0.3 * (x - 0.5) + 0.1 * (y - 0.5)^2)
  }
  coordinates <- expand.grid(longitude = seq(0.5, 11.5), latitude = seq(0.5, 11.5))
  background <- data.frame(species = "background", coordinates,
                           covariates(coordinates$longitude, coordinates$latitude))
  samples <- subset(background, longitude >= 4.5 & longitude <= 9.5 &
                      latitude >= 5.5 & latitude <= 8.5)
  samples$species <- "fixture"

  # 1. Train directly from in-memory data.frames with reproducible fixed-seed options
  train_opts <- maxent_options(
    replicates = 2L,
    replicatetype = "crossvalidate",
    randomseed = FALSE,
    randomseedvalue = 42L,
    threads = 1L,
    maximumiterations = 25L,
    pictures = FALSE
  )
  training <- maxent_train(
    samples, background, file.path(root, "training-a"),
    options = train_opts, client = client
  )
  expect_s3_class(training, "maxent_train_result")
  expect_identical(training$status, "completed")
  expect_length(training$models, 1L)
  archive <- training$models[[1L]]$directory

  # Inspect, verify, variables, members, thresholds, and maxentResults.csv
  expect_identical(maxent_model_verify(archive, client = client)$status, "verified")
  info <- maxent_model_inspect(archive, client = client)
  expect_s3_class(info, "maxent_model_info")
  expect_identical(info$speciesId, "fixture")
  expect_identical(maxent_variables(info), c("v1", "v2"))
  expect_identical(maxent_members(info), c("rep-0", "rep-1"))
  thresholds <- maxent_thresholds(info)
  expect_s3_class(thresholds, "data.frame")
  expect_gt(nrow(thresholds), 0L)
  results_csv <- maxent_results_table(archive)
  expect_s3_class(results_csv, "data.frame")
  expect_true("Training AUC" %in% names(results_csv))

  # Reproducibility check with identical fixed randomseedvalue
  training_repeat <- maxent_train(
    samples, background, file.path(root, "training-b"),
    options = train_opts, client = client
  )
  repeat_csv <- maxent_results_table(training_repeat$models[[1L]])
  expect_equal(repeat_csv[["Training AUC"]], results_csv[["Training AUC"]])

  # 2. Import both legacy directory and single .lambdas file
  raw_training_dir <- file.path(root, "training-a", "training-attempts",
                                list.files(file.path(root, "training-a", "training-attempts"))[[1L]],
                                "training")
  imported_dir <- maxent_model_import(
    source_directory = raw_training_dir,
    species_id = "fixture",
    output_directory = file.path(root, "imported-dir"),
    include_diagnostics = FALSE,
    client = client
  )
  expect_identical(imported_dir$id, "fixture")
  expect_identical(maxent_model_verify(imported_dir$directory, client = client)$status, "verified")

  single_lambdas <- file.path(archive, "kernels", "rep-0", "model.lambdas")
  imported_single <- maxent_model_import(
    lambdas = single_lambdas,
    output_directory = file.path(root, "imported-single"),
    defaults = list(outputformat = "cloglog"),
    metadata = list(source = "r-test"),
    client = client
  )
  expect_identical(maxent_members(imported_single), "rep-0")

  # 3. Build GeoTIFF scenarios (reusing disk single-band + exporting in-memory SpatRaster)
  grid <- terra::rast(nrows = 12L, ncols = 12L, xmin = 0, xmax = 12,
                      ymin = 0, ymax = 12, crs = "EPSG:4326")
  centres <- terra::xyFromCell(grid, seq_len(terra::ncell(grid)))
  values <- covariates(centres[, 1L], centres[, 2L])
  layers <- stats::setNames(file.path(root, paste0(names(values), ".tif")), names(values))
  for (layer_name in names(layers)) {
    terra::values(grid) <- values[[layer_name]]
    terra::writeRaster(grid, layers[[layer_name]], datatype = "FLT4S", gdal = "COMPRESS=NONE")
  }
  rasters <- terra::rast(unname(layers))
  names(rasters) <- names(layers)
  current <- maxent_scenario("current", rasters)
  future_layers <- c(grid, grid)
  terra::values(future_layers) <- as.matrix(values)
  names(future_layers) <- names(layers)
  future <- maxent_scenario("future", future_layers, raster_directory = root)
  models <- as_maxent_models(training)
  products <- list(
    maxent_product("suitability", "continuous", statistic = "mean"),
    maxent_product("stddev", "continuous", statistic = "std"),
    maxent_product("binary_p10", kind = "binary", statistic = "mean", threshold = "p10")
  )
  build_request <- function(directory, scenarios = list(current, future),
                            output_layout = "scenario-first", product_directory = NULL) {
    maxent_matrix_request(
      file.path(root, directory), scenarios, models, products,
      memory_budget_mib = 256L,
      output_layout = output_layout,
      product_directory = product_directory
    )
  }

  # 4. Preflight (pass and fail) + matrix-plan
  request <- build_request("projection")
  request_file <- file.path(root, "projection request.json")
  jsonlite::write_json(request, request_file, auto_unbox = TRUE)
  preflight <- maxent_preflight(request_file, client = client)
  expect_s3_class(preflight, "maxent_preflight")
  expect_true(preflight$ok)
  expect_gt(preflight$estimatedOutputBytes, 0)
  expect_true(length(maxent_matrix_plan(request, client = client)) > 0L)
  expect_false(dir.exists(request$outputDirectory))

  invalid <- build_request("invalid", list(maxent_scenario("missing", layers["v1"])))
  report <- maxent_preflight(invalid, client = client)
  expect_false(report$ok)
  expect_true(any(vapply(report$diagnostics, `[[`, character(1), "code") == "MISSING_VARIABLE"))
  expect_error(maxent_preflight(invalid, client = client, strict = TRUE),
               class = "maxent_invalid_request_error")

  # 5. Streaming matrix projection + artifact table + terra stacking
  events <- character()
  result <- maxent_project(request, client = client, on_progress = function(event) {
    events <<- c(events, event$event)
  })
  expect_identical(events[[1L]], "task_start")
  expect_identical(utils::tail(events, 1L), "task_complete")
  expect_equal(sum(events == "scenario_complete"), 2L)
  expect_s3_class(result, "maxent_matrix_result")
  expect_identical(result$status, "completed")
  expect_length(result$artifacts, 6L)

  art_tbl <- maxent_artifact_table(result)
  expect_equal(nrow(art_tbl), 6L)
  expect_equal(nrow(maxent_artifact_table(result, kind = "binary")), 2L)

  binary_products <- maxent_binary_products(result)
  expect_identical(binary_products$threshold_rule, rep("10_percentile_training_presence", 2L))
  expect_named(maxent_rasters(result, "binary_p10"),
               c("current/fixture/binary_p10", "future/fixture/binary_p10"))
  stacked_current <- maxent_rasters(result, scenario_id = "current", stack = TRUE)
  expect_s4_class(stacked_current, "SpatRaster")
  expect_equal(terra::nlyr(stacked_current), 3L)

  binary <- maxent_rast(result, "binary_p10", model_id = "fixture", scenario_id = "current")
  expect_s4_class(binary, "SpatRaster")
  expect_equal(dim(binary), c(12L, 12L, 1L))
  expect_equal(sort(unique(as.vector(terra::values(binary)))), c(0, 1))

  # 6. Species-first output layout with separate product_directory
  sf_products_dir <- file.path(root, "species-products")
  sf_req <- build_request(
    "species-job", scenarios = list(current),
    output_layout = "species-first", product_directory = sf_products_dir
  )
  sf_res <- maxent_project(sf_req, client = client)
  expect_identical(sf_res$outputLayout, "species-first")
  expect_true(file.exists(file.path(
    sf_products_dir, "fixture", "projections", "current",
    "fixture_current_binary_p10_uint8.tif"
  )))

  # 7. Resume preserves identical SHA-256 digests
  resumed <- maxent_resume(request$outputDirectory, client = client)
  expect_s3_class(resumed, "maxent_matrix_result")
  expect_identical(resumed$status, "completed")
  expect_equal(lapply(resumed$artifacts, `[[`, "sha256"),
               lapply(result$artifacts, `[[`, "sha256"))

  # 8. Async submit -> wait (with on_status) -> maxent_result -> direct job accessors -> cleanup
  job <- maxent_submit(build_request("background", list(current)), client = client)
  expect_s3_class(job, "maxent_job")
  polled_statuses <- character()
  finished <- maxent_wait(job, timeout = 45, on_status = function(s) {
    polled_statuses <<- c(polled_statuses, s$status)
  })
  expect_identical(finished$status, "completed")
  expect_true("completed" %in% polled_statuses)

  loaded <- maxent_result(job)
  expect_s3_class(loaded, "maxent_matrix_result")
  expect_s4_class(maxent_rast(job, "binary_p10", scenario_id = "current"), "SpatRaster")
  expect_equal(nrow(maxent_binary_products(job)), 1L)
  expect_equal(nrow(maxent_artifact_table(job$jobDirectory, client = client)), 3L)

  final_artifacts <- maxent_artifacts(job)$artifacts
  expect_length(final_artifacts, 3L)
  maxent_cleanup(job)
  expect_equal(maxent_artifacts(job)$artifacts, final_artifacts)

  # Cancel on a terminal job returns cleanly with status = completed
  cancelled_info <- maxent_cancel(job)
  expect_identical(cancelled_info$status, "completed")

  # 9. Shared inputs-prepare + legacy single-model projection (ASC) + ASC matrix scenario override with input_verification = "none"
  asc_dir <- file.path(root, "asc-layers")
  dir.create(asc_dir)
  asc_paths <- stats::setNames(file.path(asc_dir, paste0(names(values), ".asc")), names(values))
  for (layer_name in names(asc_paths)) {
    mat <- matrix(values[[layer_name]], nrow = 12L, ncol = 12L, byrow = TRUE)
    header <- c("ncols 12", "nrows 12", "xllcorner 0", "yllcorner 0",
                "cellsize 1", "NODATA_value -9999")
    rows <- apply(mat, 1L, function(row) paste(format(row, trim = TRUE, digits = 8), collapse = " "))
    writeLines(c(header, rows), asc_paths[[layer_name]])
  }

  # Matrix projection using scanned ASC directory + binary-only scenario product_ids + input_verification = "none"
  train_skip <- maxent_train(
    samples, background, file.path(root, "training-skip-audit"),
    options = train_opts, skip_input_audit = TRUE, client = client
  )
  expect_identical(train_skip$status, "completed")
  asc_current <- maxent_scenario("current", asc_dir)
  asc_future_bin <- maxent_scenario("future", asc_dir, product_ids = "binary_p10")
  override_req <- maxent_matrix_request(
    file.path(root, "override-proj"),
    list(asc_current, asc_future_bin),
    as_maxent_models(train_skip),
    list(
      maxent_product("suitability", "continuous", statistic = "mean"),
      maxent_product("binary_p10", kind = "binary", statistic = "mean", threshold = "p10")
    ),
    memory_budget_mib = 256L,
    input_verification = "none"
  )
  override_res <- maxent_project(override_req, client = client)
  expect_identical(override_res$status, "completed")
  expect_identical(override_res$inputVerification, "none")
  expect_length(override_res$artifacts, 3L)
  fut_arts <- maxent_artifact_table(override_res, scenario_id = "future")
  expect_identical(fut_arts$product_id, "binary_p10")
  expect_identical(fut_arts$sample_type, "UINT8")

  prepared <- maxent_inputs_prepare(file.path(root, "prepared-inputs"), asc_paths, client = client)
  expect_true(file.exists(file.path(prepared$directory, "inputs.json")))

  single_proj <- maxent_project_single(list(
    schemaVersion = 1L,
    model = file.path(root, "imported-single"),
    outputDirectory = file.path(root, "single-proj"),
    blockRows = 6L,
    options = list(outputformat = "cloglog", doclamp = TRUE),
    scenarios = list(list(id = "current", preparedInputs = prepared$directory)),
    products = list(list(id = "suit", kind = "continuous", format = "mxe"))
  ), client = client)
  expect_identical(single_proj$status, "completed")
  expect_length(single_proj$artifacts, 1L)

  # 10. Bounded batch runner
  batch_res <- maxent_batch(list(
    schemaVersion = 1L,
    outputDirectory = file.path(root, "batch-run"),
    workers = 1L,
    workerHeapMiB = 128L,
    memoryBudgetMiB = 512L,
    jobs = list(list(
      id = "job-1",
      kind = "project",
      request = list(
        schemaVersion = 1L,
        model = file.path(root, "imported-single"),
        outputDirectory = file.path(root, "batch-job-1"),
        blockRows = 6L,
        options = list(outputformat = "cloglog", doclamp = TRUE),
        scenarios = list(list(id = "current", preparedInputs = prepared$directory)),
        products = list(list(id = "suit", kind = "continuous", format = "mxe"))
      )
    ))
  ), client = client)
  expect_identical(batch_res$status, "completed")
})
