write_fake_cli_script <- function(path) {
  code <- c(
    'args <- commandArgs(trailingOnly = TRUE)',
    'command <- args[[1L]]',
    'req_path <- if (length(args) >= 2L) args[[2L]] else NULL',
    'streaming <- "--progress-events" %in% args',
    'emit <- function(obj) {',
    '  txt <- jsonlite::toJSON(obj, auto_unbox = TRUE, digits = NA, null = "null")',
    '  cat(enc2utf8(txt), "\\n", sep = "")',
    '  flush.console()',
    '}',
    'if (identical(command, "help")) {',
    '  emit(list(ok = TRUE, command = "help", result = list(schemaVersion = 1L, commands = list("help"))))',
    '  quit(save = "no", status = 0L)',
    '}',
    'req <- if (!is.null(req_path) && file.exists(req_path)) jsonlite::read_json(req_path, simplifyVector = FALSE) else list()',
    'mode <- req$test_mode',
    'if (identical(mode, "fail")) {',
    '  cat(strrep("x", 262144L), "\\n\\u540e\\u7aef\\u8bca\\u65ad\\n", sep = "", file = stderr())',
    '  detail <- list(code = "INVALID_REQUEST", message = "\\u7f3a\\u5c11\\u573a\\u666f")',
    '  if (streaming) emit(c(list(event = "error"), detail))',
    '  emit(list(ok = FALSE, command = command, error = detail))',
    '  quit(save = "no", status = 2L)',
    '}',
    'if (identical(mode, "cancelled")) {',
    '  detail <- list(code = "CANCELLED", message = "Job cancelled at checkpoint")',
    '  if (streaming) emit(c(list(event = "error"), detail))',
    '  emit(list(ok = FALSE, command = command, error = detail))',
    '  quit(save = "no", status = 3L)',
    '}',
    'if (identical(mode, "invalid_protocol")) {',
    '  cat("not an NDJSON message\\n")',
    '  flush.console()',
    '  quit(save = "no", status = 0L)',
    '}',
    'if (identical(mode, "silent_crash")) {',
    '  cat("fatal jvm crash\\n", file = stderr())',
    '  quit(save = "no", status = 1L)',
    '}',
    'if (identical(mode, "ok_nonzero")) {',
    '  emit(list(ok = TRUE, command = command, result = list(status = "completed")))',
    '  quit(save = "no", status = 1L)',
    '}',
    'if (streaming) {',
    '  emit(list(event = "task_start", total_scenarios = 1L, total_models = 2L, total_strips = 1L))',
    '}',
    'if (identical(mode, "wait")) {',
    '  Sys.sleep(5)',
    '  file.create(req$unexpected_exit_marker)',
    '}',
    'if (!is.null(req$callback_marker)) {',
    '  deadline <- proc.time()[["elapsed"]] + 8',
    '  while (!file.exists(req$callback_marker) && proc.time()[["elapsed"]] < deadline) {',
    '    Sys.sleep(0.025)',
    '  }',
    '  if (!file.exists(req$callback_marker)) {',
    '    cat("No live progress callback\\n", file = stderr())',
    '    quit(save = "no", status = 1L)',
    '  }',
    '}',
    'result <- list(status = "completed", request = req, request_file = req_path,',
    '               artifacts = if (is.null(req$artifacts)) list() else req$artifacts,',
    '               binary_products = list())',
    'if (streaming) {',
    '  emit(list(event = "progress", scenario = "\\u5f53\\u524d", completed_strips = 1L,',
    '            percent = 100.0, mpixels_per_sec = 12.5, eta_seconds = 0L))',
    '  emit(list(event = "scenario_complete", scenario = "\\u5f53\\u524d", elapsed_seconds = 0.12))',
    '  emit(list(event = "task_complete", total_elapsed_seconds = 0.15, result = result))',
    '}',
    'emit(list(ok = TRUE, command = command, result = result))',
    'quit(save = "no", status = 0L)'
  )
  writeLines(code, path, useBytes = TRUE)
  path
}

rscript_executable <- function() {
  bin <- if (.Platform$OS.type == "windows") "Rscript.exe" else "Rscript"
  file.path(R.home("bin"), bin)
}

fake_maxent_client <- function(root) {
  jar <- file.path(root, "fake.jar")
  file.create(jar)
  structure(list(
    java_path = rscript_executable(),
    jar_path = jar,
    java_opts = character(),
    encoded_arguments = FALSE
  ), class = "maxent_client")
}

write_minimal_zip <- function(zip_path, entry_name) {
  name_raw <- charToRaw(enc2utf8(entry_name))
  n <- length(name_raw)
  u16 <- function(x) writeBin(as.integer(x), raw(), size = 2L, endian = "little")
  u32 <- function(x) writeBin(as.integer(x), raw(), size = 4L, endian = "little")
  lfh <- c(
    as.raw(c(0x50, 0x4b, 0x03, 0x04)),
    u16(20L), u16(0L), u16(0L), u16(0L), u16(0L),
    u32(0L), u32(0L), u32(0L),
    u16(n), u16(0L),
    name_raw
  )
  cd_offset <- length(lfh)
  cdh <- c(
    as.raw(c(0x50, 0x4b, 0x01, 0x02)),
    u16(20L), u16(20L), u16(0L), u16(0L), u16(0L), u16(0L),
    u32(0L), u32(0L), u32(0L),
    u16(n), u16(0L), u16(0L), u16(0L), u16(0L),
    u32(0L), u32(0L),
    name_raw
  )
  cd_size <- length(cdh)
  eocd <- c(
    as.raw(c(0x50, 0x4b, 0x05, 0x06)),
    u16(0L), u16(0L), u16(1L), u16(1L),
    u32(cd_size), u32(cd_offset),
    u16(0L)
  )
  con <- file(zip_path, open = "wb")
  on.exit(close(con))
  writeBin(c(lfh, cdh, eocd), con)
  zip_path
}
