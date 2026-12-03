#' Build validated MaxEnt Turbo training options
#'
#' Convenience helper for constructing the `options` list passed to
#' [maxent_train()]. Omitted (`NULL`) options use the MaxEnt Turbo backend's
#' defaults.
#'
#' @param autofeature Logical; automatically select feature classes by sample
#'   size.
#' @param linear,quadratic,product,threshold,hinge Logical flags enabling each
#'   feature class when `autofeature = FALSE`.
#' @param l2lqthreshold,hingethreshold,lq2lqptthreshold Nonnegative integer
#'   sample-size thresholds used in auto-feature mode.
#' @param betamultiplier Nonnegative numeric regularization multiplier.
#' @param maximumiterations Positive integer maximum optimization iterations.
#' @param convergencethreshold Nonnegative numeric convergence threshold.
#' @param defaultprevalence Numeric value strictly between 0 and 1.
#' @param beta_lqp,beta_categorical,beta_threshold,beta_hinge Numeric
#'   per-feature-class regularization coefficients (negative values enable
#'   automatic estimation).
#' @param setfeaturebeta Character vector of `"feature:number"` overrides.
#' @param replicates Integer replicate count (`1..10000`).
#' @param replicatetype One of `"Crossvalidate"`, `"Bootstrap"`, or
#'   `"Subsample"` (case-insensitive).
#' @param randomtestpoints Integer percentage (`0..99`) of presence samples
#'   held out for testing.
#' @param randomseed Logical; if `TRUE`, uses a variable time-based seed.
#' @param randomseedvalue Nonnegative integer fixed random seed (used when
#'   `randomseed = FALSE`).
#' @param maximumbackground Positive integer maximum background points.
#' @param nodata Integer NoData sentinel for SWD tables.
#' @param removeduplicates,allowpartialdata,addsamplestobackground,addallsamplestobackground
#'   Logical presence/background handling options.
#' @param biasfile,testsamplesfile Optional paths to bias raster or test
#'   samples CSV.
#' @param outputformat One of `"cloglog"`, `"logistic"`, `"raw"`, or
#'   `"cumulative"`.
#' @param doclamp,extrapolate,fadebyclamping Logical projection defaults stored
#'   with the trained model archive.
#' @param pictures,responsecurves,jackknife,writebackgroundpredictions Logical
#'   diagnostic output toggles.
#' @param threads Positive integer thread count (`1..10000`).
#' @param togglelayertype,togglespeciesselected,togglelayerselected Character
#'   vectors passed to MaxEnt toggle flags.
#' @param prefixes Logical; whether toggle strings match by prefix.
#' @param verbose Logical; enable verbose engine logging.
#' @param ... Additional named MaxEnt training options.
#' @return A named list suitable for the `options` argument of [maxent_train()].
#' @export
maxent_options <- function(autofeature = NULL,
                           linear = NULL,
                           quadratic = NULL,
                           product = NULL,
                           threshold = NULL,
                           hinge = NULL,
                           l2lqthreshold = NULL,
                           hingethreshold = NULL,
                           lq2lqptthreshold = NULL,
                           betamultiplier = NULL,
                           maximumiterations = NULL,
                           convergencethreshold = NULL,
                           defaultprevalence = NULL,
                           beta_lqp = NULL,
                           beta_categorical = NULL,
                           beta_threshold = NULL,
                           beta_hinge = NULL,
                           setfeaturebeta = NULL,
                           replicates = NULL,
                           replicatetype = NULL,
                           randomtestpoints = NULL,
                           randomseed = NULL,
                           randomseedvalue = NULL,
                           maximumbackground = NULL,
                           nodata = NULL,
                           removeduplicates = NULL,
                           allowpartialdata = NULL,
                           addsamplestobackground = NULL,
                           addallsamplestobackground = NULL,
                           biasfile = NULL,
                           testsamplesfile = NULL,
                           outputformat = NULL,
                           doclamp = NULL,
                           extrapolate = NULL,
                           fadebyclamping = NULL,
                           pictures = NULL,
                           responsecurves = NULL,
                           jackknife = NULL,
                           writebackgroundpredictions = NULL,
                           threads = NULL,
                           togglelayertype = NULL,
                           togglespeciesselected = NULL,
                           togglelayerselected = NULL,
                           prefixes = NULL,
                           verbose = NULL,
                           ...) {
  reserved <- c(
    "samplesfile", "environmentallayers", "outputdirectory", "projectionlayers",
    "outputgrids", "visible", "autorun", "askoverwrite", "logfile",
    "printversion", "skipifexists", "cache", "appendtoresultsfile"
  )
  opt_bool <- function(val, name) if (!is.null(val)) maxent_check_bool(val, name)
  opt_int <- function(val, name, min = -2147483647, max = 2147483647) {
    if (!is.null(val)) maxent_check_int(val, name, min = min, max = max)
  }
  opt_num <- function(val, name, min = -Inf, max = Inf, strict_min = FALSE, strict_max = FALSE) {
    if (is.null(val)) return(NULL)
    if (!is.numeric(val) || length(val) != 1L || !is.finite(val)) {
      stop_maxent("INVALID_REQUEST", paste0("`", name, "` must be a finite number."))
    }
    if ((strict_min && val <= min) || (!strict_min && val < min) ||
        (strict_max && val >= max) || (!strict_max && val > max)) {
      stop_maxent("INVALID_REQUEST", paste0("`", name, "` is out of range."))
    }
    as.numeric(val)
  }
  opt_char_vec <- function(val, name) {
    if (is.null(val)) return(NULL)
    if (!is.character(val) || !length(val) || anyNA(val) || any(!nzchar(trimws(val)))) {
      stop_maxent("INVALID_REQUEST", paste0("`", name, "` must be a nonempty character vector."))
    }
    unname(val)
  }

  if (!is.null(replicatetype)) {
    raw_type <- tolower(maxent_text(replicatetype, "replicatetype"))
    allowed_types <- c(crossvalidate = "Crossvalidate", bootstrap = "Bootstrap",
                       subsample = "Subsample")
    if (!(raw_type %in% names(allowed_types))) {
      stop_maxent("INVALID_REQUEST",
                  "`replicatetype` must be one of 'Crossvalidate', 'Bootstrap', or 'Subsample'.")
    }
    replicatetype <- unname(allowed_types[[raw_type]])
  }
  if (!is.null(outputformat)) {
    outputformat <- match.arg(tolower(maxent_text(outputformat, "outputformat")),
                              c("cloglog", "logistic", "raw", "cumulative"))
  }

  opts <- maxent_fields(
    autofeature = opt_bool(autofeature, "autofeature"),
    linear = opt_bool(linear, "linear"),
    quadratic = opt_bool(quadratic, "quadratic"),
    product = opt_bool(product, "product"),
    threshold = opt_bool(threshold, "threshold"),
    hinge = opt_bool(hinge, "hinge"),
    l2lqthreshold = opt_int(l2lqthreshold, "l2lqthreshold", min = 0),
    hingethreshold = opt_int(hingethreshold, "hingethreshold", min = 0),
    lq2lqptthreshold = opt_int(lq2lqptthreshold, "lq2lqptthreshold", min = 0),
    betamultiplier = opt_num(betamultiplier, "betamultiplier", min = 0),
    maximumiterations = opt_int(maximumiterations, "maximumiterations", min = 1),
    convergencethreshold = opt_num(convergencethreshold, "convergencethreshold", min = 0),
    defaultprevalence = opt_num(defaultprevalence, "defaultprevalence",
                                min = 0, max = 1, strict_min = TRUE, strict_max = TRUE),
    beta_lqp = opt_num(beta_lqp, "beta_lqp"),
    beta_categorical = opt_num(beta_categorical, "beta_categorical"),
    beta_threshold = opt_num(beta_threshold, "beta_threshold"),
    beta_hinge = opt_num(beta_hinge, "beta_hinge"),
    setfeaturebeta = opt_char_vec(setfeaturebeta, "setfeaturebeta"),
    replicates = opt_int(replicates, "replicates", min = 1, max = 10000),
    replicatetype = replicatetype,
    randomtestpoints = opt_int(randomtestpoints, "randomtestpoints", min = 0, max = 99),
    randomseed = opt_bool(randomseed, "randomseed"),
    randomseedvalue = opt_int(randomseedvalue, "randomseedvalue", min = 0),
    maximumbackground = opt_int(maximumbackground, "maximumbackground", min = 1),
    nodata = opt_int(nodata, "nodata"),
    removeduplicates = opt_bool(removeduplicates, "removeduplicates"),
    allowpartialdata = opt_bool(allowpartialdata, "allowpartialdata"),
    addsamplestobackground = opt_bool(addsamplestobackground, "addsamplestobackground"),
    addallsamplestobackground = opt_bool(addallsamplestobackground, "addallsamplestobackground"),
    biasfile = maxent_optional_path(biasfile, "biasfile"),
    testsamplesfile = maxent_optional_path(testsamplesfile, "testsamplesfile"),
    outputformat = outputformat,
    doclamp = opt_bool(doclamp, "doclamp"),
    extrapolate = opt_bool(extrapolate, "extrapolate"),
    fadebyclamping = opt_bool(fadebyclamping, "fadebyclamping"),
    pictures = opt_bool(pictures, "pictures"),
    responsecurves = opt_bool(responsecurves, "responsecurves"),
    jackknife = opt_bool(jackknife, "jackknife"),
    writebackgroundpredictions = opt_bool(writebackgroundpredictions, "writebackgroundpredictions"),
    threads = opt_int(threads, "threads", min = 1, max = 10000),
    togglelayertype = opt_char_vec(togglelayertype, "togglelayertype"),
    togglespeciesselected = opt_char_vec(togglespeciesselected, "togglespeciesselected"),
    togglelayerselected = opt_char_vec(togglelayerselected, "togglelayerselected"),
    prefixes = opt_bool(prefixes, "prefixes"),
    verbose = opt_bool(verbose, "verbose")
  )

  extra <- list(...)
  if (length(extra) > 0L) {
    extra <- maxent_json_object(extra, "...")
    extra <- extra[!vapply(extra, is.null, logical(1L))]
    if (length(extra) > 0L) {
      lower_extra <- tolower(names(extra))
      if (anyDuplicated(lower_extra)) {
        stop_maxent("INVALID_REQUEST", "Duplicate training options in `...`.")
      }
      overlap <- intersect(lower_extra, tolower(names(opts)))
      if (length(overlap) > 0L) {
        stop_maxent("INVALID_REQUEST",
                    paste("Duplicate training option(s):", paste(overlap, collapse = ", ")))
      }
      blocked <- intersect(lower_extra, reserved)
      if (length(blocked) > 0L) {
        stop_maxent("INVALID_REQUEST",
                    paste("Reserved training option(s) managed by the backend:",
                          paste(blocked, collapse = ", ")))
      }
      opts <- c(opts, extra)
    }
  }
  maxent_assert_finite(opts, "options")
  structure(opts, names = if (length(opts)) names(opts) else character())
}

