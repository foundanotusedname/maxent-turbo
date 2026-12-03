# MaxEnt 2.0 命令行与集成接口

## 安装和运行

发布包的 `bin` 目录包含 Java 8 及以上版本可运行的 JAR，以及 Windows、Linux 和 macOS 启动入口。启动器优先使用 `JAVA_HOME/bin` 下的 Java，否则从 `PATH` 查找。

在发布包根目录打开 PowerShell。

```powershell
.\bin\maxent.bat help
.\bin\maxent.bat train-archive .\templates\train_archive_template.json
.\bin\maxent.bat preflight .\templates\matrix_project_template.json
.\bin\maxent.bat matrix-project .\templates\matrix_project_template.json --progress-events
```

在 Linux 或 macOS 上使用 `./bin/maxent`。

```sh
./bin/maxent help
./bin/maxent preflight ./templates/matrix_project_template.json
./bin/maxent matrix-project ./templates/matrix_project_template.json --progress-events
```

也可以直接运行 `java -jar bin/maxent-matrix.jar <command> <argument>`。模板中的路径使用 Windows 格式。运行前将请求文件里的输入和输出路径替换为本机的绝对路径。命令行的请求文件参数可使用相对于当前工作目录的路径。

## 命令

| 命令 | 参数 | 用途 |
| --- | --- | --- |
| `help` | 无 | 列出命令和退出码。 |
| `train-archive` | 训练请求 JSON | 用样点 CSV 和既有 MaxEnt 支持的环境栅格目录或背景 SWD CSV 训练，生成带阈值和诊断报告的模型包。默认 `outputgrids: false`（不生成 `.mxe` 预测图，所有空间栅格统一由 `matrix-project` 输出压缩 GeoTIFF）；可设 `skipInputAudit: true` 跳过源栅格全量 SHA-256 核验。 |
| `model-import` | 导入请求 JSON | 输入 `sourceDirectory`、`speciesId`、`outputDirectory`，打包已有训练目录。若设置 `includeDiagnostics: false`，只导入投影所需的权重、遗漏率表和阈值来源。单份模型也可通过 `lambdas` 与 `outputDirectory` 导入。 |
| `model-inspect` | 模型包目录 | 查看成员 ID、依赖变量、已归档阈值和诊断文件。 |
| `model-verify` | 模型包目录 | 校验归档清单和文件。 |
| `preflight` | 矩阵请求 JSON | 核对输入、模型和输出配置，返回诊断及资源估计。 |
| `matrix-plan` | 矩阵请求 JSON | 查看计划使用的图层、产品布局、输出块和内存。 |
| `matrix-project` | 矩阵请求 JSON | 运行矩阵投影并等待结果。可加 `--progress-events`。 |
| `submit` | 作业请求 JSON | 提交独立作业。矩阵作业用 `{"kind":"matrix-project","request":{...}}`，可加 `workerHeapMiB`。 |
| `status` | 作业输出目录 | 查询作业状态。 |
| `cancel` | 作业输出目录 | 请求作业在安全位置停止。 |
| `resume` | 作业输出目录 | 从可验证的持久化块继续。矩阵作业可加 `--progress-events`。 |
| `artifacts` | 作业输出目录 | 验证并列出最终产物。 |
| `cleanup` | 作业输出目录 | 清除已完成作业的中间检查点，保留最终产品。 |
| `train`、`project` | 相应请求 JSON | 既有后端的训练和投影入口。 |
| `inputs-prepare`、`batch` | 相应请求 JSON | 制备既有后端的共享输入，或在资源限制内运行批作业。 |

训练结果的 `models[].directory` 提供可直接传给矩阵请求 `models[].package` 的模型包路径。每组模型只需训练或导入一次。

## 矩阵请求

以 `templates/matrix_project_template.json` 为起点。

| 字段 | 内容 |
| --- | --- |
| `schemaVersion` | 固定为 `1`。 |
| `outputDirectory` | 新作业目录或同一份可恢复作业的输出目录。 |
| `outputLayout`、`productDirectory` | 默认 `scenario-first`。选择 `species-first` 时矩阵产品写入 `<productDirectory>/<species>/projections/<scenario>/`。省略 `productDirectory` 时使用作业目录。指定单独的绝对产品根时，作业日志、检查点与摘要仍存放在 `outputDirectory`。 |
| `scenarios` | 至少一个情景，每项通过 `id` 命名，`layers` 把变量名映射到 GeoTIFF（`.tif`/`.tiff`）、ASC（`.asc`）、GRD（`.grd`）、BIL（`.bil`）或 MXE（`.mxe`）文件。可选 `productIds` 数组按情景覆写要输出的顶层产品子集（如未来情景仅输出二值图，不分配也不写入连续浮点图）；省略时继承顶层全部产品。 |
| `models` | 至少一个模型，每项提供 `id`、`package`。省略 `members` 时使用归档内全部成员，也可给出 `["rep-0","rep-1"]` 之类的成员列表。 |
| `products` | 至少一个产品，每项提供 `id` 与 `kind`。产品类型可为 `continuous`、`binary`、`clamping`，聚合方式可为 `mean`、`std`、`member`。二值产品增加 `threshold`。 |
| `outputScale` | `cloglog`、`logistic`、`raw` 或 `cumulative`，默认 `cloglog`。 |
| `memoryBudgetMiB`、`parallelism` | 内存规划预算和计算并行度，默认 768 MiB 和 1。 |
| `inputVerification` | 默认 `blocks`（记录并核对各源压缩块摘要）；选择 `sha256` 追加整文件核验；选择 `none` 跳过源栅格内容哈希审计，仅核验元数据与时间戳。 |
| `sourceSealDirectory` | 可选的源摘要复用目录，对应已有作业结果的同名字段。 |
| `productProfile` | 默认 `native-float32`。既有 UInt16 科研管线可使用 `legacy-uint16`。 |

