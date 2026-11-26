#' Locate Java and the MaxEnt Turbo CLI
#'
#' @param jar_path Path to the release `maxent-matrix.jar`. Defaults to
#'   `MAXENT_MATRIX_JAR`, `MAXENT_TURBO_JAR`, an installed package JAR, or a
#'   nearby release or source checkout.
#' @param java_home Java installation directory. Automatic discovery checks the
#'   runtime bundled with the release, `MAXENT_JAVA_HOME`, `JAVA_HOME`, and
#'   then `PATH`.
#' @param java_path Optional path to the Java executable, taking precedence
#'   over `java_home`.
#' @param java_opts Character vector of JVM arguments, for example `"-Xmx2g"`.
#' @return A `maxent_client` object with the Java executable and CLI JAR paths.
#'   `maxent_configure()` also saves it as the default for the current R session
#'   and returns it invisibly.
#' @export
maxent_client <- function(jar_path = NULL, java_home = NULL, java_path = NULL,
                          java_opts = character()) {
  if (!is.character(java_opts) || anyNA(java_opts) || any(!nzchar(java_opts))) {
    stop_maxent("INVALID_REQUEST", "`java_opts` must contain non-empty JVM arguments.")
  }

  jar <- maxent_find_jar(jar_path)
  java <- maxent_find_java(java_home, java_path, jar)
  structure(list(
    java_path = java,
    jar_path = jar,
    java_opts = java_opts,
    encoded_arguments = maxent_uses_encoded_arguments(jar)
  ), class = "maxent_client")
}

#' @rdname maxent_client
#' @export
maxent_configure <- function(jar_path = NULL, java_home = NULL, java_path = NULL,
                             java_opts = character()) {
  client <- maxent_client(jar_path, java_home, java_path, java_opts)
  options(maxentturbo.client = client)
  invisible(client)
}

#' List MaxEnt Turbo CLI capabilities
#'
#' @param client A [maxent_client()] object. Defaults to the configured
#'   client or automatic discovery.
#' @return A list containing the CLI schema version, commands, exit codes,
#'   and JVM resource policy.
#' @export
maxent_help <- function(client = NULL) {
  maxent_cli("help", client = client)$result
}

#' Create a console progress callback for streaming matrix projections
#'
#' Returns a callback function suitable for the `on_progress` argument of
#' [maxent_project()] and [maxent_resume()]. You can also pass
#' `on_progress = TRUE` directly to use this reporter with default settings.
#'
#' @param quiet If `TRUE`, returns a no-op callback that prints nothing.
#' @return A function accepting a decoded NDJSON progress event list.
#' @export
maxent_progress_reporter <- function(quiet = FALSE) {
  quiet <- maxent_check_bool(quiet, "quiet")
  if (quiet) {
    return(function(event) invisible(NULL))
  }
  use_cli <- requireNamespace("cli", quietly = TRUE)
  emit <- function(text) {
    if (use_cli) {
      cli::cli_inform(text)
    } else {
      message(text)
    }
  }
  function(event) {
    kind <- event[["event"]]
    if (identical(kind, "task_start")) {
      emit(sprintf(
        "MaxEnt Turbo: starting %s scenario(s), %s model(s), %s block(s)",
        event[["total_scenarios"]], event[["total_models"]], event[["total_strips"]]
      ))
    } else if (identical(kind, "progress")) {
      eta <- event[["eta_seconds"]]
      eta_text <- if (is.null(eta) || is.na(eta)) "estimating" else sprintf("%ds", as.integer(eta))
      emit(sprintf(
        "  [%s] %.1f%% (%s blocks, %.2f Mpixels/s, ETA %s)",
        event[["scenario"]],
        as.numeric(event[["percent"]]),
        event[["completed_strips"]],
        as.numeric(event[["mpixels_per_sec"]]),
        eta_text
      ))
    } else if (identical(kind, "scenario_complete")) {
      emit(sprintf(
        "  Scenario '%s' complete in %.2fs",
        event[["scenario"]], as.numeric(event[["elapsed_seconds"]])
      ))
    } else if (identical(kind, "task_complete")) {
      emit(sprintf(
        "MaxEnt Turbo: completed in %.2fs",
        as.numeric(event[["total_elapsed_seconds"]])
      ))
    } else if (identical(kind, "error")) {
      emit(sprintf(
        "MaxEnt Turbo error [%s]: %s",
        event[["code"]], event[["message"]]
      ))
    }
    invisible(NULL)
  }
}

