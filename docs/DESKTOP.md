# MaxEnt Turbo Desktop v2.2.0

Extract the English Windows x64 package and double-click `MaxEnt Turbo.bat`. The package includes its Java runtime and runs jobs locally. `bin\maxent.bat` also opens the desktop application when called without arguments. To list the command-line operations, run `bin\maxent.bat help`.

See the [CLI and SDK reference](CLI_REFERENCE.md) and the [threshold rules](THRESHOLD_RULES.md) for scripting and binary outputs.

## Workspaces

- **Model Training** lets you train from occurrence samples and optionally project the resulting models across scenarios. Training defaults to `outputgrids=false` (MXE-free), archiving `.lambdas`, `model.json`, and threshold tables while all spatial raster outputs are written as Deflate-compressed GeoTIFFs by the multi-core matrix engine. Automatic feature selection is enabled by default; turn it off to choose feature classes manually. Optional training diagnostics (`Jackknife`, `Response curves`, and `Plots`) can be toggled independently for fast training runs.
- **Scenario Controls & Auto-Linked `current`**: Loading a raster directory for training automatically adds it to the projection scenario table as an enabled `current` scenario (SWD CSV backgrounds are not auto-added). Each scenario row supports an independent enable checkbox and output mode (`Follow global`, `Continuous + Binary`, `Continuous only`, or `Binary only`). Unchecking all scenarios runs training only without error.
- **Model Inference** accepts an archived model, a directory of legacy MaxEnt training results, or a standalone `.lambdas` file. Standalone weights support continuous outputs and custom numeric thresholds. Available threshold rules depend on the selected models, members, and output scale.
- Training and independent inference each expose projection parallelism, a memory budget, and an option to skip source raster SHA-256 input auditing for large grids. Independent inference imports only the weights, omission tables and threshold source needed for predictions from legacy results; source reports stay in the original folder.
- Both training and matrix projection transparently read GeoTIFF, MXE, ASC, GRD, and BIL rasters (with `.prj` CRS support) and write Deflate-compressed GeoTIFFs. Preflight checks the selected variables, grid geometry, and coordinate reference systems.
- For repeated training, use a fixed seed to reproduce the sampling sequence. Bootstrap and subsampling draw different samples for successive replicates from that sequence.
- Choose a global output mode (`Continuous + Binary`, `Continuous only`, `Binary only`), continuous products (`mean.tif`, `stddev.tif`), optional `clamping.tif`, and binary threshold rules or custom thresholds. In `Binary only` mode, only 1-byte UInt8 channels are allocated and no Float32 continuous rasters are compressed or written.
- Hover over a term with a dashed underline to read its explanation. Training, post-training archiving/verification, and matrix projection all report compute-weighted live progress, smoothed ETA, and responsive uncapped log tailing.
- **Responsive Cancellation**: Clicking Cancel interrupts stateless commands immediately and sends a zero-overhead in-memory cancellation signal to active training/projection workers (including input audit, archiving, and block reads) while preserving committed checkpoints. If a stateful worker does not exit within 10 seconds, the button escalates to **Force terminate** to clean up the full child process tree.

## Outputs and recovery

Select an output root in the application. If the root is named `outputs`, the desktop application uses this layout:

```text
outputs/<species>/model/
outputs/<species>/projections/<scenario>/
outputs/.maxent-jobs/
```

The `.maxent-jobs` directory holds job state, logs, input records, and checkpoints. Keep the output root and original inputs to resume a job from the status area. Projection continues from committed blocks. An incomplete training stage starts again. File paths use species and scenario IDs, and the application can display scenario aliases separately.

## Build the package

Building from source requires Python 3.8+ and JDK 8+. Obtain the official FlatLaf 3.4.1 JAR and an Eclipse Temurin Windows x64 JRE ZIP. Pass the published SHA-256 digest for that JRE archive to the build script.

```powershell
py scripts/package_desktop.py --edition en --flatlaf-jar C:/deps/flatlaf-3.4.1.jar --runtime-zip C:/deps/OpenJDK21U-jre_x64_windows_hotspot.zip --runtime-sha256 $runtimeSha256
```

The command produces `dist/maxent-turbo-desktop-v2.2.0-windows-x64-en/` and `dist/maxent-turbo-desktop-v2.2.0-windows-x64-en.zip`. The build defaults to both language editions when `--edition` is omitted. Set `--output-directory` to stage and write both the unpacked editions and ZIPs to a different directory. The included `MANIFEST.sha256` records checksums of the packaged files. Use `--backend-jar` to supply a CLI JAR built from the current source.
