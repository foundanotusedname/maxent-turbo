test_that("client discovers bundled runtime, env vars, and encoded argument support", {
  root <- tempfile("maxent-discovery-")
  dir.create(root, recursive = TRUE)
  on.exit(unlink(root, recursive = TRUE), add = TRUE)

  exe_name <- if (.Platform$OS.type == "windows") "java.exe" else "java"
  release_dir <- file.path(root, "release")
  bin_dir <- file.path(release_dir, "bin")
  runtime_bin <- file.path(release_dir, "runtime", "bin")
  dir.create(bin_dir, recursive = TRUE)
  dir.create(runtime_bin, recursive = TRUE)

  # Build two valid minimal ZIPs acting as JARs: one with JvmArguments.class, one without.
  jar_encoded <- file.path(bin_dir, "maxent-matrix.jar")
  jar_legacy <- file.path(root, "legacy.jar")
  write_minimal_zip(jar_encoded, "density/backend/JvmArguments.class")
  write_minimal_zip(jar_legacy, "other.txt")

  bundled_java <- file.path(runtime_bin, exe_name)
  file.create(bundled_java)
  if (.Platform$OS.type != "windows") Sys.chmod(bundled_java, "0755")

  client <- maxent_client(jar_path = jar_encoded)
  expect_s3_class(client, "maxent_client")
  expect_true(client$encoded_arguments)
  expect_identical(client$java_path, maxentturbo:::abs_path(bundled_java))

  legacy_client <- maxent_client(jar_path = jar_legacy, java_path = bundled_java)
  expect_false(legacy_client$encoded_arguments)

  # Non-ZIP file safely returns FALSE instead of crashing on NULL$Name
  not_a_zip <- file.path(root, "not-a-zip.jar")
  writeLines("plain text", not_a_zip)
  expect_false(maxentturbo:::maxent_uses_encoded_arguments(not_a_zip))

  # Missing JAR / Java raise structured errors
  expect_error(maxent_client(jar_path = file.path(root, "absent.jar")),
               class = "maxent_error")
  expect_error(maxent_client(jar_path = jar_encoded,
                             java_path = file.path(root, "absent-java")),
               class = "maxent_error")

  # Environment variable discovery
  old_jar <- Sys.getenv("MAXENT_MATRIX_JAR", unset = NA_character_)
  old_turbo <- Sys.getenv("MAXENT_TURBO_JAR", unset = NA_character_)
  on.exit({
    if (is.na(old_jar)) Sys.unsetenv("MAXENT_MATRIX_JAR") else Sys.setenv(MAXENT_MATRIX_JAR = old_jar)
    if (is.na(old_turbo)) Sys.unsetenv("MAXENT_TURBO_JAR") else Sys.setenv(MAXENT_TURBO_JAR = old_turbo)
  }, add = TRUE)
  Sys.unsetenv("MAXENT_MATRIX_JAR")
  Sys.setenv(MAXENT_TURBO_JAR = jar_encoded)
  env_client <- maxent_client()
  expect_identical(env_client$jar_path, maxentturbo:::abs_path(jar_encoded))

  # Session configuration
  old_opt <- getOption("maxentturbo.client")
  on.exit(options(maxentturbo.client = old_opt), add = TRUE)
  configured <- maxent_configure(jar_path = jar_encoded, java_path = bundled_java,
                                 java_opts = "-Xmx512m")
  expect_identical(getOption("maxentturbo.client"), configured)
  expect_identical(configured$java_opts, "-Xmx512m")
})

test_that("argument encoding produces RFC 4648 URL-safe Base64 without padding", {
  expect_identical(maxentturbo:::maxent_encode_argument("help"), "aGVscA")
  expect_identical(maxentturbo:::maxent_encode_argument(""), "")
  encoded_zh <- maxentturbo:::maxent_encode_argument("\u4e2d\u6587/\u6d4b\u8bd5")
  expect_false(grepl("[+/=]", encoded_zh))
  expect_identical(encoded_zh, "5Lit5paHL-a1i-ivlQ")
})

test_that("streaming delivers live UTF-8 NDJSON events in order before process exit", {
  root <- tempfile("maxent-stream-")
  dir.create(root, recursive = TRUE)
  on.exit(unlink(root, recursive = TRUE), add = TRUE)
  script <- write_fake_cli_script(file.path(root, "fake_cli.R"))
  client <- fake_maxent_client(root)

  local_mocked_bindings(
    maxent_command_line = function(client, arguments) {
      list(command = rscript_executable(),
           arguments = c("--vanilla", script, arguments),
           working_dir = NULL)
    }
  )

  marker <- file.path(root, "callback.marker")
  events <- list()
  result <- maxent_project(
    list(callback_marker = marker),
    client = client,
    on_progress = function(event) {
      events[[length(events) + 1L]] <<- event
      file.create(marker)
    }
  )

  expect_s3_class(result, "maxent_matrix_result")
  expect_identical(
    vapply(events, `[[`, character(1L), "event"),
    c("task_start", "progress", "scenario_complete", "task_complete")
  )
  expect_identical(events[[2L]]$scenario, "\u5f53\u524d")
  expect_false(file.exists(result$request_file))
})

