test_that("request encoding preserves object and singleton array fields", {
  path <- tempfile(fileext = ".json")
  on.exit(unlink(path))
  scenario <- maxent_scenario("current", c(bio1 = "bio1.tif"))
  model <- maxent_model("species", "archive", members = "rep-0",
                        prediction_options = list())
  matrix <- maxent_matrix_request("products", scenario, list(species = model),
                                  maxent_product("threshold", "binary", threshold = 0))
  maxentturbo:::maxent_write_request(list(kind = "matrix-project", request = matrix), path)
  parsed <- jsonlite::fromJSON(path, simplifyVector = FALSE)
  expect_identical(parsed$request$models[[1L]]$members, list("rep-0"))
  expect_named(parsed$request$scenarios[[1L]]$layers, "bio1")
  expect_equal(parsed$request$products[[1L]]$threshold, 0)
  expect_match(paste(readLines(path, warn = FALSE), collapse = ""),
               '"predictionOptions":{}', fixed = TRUE)

  options <- maxent_options(
    replicates = 3,
    replicatetype = "crossvalidate",
    randomseed = FALSE,
    randomseedvalue = 42,
    l2lqthreshold = 12,
    togglelayertype = "categorical:bio1",
    setfeaturebeta = "linear:0.5"
  )
  expect_identical(options$replicatetype, "Crossvalidate")
  expect_identical(options$randomseedvalue, 42L)
  expect_identical(options$l2lqthreshold, 12L)
  maxentturbo:::maxent_write_request(list(options = options), path)
  parsed <- jsonlite::fromJSON(path, simplifyVector = FALSE)
  expect_identical(parsed$options$togglelayertype, list("categorical:bio1"))
  expect_identical(parsed$options$setfeaturebeta, list("linear:0.5"))
  expect_identical(parsed$options$randomseedvalue, 42L)
})

test_that("request builders validate non-finite values, layout rules, and options", {
  path <- tempfile(fileext = ".json")
  on.exit(unlink(path))
  expect_error(
    maxentturbo:::maxent_write_request(list(threshold = NaN), path),
    class = "maxent_error"
  )
  expect_error(
    maxentturbo:::maxent_write_request(list(threshold = Inf), path),
    class = "maxent_error"
  )
  expect_error(
    maxentturbo:::maxent_write_request(list(name = NA_character_), path),
    class = "maxent_error"
  )

  expect_error(maxent_product("b", "binary", threshold = -0.1), "nonnegative")
  expect_error(maxent_product("b", "binary", threshold = Inf), "nonnegative")
  expect_error(maxent_product("m", "continuous", level = 10), class = "maxent_error")
  expect_error(maxent_product("m", "continuous", predictor = 4), class = "maxent_error")

  sc <- maxent_scenario("cur", c(bio1 = "bio1.tif"))
  sc_legacy <- maxent_scenario("cur", c(bio1 = "bio1.tif"), legacy_path = "2050/ssp245/gcm")
  md <- maxent_model("sp", "archive")
  pr <- maxent_product("mean")
  expect_error(
    maxent_matrix_request("out", sc, md, pr, product_directory = "prods"),
    "species-first"
  )
  expect_error(
    maxent_matrix_request("out", sc_legacy, md, pr, output_layout = "species-first"),
    "scenario-first"
  )

  expect_error(maxent_options(samplesfile = "bad.csv"), "Reserved")
  expect_error(maxent_options(defaultprevalence = 1.0), "out of range")
  expect_error(maxent_options(replicatetype = "unknown"), "replicatetype")
  expect_error(maxent_options(threads = 2, THREADS = 4), "Duplicate")
})

