#' Train and archive MaxEnt models
#'
#' Train from an occurrence CSV (or in-memory `data.frame` / `sf` point object)
#' and either an environmental layer directory or a background SWD CSV (or
#' in-memory SWD `data.frame`). When `archive = TRUE` (default), the backend
#' runs `train-archive` and seals fitted model members, thresholds,
#' diagnostics, and training provenance into portable v2 archives.
#'
#' @param samples Path to the occurrence CSV, a `data.frame` with species,
#'   longitude, and latitude (plus optional SWD predictor columns), or an `sf`
#'   point object with a `species` column.
#' @param environment Path to the environmental layer directory or background
#'   SWD CSV, or an in-memory background SWD `data.frame`.
#' @param output_directory Path to the training job directory.
#' @param options Named list of MaxEnt training options, e.g. from
#'   [maxent_options()].
#' @param progress_snapshots Whether to write periodic training snapshots in
#'   the current attempt directory. `NULL` uses the backend default.
#' @param skip_input_audit Optional logical; if `TRUE`, skips full SHA-256
#'   content hashing of training environmental rasters and uses fast metadata
#'   checks instead. `NULL` uses the backend default (`FALSE`).
#' @param client Optional [maxent_client()] configuration.
#' @param request Complete training request as a named list or path to a JSON
#'   file. Supply this in place of the individual training arguments.
#' @param archive Logical; if `TRUE` (default), runs `train-archive` to create
#'   full diagnostic model archives. If `FALSE`, runs legacy `train` to create
#'   minimal v1 model bundles.
#' @return A `maxent_train_result` list. `models[[i]]$directory` is the path to
#'   the corresponding archived model package; pass the result directly to
#'   [as_maxent_models()] for projection.
#' @export
maxent_train <- function(samples = NULL, environment = NULL,
                         output_directory = NULL, options = list(),
                         progress_snapshots = NULL, skip_input_audit = NULL,
                         client = NULL, request = NULL, archive = TRUE) {
  archive <- maxent_check_bool(archive, "archive")
  if (is.null(request) && !is.null(samples) &&
      missing(environment) && missing(output_directory) &&
      missing(options) && missing(progress_snapshots) &&
      missing(skip_input_audit)) {
    request <- samples
    samples <- NULL
  }

  staging_dir <- NULL
  on.exit(if (!is.null(staging_dir)) unlink(staging_dir, recursive = TRUE), add = TRUE)
  stage_csv <- function(data, filename, role) {
    if (is.null(staging_dir)) {
      staging_dir <<- tempfile("maxent-train-input-")
      dir.create(staging_dir, recursive = TRUE, showWarnings = FALSE)
    }
    target <- file.path(staging_dir, filename)
    maxent_write_table_csv(data, target, role = role)
    abs_path(target)
  }

  if (is.null(request)) {
    samples_path <- if (is.data.frame(samples) || inherits(samples, "sf")) {
      stage_csv(samples, "samples.csv", role = "samples")
    } else {
      abs_path(samples)
    }
    env_path <- if (is.data.frame(environment)) {
      stage_csv(environment, "background.csv", role = "environment")
    } else {
      abs_path(environment)
    }
    request <- list(
      samples = samples_path,
      environment = env_path,
      outputDirectory = abs_path(output_directory),
      options = options
    )
    if (!is.null(progress_snapshots)) {
      request$progressSnapshots <- maxent_check_bool(progress_snapshots, "progress_snapshots")
    }
    if (!is.null(skip_input_audit)) {
      request$skipInputAudit <- maxent_check_bool(skip_input_audit, "skip_input_audit")
    }
  } else if (!is.null(samples) || !missing(environment) ||
             !missing(output_directory) || !missing(options) ||
             !missing(progress_snapshots) || !missing(skip_input_audit)) {
    stop_maxent("INVALID_REQUEST", "Supply a training request or individual training arguments")
  }
  if (is.list(request)) {
    request <- maxent_training_paths(request)
  }
  command <- if (archive) "train-archive" else "train"
  result <- maxent_request_call(command, request, client = client)$result
  maxent_train_result(result)
}