#' Construct a matrix projection scenario
#'
#' @param id Scenario identifier.
#' @param layers Named character vector or list of GeoTIFF, ASC, GRD, BIL, or
#'   MXE paths, a directory containing those files (names come from file stems),
#'   or a terra SpatRaster with model variable names as layer names.
#' @param prior Optional path to a prior raster.
#' @param epsg Optional EPSG code (`1024..32766`).
#' @param projected_crs Whether the scenario uses a projected coordinate system.
#' @param legacy_path Optional legacy output subpath, in period/scenario/model
#'   form.
#' @param raster_directory Optional directory for exporting SpatRaster layers.
#'   Without it, each layer must already refer to an unmodified single-band
#'   GeoTIFF. Exported layers are persistent inputs and must be kept for resume.
#' @param product_ids Optional character vector of product IDs from the
#'   request's top-level `products` list to emit for this scenario only (for
#'   example, binary-only outputs for future scenarios). Omitting (`NULL`)
#'   inherits all top-level products.
#' @return A scenario specification for [maxent_matrix_request()].
#' @export
maxent_scenario <- function(id, layers, prior = NULL, epsg = NULL,
                            projected_crs = NULL, legacy_path = NULL,
                            raster_directory = NULL, product_ids = NULL) {
  if (inherits(layers, "SpatRaster")) {
    layers <- if (is.null(raster_directory)) {
      maxent_raster_sources(layers)
    } else {
      maxent_export_layers(layers, raster_directory)
    }
  } else if (is.character(layers) && length(layers) == 1L && !is.na(layers) &&
             is.null(names(layers))) {
    if (!dir.exists(layers)) {
      stop("Layer directory does not exist (or pass a named vector of raster paths): ",
           layers, call. = FALSE)
    }
    files <- list.files(layers, pattern = "\\.(tif|tiff|mxe|asc|grd|bil)$",
                        full.names = TRUE, ignore.case = TRUE)
    files <- files[!dir.exists(files)]
    if (!length(files)) {
      stop("Layer directory contains no supported raster files (GeoTIFF, ASC, GRD, BIL, or MXE): ",
           layers, call. = FALSE)
    }
    stems <- tools::file_path_sans_ext(basename(files))
    if (anyDuplicated(stems)) {
      dups <- unique(stems[duplicated(stems)])
      stop("Duplicate variable name(s) in layer directory: ",
           paste(dups, collapse = ", "), call. = FALSE)
    }
    layers <- stats::setNames(files, stems)
  }
  maxent_layer_names(names(layers), length(layers))
  paths <- lapply(layers, function(path) abs_path(maxent_text(path, "layer path")))
  if (!is.null(epsg)) epsg <- maxent_check_int(epsg, "epsg", min = 1024, max = 32766)
  if (!is.null(projected_crs)) projected_crs <- maxent_check_bool(projected_crs, "projected_crs")
  if (!is.null(legacy_path)) legacy_path <- maxent_text(legacy_path, "legacy_path")
  if (!is.null(product_ids)) {
    if (!is.character(product_ids) || !length(product_ids) || anyNA(product_ids) ||
        any(!nzchar(trimws(product_ids))) || anyDuplicated(product_ids)) {
      stop("product_ids must be a nonempty character vector of unique product IDs", call. = FALSE)
    }
    product_ids <- as.list(unname(product_ids))
  }
  maxent_fields(id = maxent_text(id, "id"), layers = paths,
                prior = maxent_optional_path(prior, "prior"),
                epsg = epsg, projectedCrs = projected_crs, legacyPath = legacy_path,
                productIds = product_ids)
}

