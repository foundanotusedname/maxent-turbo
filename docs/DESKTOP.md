# MaxEnt Turbo Desktop v2.0.5

Extract the English Windows x64 package and double-click `MaxEnt Turbo.bat`. The package includes its Java runtime and runs jobs locally. `bin\maxent.bat` also opens the desktop application when called without arguments. To list the command-line operations, run `bin\maxent.bat help`.

See the [CLI and SDK reference](CLI_REFERENCE.md) and the [threshold rules](THRESHOLD_RULES.md) for scripting and binary outputs.

## Workspaces

- **Model Training** lets you train from occurrence samples and optionally project the resulting models across scenarios. Automatic feature selection is enabled by default. Turn it off to choose feature classes manually.
- **Model Inference** accepts an archived model, a directory of legacy MaxEnt training results, or a standalone `.lambdas` file. Standalone weights support continuous outputs and custom numeric thresholds. Available threshold rules depend on the selected models, members, and output scale.
- Training and independent inference each expose projection parallelism and a memory budget. Independent inference imports only the weights, omission tables and threshold source needed for predictions from legacy results. The source reports stay in the original folder.
- Training accepts ASC, MXE, GRD, and BIL rasters or a background SWD CSV. Scenario projection reads GeoTIFF and MXE and writes GeoTIFF. Supply a same-named GeoTIFF or MXE for each shared static ASC layer used in projection. Preflight checks the selected variables, grid geometry, and coordinate reference systems.
- For repeated training, use a fixed seed to reproduce the sampling sequence. Bootstrap and subsampling draw different samples for successive replicates from that sequence.
- Binary output rules are off by default. For multiple model members, projection can write the mean and population standard deviation.
- Hover over a term with a dashed underline to read its explanation. Training reports the current stage and any available stage percentage. Projection reports overall progress and estimated time remaining once enough work has completed to estimate it.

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

The command produces `dist/maxent-turbo-desktop-v2.0.5-windows-x64-en/` and `dist/maxent-turbo-desktop-v2.0.5-windows-x64-en.zip`. The build defaults to both language editions when `--edition` is omitted. Set `--output-directory` to stage and write both the unpacked editions and ZIPs to a different directory. The included `MANIFEST.sha256` records checksums of the packaged files. Use `--backend-jar` to supply a CLI JAR built from the current source.