maxent_train_result <- function(result) {
  if (is.list(result) && !inherits(result, "maxent_train_result")) {
    class(result) <- c("maxent_train_result", class(result))
  }
  result
}

maxent_write_table_csv <- function(data, path, role = c("samples", "environment")) {
  role <- match.arg(role)
  if (inherits(data, "sf")) {
    if (!requireNamespace("sf", quietly = TRUE)) {
      stop_maxent("INVALID_REQUEST", "Converting an sf object requires the 'sf' package.")
    }
    geom_types <- as.character(sf::st_geometry_type(data))
    if (!length(geom_types) || !all(geom_types == "POINT")) {
      stop_maxent("INVALID_REQUEST", "`samples` sf object must contain only POINT geometries.")
    }
    coords <- sf::st_coordinates(data)
    attrs <- sf::st_drop_geometry(data)
    if (!ncol(attrs)) {
      stop_maxent("INVALID_REQUEST", "`samples` sf object must contain a species column.")
    }
    lower_names <- tolower(names(attrs))
    sp_idx <- which(lower_names == "species")
    if (length(sp_idx) == 1L) {
      species_col <- attrs[[sp_idx]]
      rest <- attrs[-sp_idx]
    } else if (ncol(attrs) == 1L) {
      species_col <- attrs[[1L]]
      rest <- attrs[-1L]
    } else {
      stop_maxent("INVALID_REQUEST", "`samples` sf object must have a 'species' column.")
    }
    df <- data.frame(
      species = as.character(species_col),
      longitude = as.numeric(coords[, 1L]),
      latitude = as.numeric(coords[, 2L]),
      stringsAsFactors = FALSE,
      check.names = FALSE
    )
    if (ncol(rest) > 0L) {
      df <- cbind(df, rest)
    }
  } else if (is.data.frame(data)) {
    df <- as.data.frame(data, stringsAsFactors = FALSE, check.names = FALSE)
  } else {
    stop_maxent("INVALID_REQUEST", paste0("`", role, "` must be a path or data.frame."))
  }

  if (nrow(df) < 1L) {
    stop_maxent("INVALID_REQUEST", paste0("`", role, "` data.frame must have at least one row."))
  }
  nms <- names(df)
  if (is.null(nms) || anyNA(nms) || any(!nzchar(trimws(nms))) || anyDuplicated(nms)) {
    stop_maxent("INVALID_REQUEST", paste0("`", role, "` columns must have unique non-empty names."))
  }
  lower <- tolower(nms)
  sp_idx <- match("species", lower)
  lon_idx <- match(TRUE, lower %in% c("longitude", "lon", "x"))
  lat_idx <- match(TRUE, lower %in% c("latitude", "lat", "y"))

  if (role == "environment" && is.na(sp_idx) && !is.na(lon_idx) && !is.na(lat_idx)) {
    other_idx <- setdiff(seq_len(ncol(df)), c(lon_idx, lat_idx))
    df <- cbind(
      data.frame(species = rep("background", nrow(df)), stringsAsFactors = FALSE),
      df[, c(lon_idx, lat_idx, other_idx), drop = FALSE]
    )
  } else if (!is.na(sp_idx) && !is.na(lon_idx) && !is.na(lat_idx)) {
    other_idx <- setdiff(seq_len(ncol(df)), c(sp_idx, lon_idx, lat_idx))
    df <- df[, c(sp_idx, lon_idx, lat_idx, other_idx), drop = FALSE]
  }

  min_cols <- if (role == "samples") 3L else 4L
  if (ncol(df) < min_cols) {
    stop_maxent("INVALID_REQUEST",
                paste0("`", role, "` requires at least ", min_cols, " columns."))
  }
  df[[1L]] <- as.character(df[[1L]])
  if (anyNA(df[[1L]]) || any(!nzchar(trimws(df[[1L]])))) {
    stop_maxent("INVALID_REQUEST", paste0("`", role, "` species column contains missing or empty values."))
  }
  for (col_idx in c(2L, 3L)) {
    if (!is.numeric(df[[col_idx]]) || any(!is.finite(df[[col_idx]]))) {
      stop_maxent("INVALID_REQUEST",
                  paste0("`", role, "` coordinate column '", names(df)[[col_idx]],
                         "' must contain finite numeric values."))
    }
  }
  if (any(grepl('"', names(df), fixed = TRUE))) {
    stop_maxent("INVALID_REQUEST", paste0("`", role, "` column names cannot contain double quotes."))
  }

  format_cell <- function(col) {
    if (is.numeric(col)) {
      if (any(!is.finite(col))) {
        stop_maxent("INVALID_REQUEST",
                    paste0("`", role, "` numeric columns must not contain NA, NaN, or Inf."))
      }
      format(col, trim = TRUE, scientific = FALSE, digits = 15)
    } else {
      text <- enc2utf8(as.character(col))
      if (anyNA(text)) {
        stop_maxent("INVALID_REQUEST", paste0("`", role, "` contains missing (NA) values."))
      }
      if (any(grepl('["\r\n]', text))) {
        stop_maxent("INVALID_REQUEST",
                    paste0("`", role, "` string values cannot contain quotes or line breaks."))
      }
      needs_quote <- grepl(",", text, fixed = TRUE)
      text[needs_quote] <- paste0('"', text[needs_quote], '"')
      text
    }
  }

  headers <- enc2utf8(names(df))
  needs_q <- grepl(",", headers, fixed = TRUE)
  headers[needs_q] <- paste0('"', headers[needs_q], '"')
  formatted <- lapply(df, format_cell)
  rows <- do.call(paste, c(formatted, list(sep = ",")))
  lines <- c(paste(headers, collapse = ","), rows)
  con <- file(path, open = "wb")
  on.exit(close(con))
  writeBin(charToRaw(paste0(paste(lines, collapse = "\n"), "\n")), con)
  invisible(path)
}