`id` 使用 ASCII 字母、数字、下划线、连字符和点，首字符为字母或数字，最长 128 个字符。同类 ID 按大小写不敏感的方式区分唯一性。变量名使用模型归档中记录的名称。一个情景内的栅格需要同网格，模型所需的每个变量都需绑定。MXE 缺少 CRS 信息时在情景声明 `epsg`。使用投影坐标系时同时设置 `projectedCrs: true`。情景可额外提供 `prior` 栅格。已有目录规范可通过 `legacyPath` 指定 `时期/情景/气候模型`。

每个产品的 `format` 为 `geotiff`，可省略。`codec` 可为 `deflate`、`lzw` 或 `none`，`deflate` 支持 `level` 设为 0 至 9。压缩产品可用 `predictor: 2` 处理整数，或用 `predictor: 3` 处理 Float32，默认 `1`。设置 `forceBigTiff: true` 可指定 BigTIFF。原生连续和 clamping 产品可设置 `noData`。只需二值地图时，`products` 可只列二值项。输出命名、阈值和 NoData 详见 [二值化阈值规则](THRESHOLD_RULES.zh-CN.md)。

## 预检

`preflight` 读取模型与栅格元数据，检查情景中声明的所有图层是否有相同的分辨率、长宽、边界与 EPSG，确认模型变量齐全，并评估内存预算和输出卷可用空间。适合在提交矩阵作业前运行。完整像元读取与源块核验在正式投影时进行。Java 嵌入调用可用 `density.backend.MatrixPreflight.check(request)`。

通过时响应的 `ok` 和 `result.ok` 均为 `true`。有阻塞诊断时，`result.diagnostics` 返回受影响的情景、变量或文件及修改建议，外层错误码为 `PREFLIGHT_FAILED`，退出码为 2。

| 报告字段 | 含义 |
| --- | --- |
| `diagnostics` | 预检诊断列表。每项提供 `severity`、`code`、`message` 和 `suggestion`，并按问题提供情景、层名或网格差异。 |
| `estimatedOutputBytes` | 依据网格、数据类型、布局和编解码方式计算的保守文件体积上限。 |
| `estimatedRequiredFreeBytes`、`usableSpaceBytes` | 新作业的空间上限估计及目标卷的实际可用空间。估计包含成品、检查点和输入摘要等工作文件。 |
| `peakPlannedBytes`、`workerHeapMiB` | 内存规划峰值和工作 JVM 的堆配置。 |
| `elapsedMillis` | 预检自身耗时。 |

实际产物体积取决于数据与压缩效果。请求问题导致无法规划时，先根据诊断修正请求，再读取资源估计。`elapsedMillis` 只计预检工作，命令总耗时还包含 JVM 启动。模型和图层数量以及存储延迟均影响用时。

## 流式进度

`matrix-project <request.json> --progress-events` 在标准输出写入 UTF-8 NDJSON，即每个事件为一行。计算过程中可以逐行读取，常规日志保留在标准错误或作业日志中。下列为一次成功任务的示例。

```jsonl
{"event":"task_start","total_scenarios":2,"total_models":4,"total_strips":100800}
{"event":"progress","scenario":"ssp245","completed_strips":50400,"percent":50.0,"mpixels_per_sec":21.4,"eta_seconds":12}
{"event":"scenario_complete","scenario":"ssp245","elapsed_seconds":24.5}
{"event":"task_complete","total_elapsed_seconds":50.2,"result":{"status":"completed"}}
{"ok":true,"command":"matrix-project","result":{"status":"completed"}}
```

| 事件 | 何时发出 |
| --- | --- |
| `task_start` | 计划确定后回传情景数、模型数和整个任务的输出块数。 |
| `progress` | 输出块推进后回传当前情景、整个任务累计进度和吞吐估计。 |
| `scenario_complete` | 一个情景的产物发布后。 |
| `task_complete` | 所有情景产物和结果发布后，附整个任务耗时及结果。 |
| `error` | 任务结束于错误时，带机器可读的 `code` 与 `message`。 |

