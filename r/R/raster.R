#' Export SpatRaster layers for matrix projection
#'
#' Writes one single-band Float32 GeoTIFF per layer. Keep the returned files
#' available for the entire job, including any later resume.
#'
#' @param raster A terra SpatRaster with unique model variable names.
#' @param directory Directory for the persistent output. A new subdirectory is
#'   created for each export.
#' @return A named character vector of absolute GeoTIFF paths.
#' @export
maxent_export_layers <- function(raster, directory) {
  maxent_require_terra()
  if (!inherits(raster, "SpatRaster")) stop("raster must be a SpatRaster", call. = FALSE)
  layer_names <- names(raster)
  n <- terra::nlyr(raster)
  maxent_layer_names(layer_names, n)
  directory <- abs_path(maxent_text(directory, "directory"))
  if (!dir.exists(directory) && !dir.create(directory, recursive = TRUE, showWarnings = FALSE)) {
    stop("Cannot create raster directory: ", directory, call. = FALSE)
  }
  export_dir <- tempfile("maxent-layers-", tmpdir = directory)
  if (!dir.create(export_dir, showWarnings = FALSE)) {
    stop("Cannot create raster export: ", export_dir, call. = FALSE)
  }
  complete <- FALSE
  on.exit(if (!complete) unlink(export_dir, recursive = TRUE))
  paths <- file.path(export_dir, sprintf("layer-%04d.tif", seq_len(n)))
  for (i in seq_len(n)) {
    terra::writeRaster(raster[[i]], paths[[i]], datatype = "FLT4S",
                       gdal = "COMPRESS=DEFLATE")
  }
  complete <- TRUE
  stats::setNames(paths, layer_names)
}

maxent_require_terra <- function() {
  if (!requireNamespace("terra", quietly = TRUE)) {
    stop("This operation requires the 'terra' package", call. = FALSE)
  }
}

maxent_layer_names <- function(layer_names, n) {
  if (!n || is.null(layer_names) || anyNA(layer_names) ||
      any(!nzchar(trimws(layer_names))) || anyDuplicated(layer_names)) {
    stop("layers must have unique, nonempty variable names", call. = FALSE)
  }
}

maxent_raster_sources <- function(raster) {
  maxent_require_terra()
  n <- terra::nlyr(raster)
  layer_names <- names(raster)
  maxent_layer_names(layer_names, n)
  paths <- vapply(seq_len(n), function(i) {
    layer <- raster[[i]]
    path <- terra::sources(layer)
    message <- paste0("Layer '", layer_names[[i]],
                      "' requires a single-band GeoTIFF or raster_directory for export")
    if (terra::inMemory(layer) || length(path) != 1L || !file.exists(path) ||
        !grepl("\\.(tif|tiff)$", path, ignore.case = TRUE)) {
      stop(message, call. = FALSE)
    }
    original <- terra::rast(path)
    if (terra::nlyr(original) != 1L ||
        !isTRUE(terra::compareGeom(layer, original, stopOnError = FALSE)) ||
        !identical(terra::NAflag(layer), terra::NAflag(original)) ||
        !isTRUE(all(terra::scoff(layer) == c(1, 0)))) {
      stop(message, call. = FALSE)
    }
    abs_path(path)
  }, character(1))
  stats::setNames(paths, layer_names)
}

#' Run matrix projection and obtain its GeoTIFF products
#'
#' @param request A [maxent_matrix_request()] list, a list using the native CLI
#'   schema, or a path to a JSON request file.
#' @param client Optional [maxent_client()] instance.
#' @param on_progress Optional function called with each decoded NDJSON progress
#'   event as it arrives, or `TRUE` to print console progress via
#'   [maxent_progress_reporter()]. The call waits for the final result.
#' @return The backend projection result, a list of class `maxent_matrix_result`.
#' @export
maxent_project <- function(request, client = NULL, on_progress = NULL) {
  envelope <- maxent_request_call("matrix-project", request, client = client,
                                  on_progress = on_progress)
  maxent_projection_result(envelope$result)
}

maxent_projection_result <- function(result) {
  if (is.list(result) && !inherits(result, "maxent_matrix_result")) {
    class(result) <- c("maxent_matrix_result", class(result))
  }
  result
}

maxent_resolve_result <- function(result, client = NULL) {
  if (inherits(result, "maxent_job") ||
      (is.character(result) && length(result) == 1L && !is.na(result) && nzchar(result))) {
    return(maxent_result(result, client = client, verify = FALSE))
  }
  result
}

#' Open GeoTIFF products from a matrix projection
#'
#' @param result A result from [maxent_project()], [maxent_resume()],
#'   [maxent_result()], or [maxent_artifacts()], or a completed `maxent_job`
#'   handle or job directory path.
#' @param product_id,model_id,scenario_id Optional case-sensitive artifact
#'   identifiers for selecting rasters.
#' @param kind Optional product kind filter (`"continuous"`, `"binary"`, or
#'   `"clamping"`).
#' @param stack Logical; for `maxent_rasters()`, if `TRUE`, stacks all matched
#'   rasters into a single multi-layer `terra::SpatRaster` (requires identical
#'   grid geometry).
#' @param client Optional [maxent_client()] used when `result` is a job handle
#'   or directory path.
#' @return `maxent_rast()` returns one terra SpatRaster, and requires the supplied
#'   identifiers to select exactly one artifact. `maxent_rasters()` returns a
#'   list of SpatRaster objects keyed by scenario/model/product (or a stacked
#'   multi-layer SpatRaster when `stack = TRUE`).
#' @export
maxent_rast <- function(result, product_id = NULL, model_id = NULL, scenario_id = NULL,
                        kind = NULL, client = NULL) {
  result <- maxent_resolve_result(result, client = client)
  artifacts <- maxent_select_rasters(result, product_id, model_id, scenario_id, kind)
  if (length(artifacts) != 1L) {
    stop("Select exactly one raster with product_id, model_id and/or scenario_id. Matched ",
         length(artifacts), " rasters.", call. = FALSE)
  }
  maxent_require_terra()
  terra::rast(artifacts[[1L]]$path)
}

