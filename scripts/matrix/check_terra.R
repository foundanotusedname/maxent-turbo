#!/usr/bin/env Rscript

arguments <- commandArgs(trailingOnly = TRUE)
if (length(arguments) < 1L || length(arguments) > 3L) {
  stop("Usage: check_terra.R candidate.tif [reference.tif|-] [binary]")
}

suppressPackageStartupMessages(library(terra))

audit_raster <- function(candidate_name, reference_name, binary) {
  candidate <- rast(candidate_name)
  reference <- if (!identical(reference_name, "-")) rast(reference_name) else NULL
  if (nlyr(candidate) != 1L) stop("Expected a one-band product")
  if (!is.null(reference)) {
    if (!compareGeom(candidate, reference, stopOnError = FALSE, res = TRUE, warncrs = FALSE)) {
      stop("Raster dimensions, coordinates or CRS differ")
    }
    if (!identical(datatype(candidate), datatype(reference))) stop("Raster sample types differ")
  }
  readStart(candidate)
  on.exit(readStop(candidate), add = TRUE)
  if (!is.null(reference)) {
    readStart(reference)
    on.exit(readStop(reference), add = TRUE)
  }
  step <- max(1, floor(2000000 / ncol(candidate)))
  valid <- 0
  suitable <- 0
  differences <- 0
  mask_differences <- 0
  positive <- if (datatype(candidate) == "INT2U") 10000 else 1
  for (row in seq.int(1, nrow(candidate), by = step)) {
    rows <- min(step, nrow(candidate) - row + 1)
    observed <- readValues(candidate, row = row, nrows = rows)
    good <- !is.na(observed)
    valid <- valid + sum(good)
    if (binary) {
      if (any(!observed[good] %in% c(0, positive))) stop(paste("Unexpected category from row", row))
      suitable <- suitable + sum(observed[good] == positive)
    }
    if (!is.null(reference)) {
      expected <- readValues(reference, row = row, nrows = rows)
      expected_good <- !is.na(expected)
      mask_differences <- mask_differences + sum(good != expected_good)
      both <- good & expected_good
      if (datatype(candidate) == "FLT4S") {
        raw_observed <- writeBin(observed[both], raw(), size = 4L, endian = "little")
        raw_expected <- writeBin(expected[both], raw(), size = 4L, endian = "little")
        if (!identical(raw_observed, raw_expected)) {
          differs <- matrix(raw_observed != raw_expected, nrow = 4L)
          differences <- differences + sum(colSums(differs) != 0)
        }
      } else {
        differences <- differences + sum(observed[both] != expected[both])
      }
    }
  }
  cat("validCells=", format(valid, scientific = FALSE, trim = TRUE), "\n", sep = "")
  cat("missingCells=", format(ncell(candidate) - valid, scientific = FALSE, trim = TRUE), "\n", sep = "")
  cat("mismatchedMasks=", format(mask_differences, scientific = FALSE, trim = TRUE), "\n", sep = "")
  cat("mismatchedValues=", format(differences, scientific = FALSE, trim = TRUE), "\n", sep = "")
  cat("rows=", nrow(candidate), "\ncolumns=", ncol(candidate), "\ndatatype=", datatype(candidate), "\n", sep = "")
  if (binary) cat("suitableCells=", format(suitable, scientific = FALSE, trim = TRUE), "\n", sep = "")
}

audit_raster(arguments[[1L]], if (length(arguments) >= 2L) arguments[[2L]] else "-",
             length(arguments) >= 3L && arguments[[3L]] == "binary")