maxent_training_paths <- function(request) {
  for (name in intersect(c("samples", "environment", "outputDirectory"), names(request))) {
    request[[name]] <- abs_path(request[[name]])
  }
  path_options <- c("biasfile", "testsamplesfile", "factorbiasout",
                    "priordistribution", "debiasaverages")
  options <- request[["options"]]
  for (index in which(tolower(names(options)) %in% path_options)) {
    value <- options[[index]]
    if (is.character(value) && length(value) == 1L && !is.na(value) && nzchar(value)) {
      request[["options"]][[index]] <- abs_path(value)
    }
  }
  request
}

#' Import an existing MaxEnt model
#'
#' Seal all replicates for one species from an existing MaxEnt training
#' directory, or import a single legacy weights file.
#'
#' @param source_directory Existing MaxEnt output directory.
#' @param species_id Species name or prefix in the existing MaxEnt files.
#' @param output_directory Path to the destination model package.
#' @param lambdas Path to an individual legacy `.lambdas` file, used in place
#'   of `source_directory` and `species_id`.
#' @param include_diagnostics Whether a directory import should copy
#'   diagnostic reports. `NULL` uses the backend default.
#' @param defaults Named list of prediction defaults.
#' @param metadata Named list of metadata for a single weights-file import.
#' @param client Optional [maxent_client()] configuration.
#' @param request Complete import request as a named list or path to a JSON
#'   file. Supply this in place of the individual import arguments.
#' @return A list containing the new archive's description for a directory
#'   import or the legacy model manifest for a single weights-file import.
#' @export
maxent_model_import <- function(source_directory = NULL, species_id = NULL,
                                output_directory = NULL, lambdas = NULL,
                                include_diagnostics = NULL, defaults = NULL,
                                metadata = NULL, client = NULL, request = NULL) {
  if (is.null(request) && !is.null(source_directory) &&
      missing(species_id) && missing(output_directory) && missing(lambdas) &&
      missing(include_diagnostics) && missing(defaults) && missing(metadata)) {
    request <- source_directory
    source_directory <- NULL
  }
  if (is.null(request)) {
    request <- list(outputDirectory = abs_path(output_directory))
    if (is.null(lambdas)) {
      if (!is.null(metadata)) {
        stop_maxent("INVALID_REQUEST", "Metadata requires a single weights-file import")
      }
      request$sourceDirectory <- abs_path(source_directory)
      request$speciesId <- species_id
      if (!is.null(include_diagnostics)) {
        request$includeDiagnostics <- include_diagnostics
      }
    } else {
      if (!is.null(source_directory) || !is.null(species_id) || !is.null(include_diagnostics)) {
        stop_maxent("INVALID_REQUEST", "Supply a weights file or directory import arguments")
      }
      request$lambdas <- abs_path(lambdas)
      if (!is.null(metadata)) {
        request$metadata <- metadata
      }
    }
    if (!is.null(defaults)) {
      request$defaults <- defaults
    }
  } else if (!is.null(source_directory) || !missing(species_id) ||
             !missing(output_directory) || !missing(lambdas) ||
             !missing(include_diagnostics) || !missing(defaults) ||
             !missing(metadata)) {
    stop_maxent("INVALID_REQUEST", "Supply a model import request or individual import arguments")
  }
  if (is.list(request)) {
    paths <- intersect(c("sourceDirectory", "lambdas", "outputDirectory"), names(request))
    for (name in paths) {
      request[[name]] <- abs_path(request[[name]])
    }
  }
  maxent_request_call("model-import", request, client = client)$result
}