maxent_resolve_client <- function(client) {
  if (is.null(client)) {
    client <- getOption("maxentturbo.client")
  }
  if (is.null(client)) {
    return(maxent_client())
  }
  if (!inherits(client, "maxent_client")) {
    stop_maxent("INVALID_REQUEST", "`client` must be a maxent_client object.")
  }
  client
}

maxent_find_java <- function(java_home, java_path, jar_path) {
  is_windows <- .Platform$OS.type == "windows"
  executable <- if (is_windows) "java.exe" else "java"
  can_execute <- function(path) {
    file.exists(path) && !dir.exists(path) && (is_windows || file.access(path, 1L) == 0L)
  }

  if (!is.null(java_path)) {
    candidate <- abs_path(java_path)
    if (can_execute(candidate)) {
      return(candidate)
    }
    stop_maxent("JAVA_NOT_FOUND", paste("No executable Java at", candidate))
  }

  if (!is.null(java_home)) {
    candidate <- file.path(abs_path(java_home), "bin", executable)
    if (!can_execute(candidate)) {
      stop_maxent("JAVA_NOT_FOUND", paste("No executable Java at", candidate))
    }
    return(candidate)
  }

  jar_directory <- dirname(jar_path)
  release_directory <- if (basename(jar_directory) == "bin") dirname(jar_directory) else jar_directory
  candidate <- file.path(release_directory, "runtime", "bin", executable)
  if (can_execute(candidate)) {
    return(candidate)
  }

  for (env_var in c("MAXENT_JAVA_HOME", "JAVA_HOME")) {
    home <- Sys.getenv(env_var)
    if (nzchar(home)) {
      candidate <- file.path(abs_path(home), "bin", executable)
      if (can_execute(candidate)) {
        return(candidate)
      }
    }
  }
  candidate <- unname(Sys.which(executable))
  if (nzchar(candidate)) {
    return(abs_path(candidate))
  }
  stop_maxent("JAVA_NOT_FOUND", "Java is required. Set `java_home`, JAVA_HOME, or put Java on PATH.")
}

maxent_find_jar <- function(jar_path) {
  if (!is.null(jar_path)) {
    candidate <- abs_path(jar_path)
    if (file.exists(candidate) && !dir.exists(candidate)) {
      return(candidate)
    }
    stop_maxent("JAR_NOT_FOUND", paste("No MaxEnt Turbo JAR at", candidate))
  }

  for (env_var in c("MAXENT_MATRIX_JAR", "MAXENT_TURBO_JAR")) {
    env_path <- Sys.getenv(env_var)
    if (nzchar(env_path)) {
      candidate <- abs_path(env_path)
      if (file.exists(candidate) && !dir.exists(candidate)) {
        return(candidate)
      }
      stop_maxent("JAR_NOT_FOUND", paste("No MaxEnt Turbo JAR at", candidate))
    }
  }

  packaged <- system.file("java", "maxent-matrix.jar", package = "maxentturbo")
  if (nzchar(packaged)) {
    return(abs_path(packaged))
  }
  release <- paste0("maxent-turbo-cli-v", utils::packageVersion("maxentturbo"))
  directory <- getwd()
  repeat {
    candidates <- file.path(directory, c(
      "maxent-matrix.jar",
      "bin/maxent-matrix.jar",
      file.path("dist", release, "bin", "maxent-matrix.jar"),
      "build/maxent-matrix.jar",
      "dist/maxent-sdm-v2.0/bin/maxent-matrix.jar"
    ))
    found <- candidates[file.exists(candidates) & !dir.exists(candidates)]
    if (length(found)) {
      return(abs_path(found[[1L]]))
    }
    parent <- dirname(directory)
    if (identical(directory, parent)) {
      break
    }
    directory <- parent
  }
  stop_maxent("JAR_NOT_FOUND", "Could not find maxent-matrix.jar. Set `jar_path` or MAXENT_MATRIX_JAR.")
}

maxent_encode_argument <- function(value) {
  encoded <- gsub("[\r\n]", "", jsonlite::base64_enc(charToRaw(enc2utf8(value))))
  chartr("+/", "-_", sub("=+$", "", encoded))
}

