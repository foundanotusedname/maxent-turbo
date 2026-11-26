#' maxentturbo: R Interface to the MaxEnt Turbo Engine
#'
#' `maxentturbo` provides a native, `rJava`-free R interface to the MaxEnt Turbo
#' (MaxEnt 2.0) Java backend CLI (`density.backend.BackendCli`).
#'
#' Key workflows:
#' - Configure or discover Java and `maxent-matrix.jar` via [maxent_client()]
#'   and [maxent_configure()].
#' - Train archival species distribution models from CSV files, `data.frame`,
#'   or `sf` point inputs with [maxent_train()] and [maxent_options()]. Inspect
#'   archived thresholds, variables, members, and `maxentResults.csv` via
#'   [maxent_model_inspect()], [maxent_thresholds()], [maxent_variables()],
#'   [maxent_members()], [maxent_results_table()], and [maxent_model_verify()],
#'   or import legacy MaxEnt outputs with [maxent_model_import()].
#' - Build multi-scenario, multi-species projection requests with
#'   [maxent_scenario()], [maxent_model()], [as_maxent_models()],
#'   [maxent_product()], and [maxent_matrix_request()]. Use
#'   [maxent_export_layers()] to persist inputs from an in-memory terra
#'   SpatRaster.
#' - Validate inputs and resource budgets with [maxent_preflight()] and
#'   [maxent_matrix_plan()].
#' - Run streaming GeoTIFF matrix projections with [maxent_project()] and
#'   [maxent_progress_reporter()], open output rasters directly as
#'   `terra::SpatRaster` objects via [maxent_rast()] and [maxent_rasters()],
#'   and tabulate products with [maxent_artifact_table()] and
#'   [maxent_binary_products()].
#' - Run shared-input preparation, legacy single-model projection, and bounded
#'   batch jobs with [maxent_inputs_prepare()], [maxent_project_single()], and
#'   [maxent_batch()].
#' - Submit, monitor, cancel, resume, verify, load results, and clean up
#'   persistent jobs with [maxent_submit()], [maxent_status()],
#'   [maxent_cancel()], [maxent_resume()], [maxent_artifacts()],
#'   [maxent_result()], [maxent_cleanup()], and [maxent_wait()].
#'
#' @keywords internal
"_PACKAGE"