maxent_model_directory <- function(model) {
  if (is.list(model)) {
    model <- if (!is.null(model[["package"]])) model[["package"]] else model[["directory"]]
  }
  abs_path(model)
}

#' Inspect or verify an archived model
#'
#' Inspection checks the manifest and prediction inputs. Verification checks
#' the full archived inventory and reports the diagnostics status.
#'
#' @param model Path to a model package, a [maxent_model()] entry, or a model
#'   record with a `directory` field from [maxent_train()].
#' @param client Optional [maxent_client()] configuration.
#' @return A `maxent_model_info` manifest list from `maxent_model_inspect()` or
#'   a verification result list from `maxent_model_verify()`.
#' @export
maxent_model_inspect <- function(model, client = NULL) {
  result <- maxent_cli("model-inspect", maxent_model_directory(model), client = client)$result
  structure(result, class = c("maxent_model_info", "list"))
}

#' @rdname maxent_model_inspect
#' @export
maxent_model_verify <- function(model, client = NULL) {
  maxent_cli("model-verify", maxent_model_directory(model), client = client)$result
}

#' Read archived model metadata, thresholds, and evaluation results
#'
#' Convenience accessors for inspecting archived model packages:
#' - `maxent_thresholds()` returns all archived thresholds as a data frame.
#' - `maxent_variables()` returns the sorted unique environmental variables
#'   required by the model.
#' - `maxent_members()` returns the member IDs in the model archive.
#' - `maxent_results_table()` reads `diagnostics/maxentResults.csv` from a
#'   model archive into a data frame (AUC, variable contributions, permutation
#'   importance, and thresholds).
#'
#' @param model A model package path, model record as in
#'   [maxent_model_inspect()], or (for `maxent_thresholds()`,
#'   `maxent_variables()`, and `maxent_members()`) an inspected model manifest.
#' @param client Optional [maxent_client()] configuration.
#' @return A data frame from `maxent_thresholds()` and
#'   `maxent_results_table()`, or a character vector from `maxent_variables()`
#'   and `maxent_members()`.
#' @export
maxent_thresholds <- function(model, client = NULL) {
  manifest <- if (is.list(model) && "thresholds" %in% names(model)) {
    model
  } else {
    maxent_model_inspect(model, client = client)
  }
  thresholds <- manifest[["thresholds"]]
  if (!is.list(thresholds)) {
    thresholds <- list()
  }
  text <- function(field) {
    vapply(thresholds, function(row) {
      if (is.null(row[[field]])) NA_character_ else as.character(row[[field]])[1L]
    }, character(1L))
  }
  result <- data.frame(
    rule = text("rule"),
    label = text("label"),
    scope = text("scope"),
    scale = text("scale"),
    member_id = text("memberId"),
    value = vapply(thresholds, function(row) {
      if (is.null(row[["value"]])) NA_real_ else as.numeric(row[["value"]])[1L]
    }, numeric(1L)),
    stringsAsFactors = FALSE
  )
  result$csv <- lapply(thresholds, function(row) row[["csv"]])
  result$native <- lapply(thresholds, function(row) row[["native"]])
  result
}