#' Construct a matrix model specification
#'
#' @param id Model identifier used in output names, or a model record from
#'   [maxent_train()] when `package` is omitted.
#' @param package Directory containing an archived model, or a model record
#'   with a `directory` field from [maxent_train()].
#' @param members Optional character vector of selected member IDs.
#' @param prediction_options Optional named list of backend prediction options.
#' @param reducer Optional backend reducer identifier.
#' @return A model specification for [maxent_matrix_request()].
#' @export
maxent_model <- function(id, package = NULL, members = NULL, prediction_options = NULL,
                         reducer = NULL) {
  if (is.null(package) && is.list(id)) {
    package <- id
    id <- if (!is.null(package[["id"]])) package[["id"]] else package[["speciesId"]]
  }
  if (is.list(package)) {
    package <- if (!is.null(package[["directory"]])) {
      package[["directory"]]
    } else if (!is.null(package[["package"]])) {
      package[["package"]]
    } else {
      stop("Model record must contain a `directory` or `package` field", call. = FALSE)
    }
  }
  if (!is.null(members) &&
      (!is.character(members) || !length(members) || anyNA(members) ||
       any(!nzchar(members)) || anyDuplicated(members))) {
    stop("members must contain unique, nonempty member IDs", call. = FALSE)
  }
  maxent_fields(id = maxent_text(id, "id"),
                package = abs_path(maxent_text(package, "package")),
                members = if (!is.null(members)) as.list(unname(members)),
                predictionOptions = prediction_options, reducer = reducer)
}