maxent_ascii_path <- function(path) {
  all(utf8ToInt(enc2utf8(path)) < 128L)
}

maxent_launcher_path <- function(path) {
  if (.Platform$OS.type == "windows" && !maxent_ascii_path(path)) {
    short <- suppressWarnings(tryCatch(
      getExportedValue("utils", "shortPathName")(path), error = function(error) path
    ))
    if (maxent_ascii_path(short)) {
      return(chartr("\\", "/", short))
    }
  }
  path
}

maxent_uses_encoded_arguments <- function(jar) {
  entry <- "density/backend/JvmArguments.class"
  path <- maxent_launcher_path(jar)
  contents <- suppressWarnings(tryCatch(utils::unzip(path, list = TRUE),
                                       error = function(error) NULL))
  if (is.data.frame(contents)) {
    return(entry %in% contents$Name)
  }
  if (.Platform$OS.type != "windows" || maxent_ascii_path(path)) {
    return(FALSE)
  }

  # R's internal unzip uses a narrow path on Windows. ZIP entry names are
  # stored verbatim, so check the uncompressed name when no short path exists.
  input <- file(jar, open = "rb")
  on.exit(close(input))
  needle <- charToRaw(entry)
  previous <- raw()
  repeat {
    block <- readBin(input, "raw", n = 65536L)
    if (length(block) == 0L) {
      return(FALSE)
    }
    bytes <- c(previous, block)
    if (length(grepRaw(needle, bytes, fixed = TRUE)) != 0L) {
      return(TRUE)
    }
    previous <- utils::tail(bytes, length(needle) - 1L)
  }
}

maxent_command_line <- function(client, arguments) {
  jar <- maxent_launcher_path(client$jar_path)
  working_dir <- NULL
  if (.Platform$OS.type == "windows" && !maxent_ascii_path(jar) &&
      maxent_ascii_path(basename(jar))) {
    # Java 8 can read an ASCII JAR name in a Unicode working directory.
    working_dir <- dirname(jar)
    jar <- basename(jar)
  }

  options <- client$java_opts
  if (isTRUE(client$encoded_arguments)) {
    options <- c(options, "-Ddensity.maxent.encodedArguments=true")
    arguments <- vapply(arguments, maxent_encode_argument, character(1L), USE.NAMES = FALSE)
  } else if (.Platform$OS.type == "windows") {
    arguments <- vapply(arguments, maxent_launcher_path, character(1L), USE.NAMES = FALSE)
  }
  list(command = client$java_path, arguments = c(options, "-jar", jar, arguments),
       working_dir = working_dir)
}

maxent_stderr_tail <- function(path, size = 65536L) {
  bytes_available <- file.size(path)
  if (is.na(bytes_available) || bytes_available == 0) {
    return("")
  }
  input <- file(path, open = "rb")
  on.exit(close(input))
  seek(input, max(0, bytes_available - size), origin = "start")
  bytes <- readBin(input, "raw", n = min(size, bytes_available))
  iconv(rawToChar(bytes[bytes != as.raw(0)]), from = "UTF-8", to = "UTF-8", sub = "byte")
}

maxent_stop_response <- function(envelope) {
  detail <- envelope$error
  if (!is.list(detail)) {
    detail <- list()
  }
  if (!is.null(envelope$result)) {
    detail$result <- envelope$result
    if (is.list(envelope$result) && !is.null(envelope$result$diagnostics)) {
      detail$diagnostics <- envelope$result$diagnostics
    }
  }
  stop_maxent(detail$code, detail$message,
              exit_status = attr(envelope, "exit_status", exact = TRUE),
              stderr = attr(envelope, "stderr", exact = TRUE),
              details = detail, command = envelope$command)
}

maxent_resolve_progress <- function(on_progress, command) {
  if (is.null(on_progress) || identical(on_progress, FALSE)) {
    return(NULL)
  }
  if (identical(on_progress, TRUE)) {
    on_progress <- maxent_progress_reporter()
  }
  if (!is.function(on_progress) || !(command %in% c("matrix-project", "resume"))) {
    stop_maxent("INVALID_REQUEST",
                "A progress callback requires `matrix-project` or `resume` and must be a function, TRUE, FALSE, or NULL.")
  }
  on_progress
}