#' @rdname maxent_thresholds
#' @export
maxent_variables <- function(model, client = NULL) {
  manifest <- if (is.list(model) &&
                  (is.list(model[["members"]]) || is.list(model[["variables"]]))) {
    model
  } else {
    maxent_model_inspect(model, client = client)
  }
  if (is.list(manifest[["members"]])) {
    vars <- unlist(lapply(manifest[["members"]], function(m) unlist(m[["variables"]])),
                   use.names = FALSE)
  } else {
    vars <- unlist(manifest[["variables"]], use.names = FALSE)
  }
  sort(unique(as.character(vars)))
}

#' @rdname maxent_thresholds
#' @export
maxent_members <- function(model, client = NULL) {
  manifest <- if (is.list(model) &&
                  (is.list(model[["members"]]) || !is.null(model[["modelId"]]))) {
    model
  } else {
    maxent_model_inspect(model, client = client)
  }
  if (is.list(manifest[["members"]])) {
    return(vapply(manifest[["members"]], function(m) as.character(m[["id"]])[1L], character(1L)))
  }
  "rep-0"
}

#' @rdname maxent_thresholds
#' @export
maxent_results_table <- function(model) {
  directory <- maxent_model_directory(model)
  csv_path <- file.path(directory, "diagnostics", "maxentResults.csv")
  if (!file.exists(csv_path)) {
    stop_maxent("FILE_NOT_FOUND",
                paste("No diagnostics/maxentResults.csv found in model archive:", directory))
  }
  utils::read.csv(csv_path, stringsAsFactors = FALSE, check.names = FALSE, encoding = "UTF-8")
}

#' Preflight a matrix projection
#'
#' Check model and raster metadata, memory, and disk space before submitting
#' a matrix projection.
#'
#' @param request A [maxent_matrix_request()] object, a named list with the
#'   same fields, or a path to a JSON request.
#' @param client Optional [maxent_client()] configuration.
#' @param strict Whether blocking diagnostics should raise a structured
#'   `maxent_error` instead of returning the report.
#' @return A `maxent_preflight` report list with `ok`, `diagnostics`, and
#'   resource estimates when available.
#' @export
maxent_preflight <- function(request, client = NULL, strict = FALSE) {
  strict <- maxent_check_bool(strict, "strict")
  response <- maxent_request_call("preflight", request, client = client,
                                  allow_failure = !strict)
  if (!isTRUE(response$ok) &&
      (!identical(response$error$code, "PREFLIGHT_FAILED") || is.null(response$result))) {
    maxent_stop_response(response)
  }
  structure(response$result, class = c("maxent_preflight", "list"))
}