#' Convert trained models into matrix model specifications
#'
#' Builds a list of [maxent_model()] entries from a [maxent_train()] result
#' or a list of archived model records.
#'
#' @param training A [maxent_train()] result or a list of model records each
#'   containing `id` and `directory`.
#' @param members Optional character vector of selected member IDs applied to
#'   each model.
#' @param prediction_options Optional named list of prediction options applied
#'   to each model.
#' @param reducer Optional backend reducer identifier.
#' @return A list of [maxent_model()] specifications for
#'   [maxent_matrix_request()].
#' @export
as_maxent_models <- function(training, members = NULL, prediction_options = NULL,
                             reducer = NULL) {
  records <- if (is.list(training) && is.list(training[["models"]])) {
    training[["models"]]
  } else {
    training
  }
  if (!is.list(records) || !length(records)) {
    stop("training must contain at least one trained model record", call. = FALSE)
  }
  lapply(unname(records), function(record) {
    maxent_model(record, members = members, prediction_options = prediction_options,
                 reducer = reducer)
  })
}

#' Construct a matrix product specification
#'
#' @param id Product identifier used in output names.
#' @param kind One of `"continuous"`, `"binary"`, or `"clamping"`.
#' @param statistic One of `"mean"`, `"std"`, or `"member"`. The engine
#'   defaults to `"member"` when a member is given and `"mean"` otherwise.
#' @param member Optional member ID for a member product.
#' @param threshold For binary products, a rule name such as `"p10"`, a
#'   nonnegative numeric cutoff, or a named list with `value` or `rule` and
#'   optional backend fields `scale` and `scope`.
#' @param codec Optional GeoTIFF compression codec, one of `"deflate"`,
#'   `"lzw"`, or `"none"`.
#' @param level Optional Deflate compression level from 0 to 9.
#' @param predictor Optional GeoTIFF predictor from 1 to 3.
#' @param no_data Optional NoData value for native continuous or clamping output.
#' @param force_big_tiff Whether to force BigTIFF output.
#' @return A product specification for [maxent_matrix_request()].
#' @export
maxent_product <- function(id, kind = c("continuous", "binary", "clamping"),
                           statistic = NULL, member = NULL, threshold = NULL,
                           codec = NULL, level = NULL, predictor = NULL,
                           no_data = NULL, force_big_tiff = NULL) {
  kind <- match.arg(kind)
  if (!is.null(statistic)) statistic <- match.arg(statistic, c("mean", "std", "member"))
  if (!is.null(codec)) codec <- match.arg(codec, c("deflate", "lzw", "none"))
  if (!is.null(member)) member <- maxent_text(member, "member")
  if (!is.null(level)) level <- maxent_check_int(level, "level", min = 0, max = 9)
  if (!is.null(predictor)) predictor <- maxent_check_int(predictor, "predictor", min = 1, max = 3)
  if (!is.null(force_big_tiff)) force_big_tiff <- maxent_check_bool(force_big_tiff, "force_big_tiff")
  if (!is.null(no_data)) {
    if (!is.numeric(no_data) || length(no_data) != 1L || !is.finite(no_data)) {
      stop("no_data must be a single finite number", call. = FALSE)
    }
    no_data <- as.numeric(no_data)
  }
  if (kind == "binary" && is.null(threshold)) stop("binary products require a threshold", call. = FALSE)
  if (kind != "binary" && !is.null(threshold)) stop("threshold requires a binary product", call. = FALSE)
  if (kind == "binary" && is.numeric(threshold)) {
    if (length(threshold) != 1L || !is.finite(threshold) || threshold < 0) {
      stop("numeric threshold must be a single finite nonnegative number", call. = FALSE)
    }
    threshold <- as.numeric(threshold)
  }
  if ((identical(statistic, "member") && is.null(member)) ||
      (!is.null(statistic) && statistic != "member" && !is.null(member))) {
    stop("statistic = 'member' requires a member ID and vice versa", call. = FALSE)
  }
  maxent_fields(id = maxent_text(id, "id"), kind = kind, statistic = statistic,
                member = member, threshold = threshold, codec = codec, level = level,
                predictor = predictor, noData = no_data, forceBigTiff = force_big_tiff)
}