test_that("backend errors with >256 KiB UTF-8 stderr do not deadlock and preserve diagnostics", {
  root <- tempfile("maxent-err-")
  dir.create(root, recursive = TRUE)
  on.exit(unlink(root, recursive = TRUE), add = TRUE)
  script <- write_fake_cli_script(file.path(root, "fake_cli.R"))
  client <- fake_maxent_client(root)

  local_mocked_bindings(
    maxent_command_line = function(client, arguments) {
      list(command = rscript_executable(),
           arguments = c("--vanilla", script, arguments),
           working_dir = NULL)
    }
  )

  seen_events <- list()
  err <- tryCatch(
    maxent_project(
      list(test_mode = "fail"),
      client = client,
      on_progress = function(e) seen_events[[length(seen_events) + 1L]] <<- e
    ),
    error = identity
  )
  expect_s3_class(err, "maxent_invalid_request_error")
  expect_s3_class(err, "maxent_error")
  expect_identical(err$code, "INVALID_REQUEST")
  expect_identical(err$exit_status, 2L)
  expect_identical(err$message, "\u7f3a\u5c11\u573a\u666f")
  expect_true(grepl("\u540e\u7aef\u8bca\u65ad", err$stderr, fixed = TRUE))
  expect_lte(nchar(err$stderr, type = "bytes"), 65536L + 32L)
  expect_length(seen_events, 1L)
  expect_identical(seen_events[[1L]]$event, "error")

  # Exit code 3 raises maxent_cancelled_error
  cancel_err <- tryCatch(
    maxent_project(list(test_mode = "cancelled"), client = client),
    error = identity
  )
  expect_s3_class(cancel_err, "maxent_cancelled_error")
  expect_identical(cancel_err$code, "CANCELLED")
  expect_identical(cancel_err$exit_status, 3L)

  # Malformed protocol, silent crash, and ok-with-nonzero-exit raise structured errors
  proto_err <- tryCatch(
    maxent_project(list(test_mode = "invalid_protocol"), client = client),
    error = identity
  )
  expect_identical(proto_err$code, "INVALID_RESPONSE")

  crash_err <- tryCatch(
    maxent_project(list(test_mode = "silent_crash"), client = client),
    error = identity
  )
  expect_identical(crash_err$code, "EXECUTION_FAILED")
  expect_identical(crash_err$exit_status, 1L)
  expect_match(crash_err$stderr, "fatal jvm crash")

  mismatch_err <- tryCatch(
    maxent_project(list(test_mode = "ok_nonzero"), client = client),
    error = identity
  )
  expect_identical(mismatch_err$code, "INVALID_RESPONSE")
})

test_that("callback exceptions cleanly reap the CLI subprocess and propagate original error", {
  root <- tempfile("maxent-reap-")
  dir.create(root, recursive = TRUE)
  on.exit(unlink(root, recursive = TRUE), add = TRUE)
  script <- write_fake_cli_script(file.path(root, "fake_cli.R"))
  client <- fake_maxent_client(root)

  local_mocked_bindings(
    maxent_command_line = function(client, arguments) {
      list(command = rscript_executable(),
           arguments = c("--vanilla", script, arguments),
           working_dir = NULL)
    }
  )

  marker <- file.path(root, "must-not-finish.marker")
  expect_error(
    maxent_project(
      list(test_mode = "wait", unexpected_exit_marker = marker),
      client = client,
      on_progress = function(event) stop("callback boom", call. = FALSE)
    ),
    "callback boom"
  )
  Sys.sleep(0.2)
  expect_false(file.exists(marker))
})

test_that("maxent_progress_reporter formats streaming events cleanly", {
  quiet_cb <- maxent_progress_reporter(quiet = TRUE)
  expect_silent(quiet_cb(list(event = "task_start", total_scenarios = 1L,
                              total_models = 1L, total_strips = 2L)))

  cb <- maxent_progress_reporter(quiet = FALSE)
  expect_message(
    cb(list(event = "task_start", total_scenarios = 2L, total_models = 3L, total_strips = 10L)),
    "2 scenario"
  )
  expect_message(
    cb(list(event = "progress", scenario = "ssp245", completed_strips = 5L,
            percent = 50.0, mpixels_per_sec = 21.4, eta_seconds = 12L)),
    "ssp245"
  )
  expect_message(
    cb(list(event = "progress", scenario = "ssp245", completed_strips = 1L,
            percent = 10.0, mpixels_per_sec = 0.0, eta_seconds = NULL)),
    "estimating"
  )
  expect_message(
    cb(list(event = "scenario_complete", scenario = "ssp245", elapsed_seconds = 1.25)),
    "ssp245"
  )
  expect_message(
    cb(list(event = "task_complete", total_elapsed_seconds = 2.5)),
    "completed"
  )
  expect_message(
    cb(list(event = "error", code = "FAILED", message = "boom")),
    "FAILED"
  )
})