#' Plan matrix projection resources
#'
#' @param request A [maxent_matrix_request()] object, a named list with the
#'   same fields, or a path to a JSON request.
#' @param client Optional [maxent_client()] configuration.
#' @return A backend plan list describing the requested grids, layers,
#'   products, output blocks, and memory.
#' @export
maxent_matrix_plan <- function(request, client = NULL) {
  maxent_request_call("matrix-plan", request, client = client)$result
}

#' Prepare shared environmental inputs for legacy projections
#'
#' Audits aligned environmental rasters and writes a reusable SHA-256 manifest
#' and combined validity mask (`inputs.json` and `valid.bits`) via the backend
#' `inputs-prepare` command.
#'
#' @param output_directory Destination directory for the prepared input bundle.
#' @param layers Named character vector or list of raster paths (ASC, MXE, GRD,
#'   or BIL).
#' @param crs Optional CRS identifier string when source headers omit one.
#' @param client Optional [maxent_client()] configuration.
#' @param request Complete `inputs-prepare` request as a named list or JSON
#'   file path. Supply this in place of `output_directory` and `layers`.
#' @return A list describing the prepared input manifest.
#' @export
maxent_inputs_prepare <- function(output_directory = NULL, layers = NULL,
                                  crs = NULL, client = NULL, request = NULL) {
  if (is.null(request) && !is.null(output_directory) && missing(layers) && missing(crs)) {
    request <- output_directory
    output_directory <- NULL
  }
  if (is.null(request)) {
    maxent_layer_names(names(layers), length(layers))
    paths <- lapply(layers, function(p) abs_path(maxent_text(p, "layer path")))
    request <- maxent_fields(
      schemaVersion = 1L,
      outputDirectory = abs_path(maxent_text(output_directory, "output_directory")),
      layers = paths,
      crs = if (!is.null(crs)) maxent_text(crs, "crs")
    )
  } else if (!is.null(output_directory) || !missing(layers) || !missing(crs)) {
    stop_maxent("INVALID_REQUEST", "Supply an inputs-prepare request or individual arguments")
  }
  if (is.list(request)) {
    if (!is.null(request[["outputDirectory"]])) {
      request[["outputDirectory"]] <- abs_path(request[["outputDirectory"]])
    }
    if (is.list(request[["layers"]]) || is.character(request[["layers"]])) {
      request[["layers"]] <- lapply(request[["layers"]], abs_path)
    }
  }
  maxent_request_call("inputs-prepare", request, client = client)$result
}

#' Run a legacy single-model projection or bounded batch job
#'
#' `maxent_project_single()` invokes the backend `project` command (single-model
#' resumable projection producing ASC, MXE, GRD, or BIL outputs).
#' `maxent_batch()` invokes the backend `batch` command (resource-bounded
#' multi-job runner).
#'
#' @param request Request list matching the backend CLI schema or path to a
#'   JSON request file.
#' @param client Optional [maxent_client()] configuration.
#' @return The backend result list.
#' @export
maxent_project_single <- function(request, client = NULL) {
  maxent_request_call("project", request, client = client)$result
}

#' @rdname maxent_project_single
#' @export
maxent_batch <- function(request, client = NULL) {
  maxent_request_call("batch", request, client = client)$result
}

