# Binary Threshold Rules

MaxEnt Turbo evaluates continuous predictions once per window and can simultaneously classify multiple thresholded binary GeoTIFF outputs from the same in-memory prediction buffer.

## Supported Rule Aliases

| Rule | Accepted Aliases | Canonical Name (`threshold_rule`) |
| --- | --- | --- |
| 10th percentile training presence | `p10`, `10pct`, `training_presence_p10` | `10_percentile_training_presence` |
| Maximum training sensitivity plus specificity | `maxss`, `max_sens_spec` | `maximum_training_sensitivity_plus_specificity` |
| Minimum training presence | `mtp`, `min_presence` | `minimum_training_presence` |
| Equal training sensitivity and specificity | `eqss`, `equal_sens_spec` | `equal_training_sensitivity_and_specificity` |
| Fixed numeric cutoff | Non-negative finite JSON number or numeric string | `absolute` |

Thresholds are interpreted on the active `outputScale` (`cloglog`, `logistic`, `raw`, or `cumulative`). A valid cell is classified as suitable (`1` in `native-float32` UInt8; `10000` in `legacy-uint16`) if `prediction >= threshold`, unsuitable (`0`) if `prediction < threshold`, and `NoData` (`255` in UInt8; `65535` in UInt16) when any required input layer is missing.

## Member Alignment

- Multi-member `statistic: "mean"` products read thresholds from the `<species> (average)` summary row in the archived `diagnostics/maxentResults.csv` on the matching output scale.
- Single-member `statistic: "member"` products read thresholds from the corresponding replicate fold row (e.g., `rep-0`).
- Every binary product emitted by a matrix run is recorded in `<outputDirectory>/matrix.json` under `binary_products` with `scenario`, `species`, `productId`, `threshold_rule`, `threshold_value`, `threshold_scale`, `suitable_cells`, and `path`.