#' Construct a matrix projection request
#'
#' @param output_directory Path to the job output directory.
#' @param scenarios,models,products A single specification or a list of
#'   specifications from [maxent_scenario()], [maxent_model()], or [maxent_product()].
#' @param memory_budget_mib Optional memory budget in MiB (`32..65536`).
#' @param parallelism Optional number of compute threads (`1..128`).
#' @param output_scale One of `"cloglog"`, `"logistic"`, `"raw"`, or
#'   `"cumulative"`.
#' @param input_verification One of `"blocks"`, `"sha256"`, or `"none"` (skip
#'   source raster content hashing and verify metadata only).
#' @param source_seal_directory Optional directory of reusable input seals.
#' @param output_layout One of `"scenario-first"` or `"species-first"`.
#' @param product_directory Optional product root for the species-first layout.
#' @param product_profile One of `"native-float32"` or `"legacy-uint16"`.
#' @return A list with the matrix CLI request fields.
#' @export
maxent_matrix_request <- function(output_directory, scenarios, models, products,
                                  memory_budget_mib = NULL, parallelism = NULL,
                                  output_scale = c("cloglog", "logistic", "raw", "cumulative"),
                                  input_verification = c("blocks", "sha256", "none"),
                                  source_seal_directory = NULL,
                                  output_layout = c("scenario-first", "species-first"),
                                  product_directory = NULL,
                                  product_profile = c("native-float32", "legacy-uint16")) {
  output_layout <- match.arg(output_layout)
  if (!is.null(product_directory) && !identical(output_layout, "species-first")) {
    stop("product_directory requires output_layout = 'species-first'", call. = FALSE)
  }
  if (!is.null(memory_budget_mib)) {
    memory_budget_mib <- maxent_check_int(memory_budget_mib, "memory_budget_mib",
                                          min = 32, max = 65536)
  }
  if (!is.null(parallelism)) {
    parallelism <- maxent_check_int(parallelism, "parallelism", min = 1, max = 128)
  }
  resolved_scenarios <- maxent_specs(scenarios, "scenarios")
  if (identical(output_layout, "species-first") &&
      any(vapply(resolved_scenarios, function(s) !is.null(s[["legacyPath"]]), logical(1L)))) {
    stop("legacy_path requires output_layout = 'scenario-first'", call. = FALSE)
  }
  maxent_fields(
    schemaVersion = 1L,
    outputDirectory = abs_path(maxent_text(output_directory, "output_directory")),
    scenarios = resolved_scenarios,
    models = maxent_specs(models, "models"),
    products = maxent_specs(products, "products"),
    memoryBudgetMiB = memory_budget_mib,
    parallelism = parallelism,
    outputScale = match.arg(output_scale),
    inputVerification = match.arg(input_verification),
    sourceSealDirectory = maxent_optional_path(source_seal_directory, "source_seal_directory"),
    outputLayout = output_layout,
    productDirectory = maxent_optional_path(product_directory, "product_directory"),
    productProfile = match.arg(product_profile)
  )
}