#' Submit a persistent MaxEnt job
#'
#' Start an independent background job. Its directory can be used to reopen
#' the job from another R session.
#'
#' @param request A [maxent_matrix_request()] object, another job request
#'   list, a full submission with `kind` and `request` fields, or a JSON file
#'   containing either form.
#' @param kind Backend job kind for a bare request. Supported kinds are
#'   `"matrix-project"`, `"train-archive"`, `"train"`, `"project"`,
#'   and `"batch"`.
#' @param worker_heap_mib Optional worker JVM heap cap in MiB.
#' @param client Optional [maxent_client()] configuration.
#' @return A `maxent_job` handle with the queued job state and its
#'   `jobDirectory`.
#' @export
maxent_submit <- function(request, kind = "matrix-project", worker_heap_mib = NULL,
                          client = NULL) {
  submission_path <- NULL
  if (is.character(request)) {
    path <- maxent_check_path(request, "request", must_exist = TRUE, directory = FALSE)
    request <- tryCatch(
      jsonlite::read_json(path, simplifyVector = FALSE),
      error = function(error) stop_maxent(
        "INVALID_REQUEST", paste("Could not read the submission request:", conditionMessage(error)),
        command = "submit"
      )
    )
    if (all(c("kind", "request") %in% names(request)) &&
        missing(kind) && is.null(worker_heap_mib)) {
      submission_path <- path
    }
  }
  if (!is.list(request) || is.null(names(request))) {
    stop_maxent("INVALID_REQUEST", "Expected a named submission or job request")
  }
  if (is.null(submission_path)) {
    if (is.null(request[["kind"]]) && is.null(request[["request"]])) {
      request <- list(kind = kind, request = request)
    } else if (!missing(kind)) {
      request[["kind"]] <- kind
    }
    if (!is.null(worker_heap_mib)) {
      request[["workerHeapMiB"]] <- maxent_check_int(worker_heap_mib, "worker_heap_mib",
                                                     min = 32, max = 65536)
    }
    work <- request[["request"]]
    if (is.list(work)) {
      if (identical(request[["kind"]], "train") || identical(request[["kind"]], "train-archive")) {
        work <- maxent_training_paths(work)
      } else if (!is.null(work[["outputDirectory"]])) {
        work[["outputDirectory"]] <- abs_path(work[["outputDirectory"]])
      }
      request[["request"]] <- work
    }
  } else {
    request <- submission_path
  }
  client <- maxent_resolve_client(client)
  result <- maxent_request_call("submit", request, client = client)$result
  structure(result, class = c("maxent_job", "list"), client = client)
}

maxent_job_directory <- function(job) {
  if (is.list(job)) {
    job <- if (!is.null(job[["jobDirectory"]])) job[["jobDirectory"]] else job[["outputDirectory"]]
  }
  abs_path(job)
}

maxent_job_call <- function(command, job, client = NULL, on_progress = NULL) {
  if (is.null(client) && inherits(job, "maxent_job")) {
    client <- attr(job, "client", exact = TRUE)
  }
  maxent_cli(command, maxent_job_directory(job), client = client,
             on_progress = on_progress)$result
}

#' Monitor and manage persistent MaxEnt jobs
#'
#' Query state, request a safe-boundary cancellation, resume from the
#' backend's saved request, verify artifacts, load the verified job result, or
#' ask the backend to clean up a completed job's intermediate files. Resume
#' waits for the job and uses the existing output directory and inputs.
#'
#' @param job A [maxent_submit()] handle, a backend job result with a
#'   `jobDirectory` field, or a path to the job directory.
#' @param client Optional [maxent_client()] configuration. A job handle uses
#'   the client resolved at submission unless another client is supplied.
#' @param on_progress Optional callback receiving each decoded matrix resume
#'   progress event as a list, or `TRUE` to print console progress via
#'   [maxent_progress_reporter()].
#' @param timeout Maximum wait time in seconds. The wait always checks
#'   the job at least once. An infinite timeout waits for a terminal state.
#' @param poll_interval Time between status checks, in seconds.
#' @param on_status Optional callback invoked with each polled status list
#'   during [maxent_wait()].
#' @param verify Logical; for [maxent_result()], whether to verify artifact
#'   checksums via [maxent_artifacts()] before returning the result payload.
#' @return The backend result list for each operation. Matrix resumes and
#'   completed matrix job results return a `maxent_matrix_result`; training
#'   results return a `maxent_train_result`. `maxent_wait()` returns the state
#'   when it is completed, failed, or cancelled, or raises a `maxent_error` with
#'   code `"WAIT_TIMEOUT"` and the last observed job state in `details$job`.
#' @export
maxent_status <- function(job, client = NULL) {
  maxent_job_call("status", job, client = client)
}

