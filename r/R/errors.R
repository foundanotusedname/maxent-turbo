#' Construct and signal structured MaxEnt Turbo errors
#'
#' Errors raised by the MaxEnt Turbo CLI or protocol parser inherit from
#' `maxent_error` (and `error` / `condition`) and expose structured fields:
#' `code`, `message`, `exit_status`, `stderr`, `details`, and `command`.
#'
#' @param code Machine-readable error code string (e.g., `"INVALID_REQUEST"`,
#'   `"EXECUTION_FAILED"`, `"CANCELLED"`, `"PREFLIGHT_FAILED"`,
#'   `"INVALID_RESPONSE"`, `"JAVA_START_FAILED"`).
#' @param message Human-readable error message.
#' @param exit_status Optional integer process exit code.
#' @param stderr Optional character scalar containing the diagnostic stderr tail.
#' @param details Optional list with structured error details from the backend.
#' @param command Optional CLI command name.
#' @param call Optional call to attach to the condition.
#' @return A condition object of class `maxent_error`.
#' @keywords internal
maxent_error_condition <- function(code,
                                   message,
                                   exit_status = NULL,
                                   stderr = "",
                                   details = list(),
                                   command = NULL,
                                   call = NULL) {
  code <- if (is.character(code) && length(code) == 1L && !is.na(code) && nzchar(code)) {
    code
  } else {
    "EXECUTION_FAILED"
  }
  msg <- if (is.character(message) && length(message) == 1L && !is.na(message) && nzchar(message)) {
    message
  } else {
    "MaxEnt Turbo command failed"
  }

  subclasses <- character()
  if (identical(code, "CANCELLED") || identical(exit_status, 3L)) {
    subclasses <- "maxent_cancelled_error"
  } else if (identical(code, "INVALID_REQUEST") ||
             identical(code, "PREFLIGHT_FAILED") ||
             identical(exit_status, 2L)) {
    subclasses <- "maxent_invalid_request_error"
  }

  errorCondition(
    message = msg,
    class = c(subclasses, "maxent_error"),
    code = code,
    exit_status = exit_status,
    stderr = if (is.null(stderr)) "" else as.character(stderr)[1L],
    details = if (is.null(details)) list() else details,
    command = command,
    call = call
  )
}

stop_maxent <- function(code,
                        message,
                        exit_status = NULL,
                        stderr = "",
                        details = list(),
                        command = NULL,
                        call = NULL) {
  stop(maxent_error_condition(
    code = code,
    message = message,
    exit_status = exit_status,
    stderr = stderr,
    details = details,
    command = command,
    call = call
  ))
}

#' @export
conditionMessage.maxent_error <- function(c) {
  prefix <- if (!is.null(c$code) && nzchar(c$code)) paste0("[", c$code, "] ") else ""
  paste0(prefix, c$message)
}