maxent_specs <- function(specs, label) {
  is_spec <- function(spec) is.list(spec) && "id" %in% names(spec)
  if (is_spec(specs) && is.character(specs[["id"]])) specs <- list(specs)
  if (!is.list(specs) || !length(specs) || !all(vapply(specs, is_spec, logical(1)))) {
    stop(label, " must contain at least one specification with an id", call. = FALSE)
  }
  unname(specs)
}

maxent_text <- function(value, name) {
  if (!is.character(value) || length(value) != 1L || is.na(value) || !nzchar(trimws(value))) {
    stop(name, " must be a nonempty character string", call. = FALSE)
  }
  unname(value)
}

maxent_optional_path <- function(path, name) {
  if (!is.null(path)) abs_path(maxent_text(path, name))
}

maxent_fields <- function(...) {
  fields <- list(...)
  fields[!vapply(fields, is.null, logical(1))]
}

maxent_json_object <- function(value, field) {
  if ((!is.list(value) && !is.atomic(value)) ||
      (length(value) && (is.null(names(value)) || anyNA(names(value)) ||
                         any(!nzchar(names(value))) || anyDuplicated(names(value))))) {
    stop(field, " must be a named list or vector", call. = FALSE)
  }
  structure(as.list(value), names = if (length(value)) names(value) else character())
}

maxent_json_request <- function(request) {
  request <- maxent_json_object(request, "request")
  for (field in intersect(c("options", "defaults", "metadata", "layers"), names(request))) {
    if (!is.null(request[[field]])) request[[field]] <- maxent_json_object(request[[field]], field)
  }
  if (!is.null(request[["options"]])) {
    options <- names(request$options)
    for (key in options[grepl("^toggle|^setfeaturebeta$", tolower(options))]) {
      request$options[[key]] <- as.list(unname(request$options[[key]]))
    }
  }
  if (!is.null(request[["scenarios"]])) {
    request$scenarios <- lapply(maxent_specs(request$scenarios, "scenarios"), function(scenario) {
      if (!is.null(scenario[["layers"]])) scenario$layers <- maxent_json_object(scenario$layers, "layers")
      if (!is.null(scenario[["productIds"]])) scenario$productIds <- as.list(unname(scenario$productIds))
      scenario
    })
  }
  if (!is.null(request[["models"]])) {
    request$models <- lapply(maxent_specs(request$models, "models"), function(model) {
      if (!is.null(model[["members"]])) model$members <- as.list(unname(model$members))
      if (!is.null(model[["predictionOptions"]])) {
        model$predictionOptions <- maxent_json_object(model$predictionOptions, "predictionOptions")
      }
      model
    })
  }
  if (!is.null(request[["products"]])) request$products <- maxent_specs(request$products, "products")
  if (!is.null(request[["jobs"]])) {
    request$jobs <- lapply(unname(request$jobs), maxent_json_request)
  }
  if (!is.null(request[["request"]])) request$request <- maxent_json_request(request$request)
  request
}

maxent_write_request <- function(request, path) {
  encoded <- maxent_json_request(request)
  maxent_assert_finite(encoded, "request")
  con <- file(path, open = "wb")
  on.exit(close(con))
  json <- jsonlite::toJSON(encoded, auto_unbox = TRUE, digits = NA, null = "null")
  writeBin(charToRaw(enc2utf8(json)), con)
  invisible(path)
}
