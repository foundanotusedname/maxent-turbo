# Offline build and validation

Run commands from the workspace root. Python 3.8+ and a JDK 8+ are sufficient; no Maven, Gradle, dependency download, or system installation is needed. Use `python` instead of `py` outside Windows. The build accepts `--javac` and `--java`, or uses `JDK_HOME` / `JAVA_HOME`, PATH, a workspace `.tools/*/bin` directory, and the existing local JetBrains JBR fallback. These settings affect only the child processes.

```powershell
py scripts/build.py --output build/backend --main-class density.backend.BackendCli --artifact build/maxent-backend.jar --tests density.backend.ModelBundleTest density.PreparedInputsTest density.ResumableProjectionTest density.backend.BackendCliTest density.AsciiWriterTest density.ScientificFormatterTest density.ProjectionKernelTest density.RasterIoTest
py scripts/build.py --output build/backend-engine --artifact build/maxent-engine.jar
```

The build compiles the selected production sources, regenerates `density.Params` from `density/parameters.csv`, and generates `density/help.html`. It packages `parameters.csv`, `helpExplain.html`, generated help, six GNU getopt message bundles, and all three license files. `Params.java` in the source tree is preserved. JDK 9+ uses `--release 8` and JDK 8 uses `-source 8 -target 8`. Every compiled class targets Java 8 class version 52. Tests are dependency-free Java main programs.

The development machine uses JetBrains `javac 21.0.6` (`JBR-21.0.6+8-631.39-jcef`) to compile and Oracle JRE `1.8.0_481` to run. The compiler path and runtime, per-source SHA-256 values, generated parameter hash, test output, and resulting JAR hash are in `build/backend/build-report.json`. Bitwise reproduction uses the same source, resources, Python compression runtime, and compiler. ZIP entries are sorted, with timestamps fixed at 1980-01-01 and fixed entry modes. The report records local absolute paths separately from the JAR.

To check reproducibility without overwriting the tested build:

```powershell
py scripts/build.py --output build/backend-repro --main-class density.backend.BackendCli
Get-FileHash build/backend/maxent.jar,build/backend-repro/maxent.jar -Algorithm SHA256
java -jar build/maxent-backend.jar help
```

The original direct-package copy contained 154 sources. Seven required `ptolemy/gui` and `ptolemy/util` dependency sources were then copied unchanged, giving a 161-source baseline. The optimized prediction kernel adds one source. Unused `ptolemy/plot/plotml` and servlet applications are excluded, as they require libraries not present in this distribution and are not used by Maxent.

## Original-source oracle

The pristine upstream snapshot does not compile as committed: `Extractor.Rc` stores `double[]`, but four background storage sites use `float[]`. The baseline build applies an explicit temporary overlay with only those four sites aligned to `double[]`. It never changes `upstream/Maxent`. The source workspace contains the identical necessary repair.

```powershell
py scripts/build.py --source upstream/Maxent --output build/original --repair-upstream-extractor
```

Release-bytecode evidence supports this repair: `Extractor$Rc.vals` is `[D`, its constructor takes a double array, and `Extractor$1.val$vals` is `[[D`. The repaired background arrays store values already returned as floats by `Grid.eval`, so this does not add precision to the raster input. Tiny SWD and raster training are also compared against the unmodified release JAR: lambdas, sample predictions, and omission tables must be byte-identical.

## Exact regression

```powershell
py scripts/regression.py --optimized build/maxent-engine.jar --output analysis/backend/regression-local
```

The driver creates the supplied output directory and records every command, stdout, stderr, JAR hash, and comparison in `report.json`. It runs each case against the unmodified release JAR, the rebuilt original-source oracle, and the optimized JAR. It compares all output bytes, allowing only the `Created=` timestamp in GRD text headers to differ. Binary data, dimensions, extrema, NODATA, and CSV/ASC formatting use byte-level comparisons.

