abs_path <- function(path) {
  if (!is.character(path) || length(path) != 1L || is.na(path) ||
      !nzchar(path)) {
    stop_maxent("INVALID_REQUEST", "Expected a non-empty path.")
  }

  path <- path.expand(path)
  windows <- .Platform$OS.type == "windows"
  root_pattern <- if (windows) "^(?:[A-Za-z]:/|//[^/]+/[^/]+/?)" else "^/"
  if (windows) {
    path <- chartr("\\", "/", path)
    if (grepl("^[A-Za-z]:($|[^/])", path)) {
      stop_maxent("INVALID_REQUEST", paste("Expected a fully qualified drive path:", path))
    }
    if (startsWith(path, "/") && !startsWith(path, "//")) {
      current_root <- regmatches(getwd(), regexpr(root_pattern, getwd(), perl = TRUE))
      path <- paste0(sub("/$", "", current_root), path)
    }
  }
  if (!grepl(root_pattern, path, perl = TRUE)) {
    path <- file.path(getwd(), path)
  }

  root <- regmatches(path, regexpr(root_pattern, path, perl = TRUE))
  components <- strsplit(sub(root_pattern, "", path, perl = TRUE), "/", fixed = TRUE)[[1L]]
  parts <- character()
  for (component in components) {
    if (component == "..") {
      parts <- utils::head(parts, -1L)
    } else if (nzchar(component) && component != ".") {
      parts <- c(parts, component)
    }
  }
  if (length(parts) == 0L) {
    return(root)
  }
  paste0(sub("/?$", "/", root), paste(parts, collapse = "/"))
}

maxent_check_path <- function(path, name, must_exist = FALSE, directory = NULL) {
  if (!is.character(path) || length(path) != 1L || is.na(path) ||
      !nzchar(path)) {
    stop_maxent("INVALID_REQUEST", paste0("`", name, "` must be a non-empty path."))
  }
  resolved <- abs_path(path)
  if (must_exist) {
    exists <- file.exists(resolved)
    if (isTRUE(directory)) {
      exists <- dir.exists(resolved)
    } else if (identical(directory, FALSE)) {
      exists <- exists && !dir.exists(resolved)
    }
    if (!exists) {
      stop_maxent("INVALID_REQUEST", paste0("`", name, "` does not exist: ", resolved))
    }
  }
  resolved
}

maxent_assert_finite <- function(value, field = "request") {
  if (is.null(value)) {
    return(invisible(NULL))
  }
  if (is.list(value)) {
    nms <- names(value)
    for (i in seq_along(value)) {
      label <- if (!is.null(nms) && nzchar(nms[[i]])) {
        paste0(field, ".", nms[[i]])
      } else {
        paste0(field, "[", i, "]")
      }
      maxent_assert_finite(value[[i]], label)
    }
    return(invisible(NULL))
  }
  if (is.numeric(value)) {
    if (any(!is.finite(value))) {
      stop_maxent("INVALID_REQUEST",
                  paste0("Non-finite numeric value in `", field, "`."))
    }
  } else if (is.logical(value) || is.character(value)) {
    if (anyNA(value)) {
      stop_maxent("INVALID_REQUEST",
                  paste0("Missing (NA) value in `", field, "`."))
    }
  }
  invisible(NULL)
}

maxent_check_int <- function(value, name, min = -Inf, max = Inf) {
  if (!is.numeric(value) || length(value) != 1L || !is.finite(value) ||
      value != trunc(value) || value < min || value > max) {
    stop_maxent("INVALID_REQUEST",
                paste0("`", name, "` must be an integer between ", min, " and ", max, "."))
  }
  as.integer(value)
}

maxent_check_bool <- function(value, name) {
  if (!is.logical(value) || length(value) != 1L || is.na(value)) {
    stop_maxent("INVALID_REQUEST", paste0("`", name, "` must be TRUE or FALSE."))
  }
  value
}
