# MaxEnt Turbo (`maxent-turbo`)

[English](README.md) · [版本发布](https://github.com/foundanotusedname/maxent-turbo/releases) · [CI 状态](https://github.com/foundanotusedname/maxent-turbo/actions/workflows/ci.yml)

**MaxEnt Turbo** 是一款兼容 **Maxent 3.4.4** 的高性能物种分布建模（SDM）引擎与多接口工具套件。本项目基于 Maxent 3.4.4 独立重构衍生（MIT 许可证，*与原版 Maxent 作者无隶属关系*），在保持与官方 Maxent 3.4.4 **严格数值等价**的前提下，实现**模型训练最高超 11 倍提速（实测 6.6×–11.2×）**，以及**多物种 GeoTIFF 矩阵投影较传统串行 GeoTIFF/ASC 管线最高 36.5 倍提速**，并在有界内存、免 GDAL 的条件下支持直接阈值二值化，提供开箱即用的 Windows 桌面端、JSON/NDJSON CLI、Python SDK 与 R 接口。

## 软件功能概览

### 1. 高速、数值等价的模型训练与诊断
- **低分配特征计算与单变量指标共享**：消除特征生成热循环中的临时对象分配并跨模型复用单变量指标，大幅降低训练期 JVM GC 开销；在原版确定性模式下，产出与官方 Maxent 3.4.4 逐字节一致的结果（`.lambdas`、`_omission.csv`、`_samplePredictions.csv`、`_sampleAverages.csv`、`maxentResults.csv`、`plots/*.dat` 与 `plots/*.png`）。
- **扁平化多核训练调度**：采用物种/折级扁平优先级队列与模型内并行协同计算，消除嵌套折间阻塞，在主训练、刀切法与响应曲线阶段充分释放多核 CPU 算力。
- **训练与出图解耦、诊断项按需开关**：训练阶段默认关闭旧内核 `.mxe` 栅格写出（`outputgrids=false`），输出结构化的可复用模型包（`.lambdas`、`model.json`、归档阈值表与统计诊断）；支持按需独立开关刀切法检验（Jackknife）、响应曲线与诊断图表，并提供按计算量加权的进度与平滑 ETA 估计。
- **确定性随机种子**：在原版确定性模式（单次运行、留出法与交叉验证、`randomseed=false`）下与官方 Maxent 3.4.4 保持字节级一致，并将固定种子（`randomseedvalue`）的可复现抽样扩展至 `bootstrap` 与 `subsample` 重复实验。

### 2. 多情景 GeoTIFF 矩阵投影与直接二值化
- **纯 Java 原生栅格读写（无需 GDAL/JNI）**：直接使用 Java 8+ 字节码流式读取 GeoTIFF / BigTIFF（`> 4 GiB`，支持未压缩、Deflate 含预测器 1/2/3 与 LZW，兼容 Chunky 与单波段 Planar 布局），并原生透明支持 `.asc`、`.grd`、`.bil`（含 `.prj` 坐标系）与 `.mxe` 输入，统一写出 ArcGIS/QGIS 直接可读的 Deflate 压缩 GeoTIFF（见[支持格式与限制](docs/KNOWN_LIMITATIONS.md#5-pure-java-geotiff-codec-scope)）。
- **跨物种共享解码与有界内存**：同一情景的环境栅格条带在内存中仅解码一次，在显式 `memoryBudgetMiB` 内存上限内跨全部物种与重复成员复用解压数据与联合 NoData 掩膜，并结合数组结构体（SoA）编译预测内核、双缓冲读写与并行分块压缩提升吞吐。
- **内存内直接多阈值二值化**：在投影遍历期间直接完成适生/非适生分类，无需先落盘中间 Float32 或 ASC 栅格，也无需外部 GIS/R/Python 二次阈值分割。支持单次遍历同时输出多套阈值规则（`p10`、`maxss`、`mtp`、`eqss` 或自定义数值阈值）及可选连续图（`mean`、`std`、`member`、`clamping`），自动按输出尺度（`cloglog`、`logistic`、`raw`、`cumulative`）匹配归档阈值，支持 UInt8（`0/1/255`）与兼容旧流程的 UInt16（`0/10000/65535`）两种格式，并支持按情景覆写产物集合——包括仅分配 1 字节 UInt8 通道、零 Float32 写盘的**纯二值**情景（见[阈值规则说明](docs/THRESHOLD_RULES.zh-CN.md)）。

### 3. 独立模型推理、断点续算与多接口生态
- **独立推理与历史模型迁移**：无需重新训练即可直接加载模型归档包，或通过 `model-import` 导入已有 Maxent 3.4.4 输出目录与独立 `.lambdas` 权重文件，投影至任意新环境情景。
- **分块级断点续算与秒级取消**：按窗口落盘检查点，并支持基于块级或整文件 SHA-256 的输入核验，作业意外中断后可从已提交块无损续算；内置低开销内存取消机制，覆盖审计、归档、读块与调度各阶段，并在 Windows 下支持整棵子进程树清理。
- **四大接口共用同一套计算引擎**：
  - **Windows 桌面端（中 / 英文便携包）**：Windows x64 免安装便携包，内置 OpenJDK 21 运行时并自适应高分屏，涵盖模型训练、栅格目录自动联动加入 `current` 情景、情景独立勾选与输出模式覆写（`连续 + 二值` / `仅连续` / `仅二值`）、独立推理、预检、实时 ETA/日志流与强制终止清理（见[桌面端指南](docs/DESKTOP.zh-CN.md)）。
  - **命令行 CLI（`bin/maxent` 与 `bin/maxent.bat`）**：提供标准 UTF-8 JSON/NDJSON 输出与规范退出码（`0`/`1`/`2`/`3`），涵盖 `train-archive`、`model-import`、`model-inspect`、`model-verify`、`preflight`、`matrix-plan`、`matrix-project`、`submit`、`status`、`cancel`、`resume`、`artifacts`、`cleanup`，并保留 `density.Project` 类调用兼容（见 [CLI 与 SDK 参考](docs/CLI_REFERENCE.zh-CN.md)）。
  - **Python SDK（`maxent-matrix`）**：支持以字典、Pydantic 模型或 JSON 文件提交矩阵投影任务，提供流式 NDJSON 进度回调与 `.to_rasterio()` 直接读写（见 [python/](python/)）。
  - **R 接口（`maxentturbo`）**：无需 `rJava` 的进程隔离封装，支持模型训练、导入与核验、矩阵投影、异步作业管理、`sf` 样点输入及 `terra::SpatRaster` 原生互操作（见 [R 接口指南](r/README.md)）。

## 精度保证与性能实测

### 数值一致性与可复现性
- **训练阶段 vs. 官方 Maxent 3.4.4**：在原版确定性模式下，`.lambdas`、`_omission.csv`、`_samplePredictions.csv`、`_sampleAverages.csv`、`maxentResults.csv`、`plots/*.dat` 及 `plots/*.png` 与官方 Maxent 3.4.4 **100% SHA-256 逐字节一致**（经单折、5 折交叉验证、4 物种 × 3 折交叉验证及 CI 6 组固定种子回归用例验证）。
- **投影阶段 vs. 官方 Maxent 3.4.4**：同格式 `.asc` 与 `.mxe` 产物与官方保持相同 SHA-256 文件哈希；GeoTIFF 产物（官方 3.4.4 不原生输出 GeoTIFF）与官方 3.4.4 预测值相比 **float32 逐位 0 差异、NoData 掩膜 0 差异**（经真实物种 `8400×8400` 网格 3,483 万有效像元核验，以及 CI 中 4 种输出尺度 + 50 组随机模型相对官方 3.4.4 与独立 NumPy 参考实现的双重验证）。
- **跨平台与断点续算确定性**：Windows 与 Ubuntu（Java 8 / 21）、不同线程数与内存预算下的预测组合摘要完全一致；**30/30 次**随机强制中止恢复测试（`512×12288` 网格、48 块、2 模型 × 2 产物）续算结果与连续运行 SHA-256 完全相同。

### 性能基准摘要

#### 模型训练（与官方 Maxent 3.4.4 同条件直测）
测试环境：8 核 / 16 线程 Windows 工作站，12 个环境变量，SWD 背景点，OpenJDK 21：

| 训练负载 | 官方 Maxent 3.4.4 | MaxEnt Turbo | 加速比 | 一致性核验 |
| --- | ---: | ---: | ---: | --- |
| 1 物种 × 1 折，完整诊断（1 线程） | `265.0 秒` | **`33.8 秒`** | **7.8×** | 100% SHA-256（`.lambdas`、CSV、24/24 `.dat`、53/53 `.png`） |
| 1 物种 × 5 折交叉验证，完整诊断（8 线程） | `232.5 秒`（均值 `4.4/8` 核） | **`35.0 秒`**（均值 `8.15/8` 核） | **6.6×** | 100% SHA-256（5/5 `.lambdas`、CSV、144/144 `.dat`、318/318 `.png`） |
| 4 物种 × 3 折交叉验证，快速模式（8 线程，关闭诊断） | `138.2 秒` | **`12.4 秒`** | **11.2×** | 100% SHA-256（12/12 `.lambdas`、CSV、`maxentResults.csv`） |

#### 矩阵投影与有界内存扩展性
测试环境：8 核 / 16 线程 Windows 工作站（完整记录见 [工作站实测 JSON](docs/projection-benchmark-workstation.json) · [四物种对照报告](docs/performance-bounded.zh-CN.md) · [矩阵投影报告](docs/performance-matrix.zh-CN.md)）：

| 投影负载 | 对照基线 / 内存预算 | MaxEnt Turbo | 实测结果 |
| --- | --- | ---: | --- |
| **4 物种 × 3 折多物种投影**（`8400×8400`，12 层，8 核；mean + std + binary UInt16 GeoTIFF） | 传统串行 GeoTIFF→ASC→Maxent 3.4.4→UInt16 GeoTIFF 管线（`4,568 秒`） | **`125 秒`**（峰值 `< 768 MiB`） | 投影环节提速 **36.5×**（含模型封存 **29.2×**）；12/12 张图逐像元与掩膜完全一致 |
| **64 物种 × 3 折共享情景投影**（`8400×8400`，12 层，8 核；128 张 GeoTIFF） | `768 MiB` 内存预算 | **`14 分 19 秒`**（峰值 RSS `691 MiB`） | 64 物种仅解码 1 遍环境条带（16 物种测试中压缩源读取量较独立作业减少 **93.8%**） |
| **全球 30 角秒网格有界内存测试**（`43200×21600`，9.33 亿像元，2 层合成 Deflate 栅格，4 核；2 张 GeoTIFF） | `512 MiB` 内存预算 | **`2 分 16 秒`**（峰值 RSS `488 MiB`） | 在 `512 MiB` 预算内稳定完成；`512`–`3072 MiB` 各预算输出 SHA-256 完全一致 |

> 上述 `8400×8400` 与 `43200×21600` 矩阵投影数据采自上方归档的工作站基准记录（录制于后续并行压缩与 SoA 投影内核优化之前，属保守基线）。

## 快速开始

从 [GitHub Releases](https://github.com/foundanotusedname/maxent-turbo/releases) 下载对应发行包。

| 发行包 / 接口 | 运行要求 | 自动验证环境 |
| --- | --- | --- |
| 桌面端便携包（`zh-CN` / `en`） | Windows x64（内置 OpenJDK 21） | 发布前校验包清单完整性与启动 |
| 命令行发行包（`maxent-turbo-cli-v*.zip`） | Java 8+，附 Windows 与 POSIX 启动脚本 | Windows 与 Ubuntu（Java 8、21） |
| Python SDK（`maxent-matrix`） | Python 3.9+ 与 Java 8+ | Windows 与 Ubuntu（Python 3.12） |
| R 接口（`maxentturbo`） | R 4.0+ 与 Java 8+ | Windows 与 Ubuntu（Java 21） |

### 桌面端（Windows x64）

解压便携包后直接双击根目录的 `MaxEnt Turbo.bat` 即可启动，无需额外安装 Java。

### 命令行（预检 + 矩阵投影）

解压 CLI 发行包，确保 `java` 在 `PATH` 中（或已设置 `JAVA_HOME`）后运行：

```powershell
# Windows
.\bin\maxent.bat preflight templates\matrix_project_template.json
.\bin\maxent.bat matrix-project templates\matrix_project_template.json --progress-events
```

```sh
# Linux / POSIX
sh bin/maxent preflight templates/matrix_project_template.json
sh bin/maxent matrix-project templates/matrix_project_template.json --progress-events
```

### Python SDK（`maxent-matrix`）

```bash
python -m pip install "./python[rasterio]"
```

```python
from maxent_matrix import MatrixProjector

projector = MatrixProjector(jar_path="bin/maxent-matrix.jar")
result = projector.run_streaming(
    "templates/matrix_project_template.json",
    on_progress=lambda ev: print(ev["event"], ev.get("percent")),
)
with result.to_rasterio("binary_p10", model_id="species-a", scenario_id="current") as ds:
    suitable_mask = ds.read(1, masked=True)
```

### R 接口（`maxentturbo`）

```r
install.packages(c("jsonlite", "processx", "terra"))
```

```sh
R CMD INSTALL r
```

```r
library(maxentturbo)

maxent_configure(jar_path = "bin/maxent-matrix.jar")
request <- maxent_matrix_request(
  output_directory = "jobs/matrix",
  scenarios = list(maxent_scenario("ssp245", c(bio01 = "data/ssp245/bio01.tif", bio12 = "data/ssp245/bio12.tif"))),
  models = list(maxent_model("species-a", "models/species-a")),
  products = list(
    maxent_product("binary_p10", "binary", statistic = "mean", threshold = "p10")
  ),
  parallelism = 4
)
maxent_preflight(request, strict = TRUE)
result <- maxent_project(request, on_progress = TRUE)
maxent_binary_products(result)
```

### 从源码构建

环境要求：**Python 3.9+** 与 **JDK 8+**（编译目标为 Java 8 字节码，无需下载 Maven/Gradle 外部依赖）：

```powershell
# 1. 构建矩阵后端 CLI JAR
python scripts/build.py --output build/matrix-release --main-class density.backend.BackendCli --artifact build/maxent-matrix.jar

# 2. 验证命令行入口
java -jar build/maxent-matrix.jar help

# 3. 打包便携发行包（CLI + Python SDK + R 接口，可选）
python scripts/package_matrix_release.py --jar build/maxent-matrix.jar
```

若 `javac` 或 `java` 不在 `PATH` 中，可通过 `--javac` 与 `--java` 显式指定路径。完整的 Java、Python、R 及位级一致校验流程见 [贡献指南](CONTRIBUTING.md)。

## 文档索引

- [桌面端中文文档](docs/DESKTOP.zh-CN.md) · [Desktop Guide (English)](docs/DESKTOP.md)
- [CLI 与 SDK 接口](docs/CLI_REFERENCE.zh-CN.md) · [English Reference](docs/CLI_REFERENCE.md)
- [阈值规则说明](docs/THRESHOLD_RULES.zh-CN.md) · [Threshold Rules (English)](docs/THRESHOLD_RULES.md)
- [R 接口指南 (`maxentturbo`)](r/README.md)
- [模型归档与 GeoTIFF 矩阵投影](docs/matrix-projection.zh-CN.md)
- [性能实测报告：矩阵投影](docs/performance-matrix.zh-CN.md) · [四物种对照](docs/performance-bounded.zh-CN.md) · [完整网格复测](docs/performance-real-grid.zh-CN.md)
- [已知限制与边界说明](docs/KNOWN_LIMITATIONS.md)
- [贡献指南](CONTRIBUTING.md)

## 许可协议、来源与引用

- **开源协议**：本项目基于 MIT 许可证发布（见 [LICENSE.md](LICENSE.md)），第三方库与桌面版随附运行时许可说明见 [license-summary.txt](license-summary.txt) 与 [license-3rd-party.txt](license-3rd-party.txt)。
- **上游参考基线**：未修改的 Maxent 3.4.4 源码快照保留于 [upstream/Maxent/](upstream/Maxent/)（提交 `963d0114e05a39f92f832dfbe800c22442d9d8a6`，详情见 [upstream/provenance.json](upstream/provenance.json)），仅作溯源与逐字节回归对照基准。
- **学术引用**：如果在科研论文中使用 MaxEnt Turbo，请同时引用本仓库（[CITATION.cff](CITATION.cff)）与 Maxent 原始文献：
  - Phillips, S. J., Anderson, R. P., & Schapire, R. E. (2006). Maximum entropy modeling of species geographic distributions. *Ecological Modelling*, 190(3–4), 231–259.
  - Phillips, S. J., Anderson, R. P., Dudík, M., Schapire, R. E., & Blair, M. E. (2017). Opening the black box: an open-source release of Maxent. *Ecography*, 40(7), 887–893.