同一个输出块包含该窗口的所有物种和产品。`completed_strips` 统计全部情景已持久化的输出块，含恢复时复用的块。`mpixels_per_sec` 按当前情景开始计算后新写入的逻辑像元数统计，每个模型在每个位置计一次，单位为百万像元每秒。还没有新写入的窗口时，`eta_seconds` 可为 `null`。

最后一行仍是常规命令结果，成功时含 `ok: true` 与 `result`，失败时含 `ok: false` 与 `error`。未启用进度标志时，标准输出只有这一行。CLI 退出码为 0（成功）、1（运行错误）、2（请求错误或预检未通过）、3（取消）。

Java 嵌入调用可用 `density.backend.MatrixProjection.plan(request)`、`MatrixProjection.run(request)` 或 `MatrixProjection.run(request, onProgress)`。回调类型为 `Consumer<Map<String,Object>>`，在调用线程同步通知，事件字段与 CLI 保持一致。

## 断点恢复

`resume <outputDirectory> --progress-events` 根据同一作业的记录恢复。保留整个输出目录及原模型和图层。需要更换输入、预测选项或产品时，为新请求选择新的输出目录。发布版使用 `matrix-4` 检查点格式。继续旧 `matrix-3` 作业时使用当时的 JAR。已有模型归档可供新版的新作业读取。

物种优先输出的恢复还需要保留对应的产品目录与所有 `.matrix-owner-*` 记录。其他作业不能覆盖已有归属的物种情景目录。训练可选 `progressSnapshots: true`，在当前尝试目录的 `training-progress.json` 提供阶段和可用的阶段百分比。

## Python SDK

在发布包根目录用 Python 3.9 或更高版本安装。

```sh
python -m pip install -e ./python
python -m pip install -e './python[rasterio]'
```

第一条安装基础 SDK。需要 `.to_rasterio()` 时使用第二条安装可选依赖。SDK 支持显式指定 `java_home`、`jar_path`。默认用 `JAVA_HOME` 或 `PATH` 查找 Java，发布包中的 JAR 会自动定位。也可通过 `MAXENT_MATRIX_JAR` 指定 JAR。

```python
from maxent_matrix import MatrixProjector

projector = MatrixProjector()
result = projector.run_streaming(
    "templates/matrix_project_template.json",
    on_progress=lambda event: print(event["event"]),
)
metadata = result.to_dict()
with result.to_rasterio("binary_p10", model_id="species-a", scenario_id="current") as dataset:
    suitability = dataset.read(1, masked=True)
```

`projector.run(request)` 阻塞返回结果。两个方法均可接收字典、Pydantic 模型或 JSON 文件路径。流式回调会收到标准事件字典。失败时 SDK 抛出 `MatrixError`，可读取 `code`、`returncode`、`stderr` 和 `details`。多个物种或情景具有相同 `product_id` 时，使用 `model_id`、`scenario_id` 唯一定位。R 和 GIS 工具可通过结果 `artifacts[].path` 直接打开 GeoTIFF。

## R 接口

在 R 中安装 `jsonlite` 和 `processx`。如需栅格访问，也安装 `terra`。然后在源码或 CLI 发行包根目录运行 `R CMD INSTALL r`。R 接口通过独立子进程调用后端 CLI 并流式解析 NDJSON 进度。

```r
library(maxentturbo)
maxent_help()
```

如需显式选择 JAR 或 Java，使用 `maxent_configure(jar_path = ..., java_home = ...)` 或设置 `MAXENT_MATRIX_JAR` / `MAXENT_JAVA_HOME`。`maxent_train()` 支持 CSV 路径及内存中的 `data.frame` / `sf` 点对象，支持 `skip_input_audit = TRUE` 跳过源栅格全量 SHA-256 核验，并配合 `maxent_options()` 配置固定随机种子（`randomseedvalue`）与训练参数；`maxent_scenario()` 支持自动扫描 GeoTIFF / ASC / GRD / BIL / MXE 目录与 `SpatRaster`，并可通过 `product_ids` 按情景指定输出产物子集；`maxent_matrix_request()` 支持 `input_verification = "none"` 跳过源栅格审计。安装可选依赖 `terra` 后，可用 `maxent_rast()`、`maxent_rasters(..., stack = TRUE)` 打开投影结果，用 `maxent_artifact_table()` 和 `maxent_binary_products()` 汇总产物与阈值统计。异步作业支持 `maxent_submit()`、`maxent_wait()`、`maxent_result()`、`maxent_cancel()`、`maxent_resume()`、`maxent_artifacts()` 与 `maxent_cleanup()`，并覆盖 `maxent_inputs_prepare()`、`maxent_project_single()` 和 `maxent_batch()`。完整示例见 [R 接口指南](../r/README.md)。

## 从源码构建发布包

在源码根目录运行 `python scripts/package_matrix_release.py`。构建需要 Python 3.9 或更高版本及 JDK 8 或更高版本。已有 CLI JAR 可通过 `--jar` 直接打包。输出为 `dist/maxent-turbo-cli-v2.1.0/` 及同名 ZIP。包内 `MANIFEST.sha256` 记录各文件的 SHA-256，ZIP 保存 POSIX 启动器的可执行权限。