#' @rdname maxent_rast
#' @export
maxent_rasters <- function(result, product_id = NULL, model_id = NULL, scenario_id = NULL,
                           kind = NULL, stack = FALSE, client = NULL) {
  stack <- maxent_check_bool(stack, "stack")
  result <- maxent_resolve_result(result, client = client)
  artifacts <- maxent_select_rasters(result, product_id, model_id, scenario_id, kind)
  if (!length(artifacts)) return(list())
  maxent_require_terra()
  keys <- vapply(artifacts, function(item) {
    paste(item$scenarioId, item$modelId, item$productId, sep = "/")
  }, character(1))
  rasters <- stats::setNames(lapply(artifacts, function(item) terra::rast(item$path)), keys)
  if (!stack) {
    return(rasters)
  }
  stacked <- tryCatch(
    do.call(c, unname(rasters)),
    error = function(error) {
      stop("Cannot stack selected rasters (filter to one scenario if grids differ): ",
           conditionMessage(error), call. = FALSE)
    }
  )
  names(stacked) <- keys
  stacked
}

maxent_select_rasters <- function(result, product_id, model_id, scenario_id, kind = NULL) {
  if (!is.list(result) || !is.list(result[["artifacts"]])) {
    stop("result must contain matrix projection artifacts", call. = FALSE)
  }
  if (!is.null(kind)) {
    kind <- match.arg(kind, c("continuous", "binary", "clamping"))
  }
  matches <- maxent_fields(productId = product_id, modelId = model_id,
                           scenarioId = scenario_id, kind = kind)
  matches <- lapply(matches, maxent_text, name = "artifact identifier")
  Filter(function(item) {
    identical(item[["format"]], "geotiff") &&
      all(vapply(names(matches), function(field) identical(matches[[field]], item[[field]]),
                 logical(1)))
  }, result[["artifacts"]])
}

#' Tabulate matrix projection artifacts and binary products
#'
#' `maxent_artifact_table()` returns a tidy data frame of GeoTIFF projection
#' artifacts. `maxent_binary_products()` returns a data frame summarizing each
#' binary product's applied threshold rule, value, scale, and suitable-cell
#' count.
#'
#' @param result A result from [maxent_project()], [maxent_resume()],
#'   [maxent_result()], or (for `maxent_artifact_table()`) [maxent_artifacts()],
#'   or a completed `maxent_job` handle or job directory path.
#' @param product_id,model_id,scenario_id,kind Optional filters for
#'   `maxent_artifact_table()`.
#' @param client Optional [maxent_client()] used when `result` is a job handle
#'   or directory path.
#' @return A `data.frame` with one row per matching artifact or binary product.
#' @export
maxent_binary_products <- function(result, client = NULL) {
  result <- maxent_resolve_result(result, client = client)
  items <- if (is.list(result)) result[["binary_products"]]
  if (!is.list(items)) stop("result must contain binary_products", call. = FALSE)
  char_col <- function(field) {
    vapply(items, function(item) {
      if (is.null(item[[field]])) NA_character_ else as.character(item[[field]])[1L]
    }, character(1L))
  }
  num_col <- function(field) {
    vapply(items, function(item) {
      if (is.null(item[[field]])) NA_real_ else as.numeric(item[[field]])[1L]
    }, numeric(1L))
  }
  data.frame(
    scenario = char_col("scenario"),
    species = char_col("species"),
    productId = char_col("productId"),
    path = char_col("path"),
    threshold_rule = char_col("threshold_rule"),
    threshold_value = num_col("threshold_value"),
    threshold_scale = char_col("threshold_scale"),
    suitable_cells = num_col("suitable_cells"),
    stringsAsFactors = FALSE
  )
}

#' @rdname maxent_binary_products
#' @export
maxent_artifact_table <- function(result, product_id = NULL, model_id = NULL,
                                  scenario_id = NULL, kind = NULL, client = NULL) {
  result <- maxent_resolve_result(result, client = client)
  items <- maxent_select_rasters(result, product_id, model_id, scenario_id, kind)
  char_col <- function(field) {
    vapply(items, function(item) {
      if (is.null(item[[field]])) NA_character_ else as.character(item[[field]])[1L]
    }, character(1L))
  }
  num_col <- function(field) {
    vapply(items, function(item) {
      if (is.null(item[[field]])) NA_real_ else as.numeric(item[[field]])[1L]
    }, numeric(1L))
  }
  data.frame(
    scenario_id = char_col("scenarioId"),
    model_id = char_col("modelId"),
    product_id = char_col("productId"),
    kind = char_col("kind"),
    statistic = char_col("statistic"),
    threshold = num_col("threshold"),
    sample_type = char_col("sampleType"),
    codec = char_col("codec"),
    no_data = char_col("noData"),
    bytes = num_col("bytes"),
    sha256 = char_col("sha256"),
    path = char_col("path"),
    stringsAsFactors = FALSE
  )
}