test_that("scenario directory scanning and model helpers handle edge cases", {
  root <- tempfile("maxent-scan-")
  dir.create(root, recursive = TRUE)
  on.exit(unlink(root, recursive = TRUE), add = TRUE)

  expect_error(maxent_scenario("missing", file.path(root, "does-not-exist")),
               "does not exist")

  empty_dir <- file.path(root, "empty")
  dir.create(empty_dir)
  expect_error(maxent_scenario("empty", empty_dir), "no supported raster files")

  dup_dir <- file.path(root, "dup")
  dir.create(dup_dir)
  file.create(file.path(dup_dir, "bio1.tif"))
  file.create(file.path(dup_dir, "bio1.asc"))
  expect_error(maxent_scenario("dup", dup_dir), "Duplicate variable")

  good_dir <- file.path(root, "good")
  dir.create(good_dir)
  file.create(file.path(good_dir, "bio01.tif"))
  file.create(file.path(good_dir, "bio02.asc"))
  file.create(file.path(good_dir, "bio02.prj"))
  file.create(file.path(good_dir, "bio03.grd"))
  file.create(file.path(good_dir, "bio03.gri"))
  file.create(file.path(good_dir, "bio04.bil"))
  file.create(file.path(good_dir, "bio04.hdr"))
  file.create(file.path(good_dir, "bio12.mxe"))
  sc <- maxent_scenario("good", good_dir, product_ids = "binary_p10")
  expect_setequal(names(sc$layers), c("bio01", "bio02", "bio03", "bio04", "bio12"))
  expect_identical(sc$productIds, list("binary_p10"))

  # Singleton product_ids serializes as JSON array and input_verification = "none" is accepted
  req_none <- maxent_matrix_request(
    "products", sc, maxent_model("sp", "archive"),
    list(maxent_product("mean"), maxent_product("binary_p10", "binary", threshold = "p10")),
    input_verification = "none"
  )
  expect_identical(req_none$inputVerification, "none")
  req_path <- tempfile(fileext = ".json")
  on.exit(unlink(req_path), add = TRUE)
  maxentturbo:::maxent_write_request(req_none, req_path)
  raw_json <- paste(readLines(req_path, warn = FALSE), collapse = "")
  expect_match(raw_json, '"productIds":["binary_p10"]', fixed = TRUE)
  expect_match(raw_json, '"inputVerification":"none"', fixed = TRUE)

  expect_error(maxent_scenario("bad1", good_dir, product_ids = character()), "product_ids")
  expect_error(maxent_scenario("bad2", good_dir, product_ids = c("a", "a")), "product_ids")
  expect_error(maxent_scenario("bad3", good_dir, product_ids = c("a", "")), "product_ids")

  # maxent_train() forwards skip_input_audit = TRUE as skipInputAudit
  captured_train <- NULL
  local_mocked_bindings(
    maxent_request_call = function(command, request, client = NULL, ...) {
      captured_train <<- list(command = command, request = request)
      list(ok = TRUE, result = list(status = "completed", models = list()))
    }
  )
  maxent_train(
    samples = file.path(root, "s.csv"),
    environment = good_dir,
    output_directory = file.path(root, "train-out"),
    skip_input_audit = TRUE
  )
  expect_identical(captured_train$command, "train-archive")
  expect_true(isTRUE(captured_train$request$skipInputAudit))
  expect_error(
    maxent_train(
      samples = file.path(root, "s.csv"),
      environment = good_dir,
      output_directory = file.path(root, "train-out"),
      skip_input_audit = "yes"
    ),
    class = "maxent_error"
  )

  # maxent_model() and as_maxent_models() from training result records
  fake_training <- structure(list(
    status = "completed",
    models = list(
      list(id = "sp1", directory = file.path(root, "m1")),
      list(id = "sp2", directory = file.path(root, "m2"))
    )
  ), class = c("maxent_train_result", "list"))
  m_single <- maxent_model(fake_training$models[[1L]])
  expect_identical(m_single$id, "sp1")
  m_all <- as_maxent_models(fake_training, members = "rep-0")
  expect_length(m_all, 2L)
  expect_identical(m_all[[2L]]$id, "sp2")
  expect_identical(m_all[[2L]]$members, list("rep-0"))
})

test_that("data.frame and sf CSV staging orders columns and validates inputs", {
  root <- tempfile("maxent-csv-")
  dir.create(root, recursive = TRUE)
  on.exit(unlink(root, recursive = TRUE), add = TRUE)

  # Out-of-order columns are reordered to (species, lon, lat, covariates...)
  df <- data.frame(v1 = c(1.5, 2.5), lat = c(10, 20), species = c("sp_a", "sp_b"),
                   lon = c(100, 101), stringsAsFactors = FALSE)
  out_samples <- file.path(root, "samples.csv")
  maxentturbo:::maxent_write_table_csv(df, out_samples, role = "samples")
  read_back <- utils::read.csv(out_samples, stringsAsFactors = FALSE)
  expect_identical(names(read_back), c("species", "lon", "lat", "v1"))
  expect_equal(read_back$v1, c(1.5, 2.5))

  # Background SWD without species column automatically gets species = "background"
  bg <- data.frame(x = c(1, 2), y = c(3, 4), bio1 = c(10, 11))
  out_bg <- file.path(root, "bg.csv")
  maxentturbo:::maxent_write_table_csv(bg, out_bg, role = "environment")
  bg_back <- utils::read.csv(out_bg, stringsAsFactors = FALSE)
  expect_identical(names(bg_back), c("species", "x", "y", "bio1"))
  expect_identical(bg_back$species, c("background", "background"))

  # Invalid numeric NA is rejected
  bad <- data.frame(species = "sp", lon = 1, lat = NA_real_)
  expect_error(maxentturbo:::maxent_write_table_csv(bad, file.path(root, "bad.csv"), "samples"),
               class = "maxent_error")

  if (requireNamespace("sf", quietly = TRUE)) {
    pts <- sf::st_as_sf(
      data.frame(species = c("sp_a", "sp_a"), x = c(10, 11), y = c(20, 21), v1 = c(5, 6)),
      coords = c("x", "y"), crs = 4326
    )
    out_sf <- file.path(root, "sf_samples.csv")
    maxentturbo:::maxent_write_table_csv(pts, out_sf, role = "samples")
    sf_back <- utils::read.csv(out_sf, stringsAsFactors = FALSE)
    expect_identical(names(sf_back), c("species", "longitude", "latitude", "v1"))
    expect_equal(sf_back$longitude, c(10, 11))
  }
})