maxent_cli <- function(command, args = character(), client = NULL,
                       on_progress = NULL, allow_failure = FALSE) {
  on_progress <- maxent_resolve_progress(on_progress, command)
  if (!is.null(on_progress) && !("--progress-events" %in% args)) {
    args <- c(args, "--progress-events")
  }
  streaming <- "--progress-events" %in% args
  client <- maxent_resolve_client(client)
  invocation <- maxent_command_line(client, c(command, args))
  stderr_path <- tempfile("maxent-stderr-")
  on.exit(unlink(stderr_path), add = TRUE, after = TRUE)

  process <- tryCatch(
    processx::process$new(invocation$command, invocation$arguments,
                          wd = invocation$working_dir, stdout = "|", stderr = stderr_path,
                          encoding = "UTF-8", windows_hide_window = TRUE),
    error = function(error) {
      stop_maxent("JAVA_START_FAILED", conditionMessage(error), command = command)
    }
  )
  on.exit({
    if (process$is_alive()) {
      if (streaming) {
        # A closed event pipe lets the coordinator request checkpoint cancellation.
        try(processx::processx_conn_close(process$get_output_connection()), silent = TRUE)
        process$wait(2000L)
      }
      if (process$is_alive()) {
        if (identical(command, "submit")) {
          process$kill()
        } else {
          process$kill_tree()
        }
      }
    }
  }, add = TRUE, after = FALSE)

  envelope <- NULL
  error_event <- NULL
  while (process$is_incomplete_output()) {
    process$poll_io(100L)
    for (line in process$read_output_lines()) {
      if (!nzchar(trimws(line))) {
        next
      }
      message <- tryCatch(jsonlite::fromJSON(line, simplifyVector = FALSE),
                          error = function(error) NULL)
      if (is.null(envelope) && is.list(message)) {
        if (streaming && is.character(message$event) && length(message$event) == 1L) {
          if (identical(message$event, "error")) {
            error_event <- message
          }
          if (!is.null(on_progress)) {
            on_progress(message)
          }
          next
        }
        if ((identical(message$ok, TRUE) || identical(message$ok, FALSE)) &&
            identical(message$command, command)) {
          envelope <- message
          next
        }
      }
      stop_maxent("INVALID_RESPONSE", "Expected a MaxEnt Turbo event or result envelope.",
                  exit_status = process$get_exit_status(), stderr = maxent_stderr_tail(stderr_path),
                  details = list(stdout = substr(line, 1L, 1024L)), command = command)
    }
  }
  process$wait()
  status <- process$get_exit_status()

  if (is.null(envelope) && !is.null(error_event) && status != 0L) {
    envelope <- list(ok = FALSE, command = command, error = error_event)
  }
  if (is.null(envelope) || (isTRUE(envelope$ok) && !is.list(envelope$result))) {
    code <- if (status == 0L) "INVALID_RESPONSE" else "EXECUTION_FAILED"
    stop_maxent(code, "The MaxEnt Turbo CLI exited without a valid result envelope.",
                exit_status = status, stderr = maxent_stderr_tail(stderr_path), command = command)
  }
  if (isTRUE(envelope$ok) && status != 0L) {
    stop_maxent("INVALID_RESPONSE", "The MaxEnt Turbo CLI reported success with a non-zero exit status.",
                exit_status = status, stderr = maxent_stderr_tail(stderr_path), command = command)
  }
  if (!isTRUE(envelope$ok)) {
    attr(envelope, "exit_status") <- status
    attr(envelope, "stderr") <- maxent_stderr_tail(stderr_path)
    if (!isTRUE(allow_failure)) {
      maxent_stop_response(envelope)
    }
  }
  envelope
}

maxent_request_call <- function(command, request, client = NULL,
                                on_progress = NULL, allow_failure = FALSE) {
  if (is.character(request)) {
    path <- maxent_check_path(request, "request", must_exist = TRUE, directory = FALSE)
  } else {
    path <- tempfile("maxent-request-", fileext = ".json")
    on.exit(unlink(path))
    maxent_write_request(request, path)
    path <- abs_path(path)
  }
  maxent_cli(command, path, client = client, on_progress = on_progress,
             allow_failure = allow_failure)
}