Coverage includes ASC/MXE/GRD/BIL inputs; ASC/MXE/GRD/BIL/CSV outputs; CSV input; raw/logistic/cloglog/cumulative transforms; combinations of clamping, minimum clamping, fading, and disabled extrapolation; both presence and absence of the clamping output grid; edge/out-of-range values; categorical, quadratic, hinge, reverse hinge, product, threshold and polyhedral features; and a zero-weight-only variable with NODATA. `CompatibilityProbe` compares 180 `Evaluate.getParams()` mutations and 640 direct `Project` mutations at `Float.floatToIntBits`, including construction-captured flags and mutable exponent/entropy/prior distribution. `ProjectionOracleReview` independently hashes 8,256 cases, including infinity boundaries and direct feature evaluations used by Explain.

For separate runs of the two output modes:

```powershell
py scripts/regression.py --optimized build/maxent-engine.jar --output analysis/backend/regression-with-clamp --clamp-output yes
py scripts/regression.py --optimized build/maxent-engine.jar --output analysis/backend/regression-without-clamp --clamp-output no --skip-training
```

## Standalone projection benchmark

```powershell
py scripts/benchmark.py --optimized build/maxent-engine.jar --repeats 3
```

Only projection of the committed inference model onto deterministic 512×512 fixtures is timed. The script generates fixtures inside its result directory: `v1 = 8.25*c/511 + 1.1*(1-r/511)` and `v2 = 12.1*(1-r/511)^2 + 3.3*c/511`, rounded to five decimals before writing ASC and little-endian float BIL. ASC and BIL data bytes match the historical benchmark inputs. No training, plots, pictures, or diagnostic generation is included. Each case has one excluded warmup per variant and then three alternating original/optimized pairs. Every timed invocation uses a fresh JVM with `-Xms32m -Xmx256m`; elapsed time includes startup and output I/O. The original-source and optimized JARs use the same compiler and runtime. Run on an otherwise idle machine.

`Project` automatically caches ASC inputs as MXE during the excluded warmup. The `asc-clamp`, `asc-no-clamp`, `mxe-clamp`, and `grd-clamp` labels identify the output format; these measured cases read that MXE cache. BIL input cases bypass the cache and read BIL directly. These timings do not isolate raw ASC parsing.

The benchmark requires a Java 8 runtime for its GC flags; it checks the runtime before starting. Use `--java` to select a Java 8 executable when the default Java is newer. It resolves `java.home/bin/java` and launches the actual JVM directly so OS counters do not measure an Oracle PATH wrapper. The build and regression drivers support Java 8 or newer. The benchmark report contains all commands, individual measurements, medians, output hashes, GC logs, and CPU/peak working set measurements. On Windows the Python standard-library monitor reads `GetProcessMemoryInfo.PeakWorkingSetSize` and `GetProcessTimes` through the retained process handle every 10 ms, including a final read after exit; no `psutil` install is needed. GC pause totals come from Java 8 GC logs. Six separate HPROF profiles sample ASC output, BIL input and GRD output with 5 ms intervals; their instrumented elapsed times are excluded from benchmark medians. HPROF requires a Java 8 runtime with its `hprof` agent; `--skip-profiles` disables these separate profiles while retaining the Java 8 requirement for timings.

## Development delivery package

```powershell
py scripts/package.py
```

The packaging script collects the accepted JAR, patch, source/tests/resources, offline scripts, original distribution, upstream source snapshot, build reports, historical analysis, and complete final regression/benchmark directories. It excludes obsolete round-one runs, toolchain installations, transient class trees, and Python caches. It checks the accepted JAR hash, gives ZIP entries fixed metadata, and verifies every archived file against the included `MANIFEST.sha256` before publishing `build/delivery/maxent-round1-development.zip`. `build/delivery/SHA256SUMS` records the JAR, patch, and ZIP hashes. The manifest excludes itself; the external checksum list is generated after the ZIP and is not contained in it. Documentation links to that external list refer to the delivery workspace. Only the same frozen inputs and compression runtime are expected to produce the same ZIP.

Unzip into a new directory and run the build commands above from that directory. The package preserves reports' original machine paths for provenance; new runs record the current paths. No installed JDK/JRE is included. Packaging uses the named final evidence directories; rebuilding or remeasuring does not silently replace that accepted evidence.