test_that("raster, artifact table, binary accessors, and print methods work cleanly", {
  result <- structure(list(
    status = "completed",
    outputDirectory = "/tmp/out",
    scenarios = list(list(id = "now"), list(id = "later")),
    timings = list(totalMillis = 1234L),
    artifacts = list(
      list(format = "geotiff", scenarioId = "now", modelId = "one", productId = "mean",
           kind = "continuous", statistic = "mean", threshold = NULL,
           sampleType = "FLOAT32", codec = "DEFLATE", noData = "-9999",
           bytes = 512L, sha256 = strrep("a", 64L), path = "now.tif"),
      list(format = "geotiff", scenarioId = "later", modelId = "one", productId = "mean",
           kind = "continuous", statistic = "mean", threshold = NULL,
           sampleType = "FLOAT32", codec = "DEFLATE", noData = "-9999",
           bytes = 512L, sha256 = strrep("b", 64L), path = "later.tif")
    ),
    binary_products = list()
  ), class = c("maxent_matrix_result", "list"))

  expect_error(maxent_rast(result, "mean"), "Matched 2 rasters")
  expect_error(maxent_rast(result, "other"), "Matched 0 rasters")
  expect_identical(maxent_rasters(result, model_id = "other"), list())
  expect_equal(nrow(maxent_binary_products(result)), 0L)

  tbl <- maxent_artifact_table(result)
  expect_s3_class(tbl, "data.frame")
  expect_equal(nrow(tbl), 2L)
  expect_identical(tbl$scenario_id, c("now", "later"))
  expect_true(all(is.na(tbl$threshold)))
  expect_equal(nrow(maxent_artifact_table(result, scenario_id = "now")), 1L)
  expect_equal(nrow(maxent_artifact_table(result, kind = "binary")), 0L)

  expect_output(print(result), "<maxent_matrix_result>")
  expect_output(print(structure(list(ok = TRUE, diagnostics = list(),
                                     estimatedOutputBytes = 2048),
                                class = c("maxent_preflight", "list"))),
                "<maxent_preflight>")
  expect_output(print(structure(list(kind = "matrix-project", status = "queued",
                                     jobDirectory = "/tmp/job", workerHeapMiB = 512L),
                                class = c("maxent_job", "list"))),
                "<maxent_job>")
  expect_output(print(structure(list(speciesId = "sp", schemaVersion = 2L,
                                     members = list(list(id = "rep-0", variables = list("bio1"))),
                                     thresholds = list()),
                                class = c("maxent_model_info", "list"))),
                "<maxent_model_info>")
})

test_that("terra scenarios reuse single-band files, export in-memory layers, and stack outputs", {
  skip_if_not_installed("terra")
  directory <- tempfile()
  dir.create(directory)
  on.exit(unlink(directory, recursive = TRUE))
  raster <- terra::rast(nrows = 2, ncols = 3, nlyrs = 2, crs = "EPSG:4326")
  raster <- terra::setValues(raster, cbind(1:6, 7:12))
  names(raster) <- c("bio1", "bio2")
  expect_error(maxent_scenario("now", raster), "raster_directory")

  scenario <- maxent_scenario("now", raster, raster_directory = directory)
  expect_named(scenario$layers, c("bio1", "bio2"))
  expect_true(all(file.exists(unlist(scenario$layers))))
  disk <- terra::rast(unname(unlist(scenario$layers)))
  names(disk) <- names(raster)
  expect_equal(terra::values(disk), terra::values(raster))
  expect_identical(maxent_scenario("now", disk)$layers, scenario$layers)

  # Stacking via maxent_rasters(..., stack = TRUE)
  fake_result <- list(
    artifacts = list(
      list(format = "geotiff", scenarioId = "now", modelId = "sp", productId = "p1",
           path = scenario$layers$bio1),
      list(format = "geotiff", scenarioId = "now", modelId = "sp", productId = "p2",
           path = scenario$layers$bio2)
    )
  )
  stacked <- maxent_rasters(fake_result, stack = TRUE)
  expect_s4_class(stacked, "SpatRaster")
  expect_identical(names(stacked), c("now/sp/p1", "now/sp/p2"))
  expect_equal(terra::nlyr(stacked), 2L)
})
