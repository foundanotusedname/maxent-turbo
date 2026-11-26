maxent_fmt_bytes <- function(bytes) {
  if (is.null(bytes) || !is.numeric(bytes) || length(bytes) != 1L || !is.finite(bytes)) {
    return("NA")
  }
  units <- c("B", "KiB", "MiB", "GiB", "TiB")
  value <- as.numeric(bytes)
  idx <- 1L
  while (value >= 1024 && idx < length(units)) {
    value <- value / 1024
    idx <- idx + 1L
  }
  if (idx == 1L) sprintf("%.0f %s", value, units[[idx]]) else sprintf("%.2f %s", value, units[[idx]])
}

#' @export
print.maxent_client <- function(x, ...) {
  cat("<maxent_client>\n")
  cat("  Java:   ", x$java_path, "\n", sep = "")
  cat("  JAR:    ", x$jar_path, "\n", sep = "")
  cat("  UTF-8 args: ", if (isTRUE(x$encoded_arguments)) "encoded" else "plain", "\n", sep = "")
  if (length(x$java_opts)) {
    cat("  JVM opts: ", paste(x$java_opts, collapse = " "), "\n", sep = "")
  }
  invisible(x)
}

#' @export
print.maxent_train_result <- function(x, ...) {
  models <- x[["models"]]
  n_models <- if (is.list(models)) length(models) else 0L
  ids <- if (n_models > 0L) {
    vapply(models, function(m) as.character(m[["id"]])[1L], character(1L))
  } else {
    character()
  }
  cat("<maxent_train_result>\n")
  cat("  Status: ", x[["status"]], "\n", sep = "")
  if (!is.null(x[["outputDirectory"]])) {
    cat("  Output: ", x[["outputDirectory"]], "\n", sep = "")
  }
  cat("  Models (", n_models, "): ", paste(ids, collapse = ", "), "\n", sep = "")
  skipped <- x[["skippedSpecies"]]
  if (is.list(skipped) && length(skipped) > 0L) {
    cat("  Skipped: ", paste(unlist(skipped), collapse = ", "), "\n", sep = "")
  }
  invisible(x)
}

#' @export
print.maxent_model_info <- function(x, ...) {
  members <- x[["members"]]
  n_members <- if (is.list(members)) length(members) else 0L
  vars <- maxent_variables(x)
  diag_mode <- if (is.list(x[["diagnostics"]])) x[["diagnostics"]][["mode"]] else NULL
  cat("<maxent_model_info>\n")
  if (!is.null(x[["speciesId"]])) {
    cat("  Species:     ", x[["speciesId"]], "\n", sep = "")
  }
  pkg <- if (!is.null(x[["packageId"]])) x[["packageId"]] else x[["modelId"]]
  if (!is.null(pkg)) {
    cat("  Package ID:  ", substr(pkg, 1L, 16L), "...\n", sep = "")
  }
  cat("  Schema:      v", x[["schemaVersion"]], "\n", sep = "")
  cat("  Members:     ", n_members, "\n", sep = "")
  cat("  Variables:   ", paste(vars, collapse = ", "), "\n", sep = "")
  if (!is.null(diag_mode)) {
    cat("  Diagnostics: ", diag_mode, "\n", sep = "")
  }
  thresholds <- x[["thresholds"]]
  if (is.list(thresholds)) {
    cat("  Thresholds:  ", length(thresholds), " archived entries\n", sep = "")
  }
  invisible(x)
}

#' @export
print.maxent_preflight <- function(x, ...) {
  diags <- x[["diagnostics"]]
  n_diags <- if (is.list(diags)) length(diags) else 0L
  cat("<maxent_preflight>\n")
  cat("  Status:        ", if (isTRUE(x[["ok"]])) "OK" else "FAILED", "\n", sep = "")
  cat("  Diagnostics:   ", n_diags, "\n", sep = "")
  if (!is.null(x[["estimatedOutputBytes"]])) {
    cat("  Est. output:   ", maxent_fmt_bytes(x[["estimatedOutputBytes"]]), "\n", sep = "")
  }
  if (!is.null(x[["usableSpaceBytes"]])) {
    cat("  Usable space:  ", maxent_fmt_bytes(x[["usableSpaceBytes"]]), "\n", sep = "")
  }
  if (!is.null(x[["peakPlannedBytes"]])) {
    cat("  Peak planned:  ", maxent_fmt_bytes(x[["peakPlannedBytes"]]), "\n", sep = "")
  }
  if (!is.null(x[["elapsedMillis"]])) {
    cat("  Elapsed:       ", x[["elapsedMillis"]], " ms\n", sep = "")
  }
  if (n_diags > 0L) {
    limit <- min(n_diags, 5L)
    for (i in seq_len(limit)) {
      d <- diags[[i]]
      cat("  - [", d[["code"]], "] ", d[["message"]], "\n", sep = "")
    }
    if (n_diags > limit) {
      cat("  ... and ", n_diags - limit, " more diagnostic(s)\n", sep = "")
    }
  }
  invisible(x)
}

#' @export
print.maxent_matrix_result <- function(x, ...) {
  scenarios <- x[["scenarios"]]
  artifacts <- x[["artifacts"]]
  binaries <- x[["binary_products"]]
  timings <- x[["timings"]]
  cat("<maxent_matrix_result>\n")
  cat("  Status:    ", x[["status"]], "\n", sep = "")
  if (!is.null(x[["outputDirectory"]])) {
    cat("  Output:    ", x[["outputDirectory"]], "\n", sep = "")
  }
  if (!is.null(x[["outputLayout"]])) {
    cat("  Layout:    ", x[["outputLayout"]], "\n", sep = "")
  }
  cat("  Scenarios: ", if (is.list(scenarios)) length(scenarios) else 0L, "\n", sep = "")
  cat("  Artifacts: ", if (is.list(artifacts)) length(artifacts) else 0L, "\n", sep = "")
  if (is.list(binaries) && length(binaries) > 0L) {
    cat("  Binaries:  ", length(binaries), "\n", sep = "")
  }
  if (is.list(timings) && !is.null(timings[["totalMillis"]])) {
    cat("  Total:     ", sprintf("%.2fs", as.numeric(timings[["totalMillis"]]) / 1000), "\n", sep = "")
  }
  invisible(x)
}

#' @export
print.maxent_job <- function(x, ...) {
  cat("<maxent_job>\n")
  cat("  Kind:      ", x[["kind"]], "\n", sep = "")
  cat("  Status:    ", x[["status"]], "\n", sep = "")
  if (!is.null(x[["jobDirectory"]])) {
    cat("  Directory: ", x[["jobDirectory"]], "\n", sep = "")
  }
  if (!is.null(x[["workerHeapMiB"]])) {
    cat("  Heap:      ", x[["workerHeapMiB"]], " MiB\n", sep = "")
  }
  if (!is.null(x[["requestId"]])) {
    cat("  Request:   ", substr(x[["requestId"]], 1L, 16L), "...\n", sep = "")
  }
  invisible(x)
}