#' @rdname maxent_status
#' @export
maxent_cancel <- function(job, client = NULL) {
  maxent_job_call("cancel", job, client = client)
}

#' @rdname maxent_status
#' @export
maxent_resume <- function(job, client = NULL, on_progress = NULL) {
  result <- maxent_job_call("resume", job, client = client, on_progress = on_progress)
  maxent_wrap_job_result(result)
}

#' @rdname maxent_status
#' @export
maxent_artifacts <- function(job, client = NULL) {
  maxent_job_call("artifacts", job, client = client)
}

#' @rdname maxent_status
#' @export
maxent_cleanup <- function(job, client = NULL) {
  maxent_job_call("cleanup", job, client = client)
}

#' @rdname maxent_status
#' @export
maxent_result <- function(job, client = NULL, verify = TRUE) {
  verify <- maxent_check_bool(verify, "verify")
  state <- maxent_status(job, client = client)
  if (!identical(state[["status"]], "completed")) {
    stop_maxent("JOB_NOT_COMPLETED",
                paste0("Job is not completed (current status: ", state[["status"]], ")."),
                details = list(job = state), command = "status")
  }
  if (verify) {
    maxent_artifacts(job, client = client)
  }
  result_file <- state[["resultFile"]]
  if (is.null(result_file) || !nzchar(result_file)) {
    result_file <- file.path(maxent_job_directory(job), "result.json")
  }
  if (!file.exists(result_file)) {
    stop_maxent("INVALID_RESPONSE",
                paste("Completed job is missing result.json:", result_file),
                details = list(job = state), command = "status")
  }
  payload <- jsonlite::read_json(result_file, simplifyVector = FALSE)
  maxent_wrap_job_result(payload)
}

maxent_wrap_job_result <- function(result) {
  if (!is.list(result)) {
    return(result)
  }
  kind <- result[["kind"]]
  if (identical(kind, "matrix-project")) {
    return(maxent_projection_result(result))
  }
  if (identical(kind, "train") || identical(kind, "train-archive")) {
    return(maxent_train_result(result))
  }
  result
}

#' @rdname maxent_status
#' @export
maxent_wait <- function(job, timeout = Inf, poll_interval = 0.5, client = NULL,
                        on_status = NULL) {
  if (!is.numeric(timeout) || length(timeout) != 1L || is.na(timeout) || timeout < 0) {
    stop_maxent("INVALID_REQUEST", "timeout must be a nonnegative number of seconds")
  }
  if (!is.numeric(poll_interval) || length(poll_interval) != 1L ||
      !is.finite(poll_interval) || poll_interval <= 0) {
    stop_maxent("INVALID_REQUEST", "poll_interval must be a positive finite number of seconds")
  }
  if (!is.null(on_status) && !is.function(on_status)) {
    stop_maxent("INVALID_REQUEST", "on_status must be a function or NULL")
  }

  terminal <- c("completed", "failed", "cancelled")
  started <- proc.time()[["elapsed"]]
  repeat {
    state <- maxent_status(job, client = client)
    status <- state[["status"]]
    if (length(status) != 1L || !(status %in% c("queued", "running", terminal))) {
      stop_maxent("INVALID_RESPONSE", "The backend returned an unknown job status",
                  details = list(job = state), command = "status")
    }
    if (!is.null(on_status)) {
      on_status(state)
    }
    if (status %in% terminal) {
      return(state)
    }
    remaining <- timeout - (proc.time()[["elapsed"]] - started)
    if (remaining <= 0) {
      stop_maxent("WAIT_TIMEOUT", "The job did not reach a terminal state before the wait timed out",
                  details = list(job = state), command = "status")
    }
    Sys.sleep(min(poll_interval, remaining))
  }
}
