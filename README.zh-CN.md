# MaxEnt Turbo (`maxent-turbo`)

[English](README.md) · [下载 v2.2.0](https://github.com/foundanotusedname/maxent-turbo/releases/tag/v2.2.0)

**MaxEnt Turbo (v2.2.0)** 是一款面向物种分布建模（SDM）的高性能 GeoTIFF 矩阵投影引擎与多接口工具套件，在有界内存和无需 GDAL 的前提下，可将多物种投影并直接按阈值二值化，速度较官方 **Maxent 3.4.4** 提升可达 **36.5 倍**且保持输出文件相同哈希。本项目基于未修改的 Maxent 3.4.4 统计求解器独立衍生（MIT 许可证，*与原版作者无隶属关系*），提供开箱即用的 Windows 桌面端、CLI、Python SDK 与 R 接口。

## v2.2.0 核心升级

- **零分配无损训练引擎（较官方 3.4.4 提速 6.6×–11.2×）**：消除 `SortedFeatureGenerator` / `ThrFeatureGenerator` / `HingeFeatureGenerator` 热循环中的临时对象分配并跨模型复用单变量指标（`SharedOneVarMetrics`），将 GC 回收总量骤降 **73×–231×**（单线程完整诊断 `153.3 GiB` → `0.66 GiB`，较官方提速 **7.83×**；4 物种 × 3 折快速模式较官方提速 **11.15×**、较 v2.1.0 提速 **3.22×**），同时保持 `.lambdas`、CSV、`plots/*.dat` 与 `plots/*.png` **100% SHA-256 逐字节一致**。
- **扁平化多核训练调度（8 核利用率由 ~50% 提升至 ~100%）**：以物种级扁平优先级调度队列、模型内 `ForkJoinPool` 协同计算以及统一的 `replicatedProfiles` 线程池替代旧版嵌套栅栏等待，将 8 核平均核心占用率提升至 `8.17/8`，4 物种 × 3 折完整诊断耗时较 v2.1.0 缩短 **6.42×**（`490.4 s` → `76.4 s`）。
- **计算量加权进度、首波校准平滑 ETA 与诊断项独立开关**：训练进度按主训练/刀切法/响应曲线实际算力加权统计，引入首波并发完成后再锁定 EMA 速率的预热机制（消除 ETA 初期虚高与回跳），并在桌面端开放刀切法检验、响应曲线、诊断图表的独立开关。
- **SoA 投影内核与双缓冲条带流水线**：矩阵投影引入数组结构体编译内核（`CompiledBufferProgram`）与双缓冲条带解码/并行压缩调度，在 `3000×3000` 多情景 4 物种 × 3 折基准上较 v2.1.0 再提速 **1.30×**（`34.7 s` → `26.6 s`），`16/16` GeoTIFF 保持 SHA-256 与 0 比特像元完全一致。
- **并发安全与内存即时释放加固**：修复多线程日志/正则化格式化竞态与 `PlotBox` 静态调色板共享竞态，并在主模型与贡献度计算完成后立即释放 `FeaturedSpace` 优化期缓存。

## 性能实测

| 全流程实测场景 | 官方 Maxent 3.4.4 | MaxEnt Turbo（v2.0.5 基准） | 提升效果 |
| --- | ---: | ---: | --- |
| **4 物种批量建模 + 投影 + 直接二值化**（4 物种 × 3 折交叉验证，`8400×8400` 12 层气候栅格，8 核；均值 + P10 二值图） | `22 分 5 秒`（`1,325 秒`，峰值 `1,832 MiB` 内存） | **`3 分 55 秒`**（`235 秒`：建模 `180 秒` + 投影 `55 秒`，峰值 `723 MiB` 内存） | **全流程提速 5.6 倍**（仅投影与导出 **21.9 倍**）；**峰值内存降为 1/2.5**；12/12 模型权重哈希与 8/8 GeoTIFF 逐位 0 差异 |
| **4 物种批量建模 + 纯二值直出模式**（跳过连续图，直接输出 4 张 P10 二值 GeoTIFF） | `22 分 5 秒`（`1,325 秒`） | **`3 分 35 秒`**（`215 秒`：建模 `180 秒` + 直出二值 `35 秒`，峰值 `723 MiB` 内存） | **全流程提速 6.2 倍**（仅投影与二值化 **34.0 倍**）；4 张 Deflate L6 二值 GeoTIFF 总计仅 **1.57 MiB**（均值约 `413 KB`/张） |
| **10 物种 × 双情景全流程（批量建模 + 当前/未来投影与二值化）**（30 个模型、40 张 GeoTIFF，`8400×8400` 12 层，8 核） | — | **`11 分 1 秒`**（`661 秒`：建模 `433 秒` + 双情景投影 `228 秒`，峰值 `758 MiB` 内存） | 一条流程连续完成 10 物种建模与 20 张连续图 + 20 张二值图产出，峰值内存全程低于 **760 MiB** |
| **全球 1 公里网格（9.33 亿像元）与断电续算**（`43200×21600`，4 核） | — | **`2 分 16 秒`**（峰值 `488 MiB` 内存） | **512 MiB** 内存预算内稳定完成；**30/30 次**强制中止后均无损续算、输出哈希完全一致 |

> **零偏差精度与多物种投影扩展性**：训练模型与投影栅格均与官方 Maxent 3.4.4 保持严格一致（12/12 `.lambdas` SHA-256 相同、3,483 万有效像元及 50 组随机模型 `0` 比特差异、6/6 固定种子训练逐字节一致、Windows/Linux CI 摘要一致）。单独在多物种投影阶段，Turbo 较传统串行流程提速可达 **36.5 倍**（含封存 **29.2 倍**），并在 **14 分 19 秒**内以 `691 MiB` 内存完成 **64 物种（128 张 GeoTIFF）**投影（16 物种测试中源栅格读取减少 **93.8%**）。详细实测记录：[工作站实测 JSON](docs/projection-benchmark-workstation.json) · [矩阵投影报告](docs/performance-matrix.zh-CN.md) · [四物种对照报告](docs/performance-bounded.zh-CN.md)。

## 核心特性

### 高性能矩阵投影与直接二值化

- **直接多阈值二值化（Direct Binarization）**：投影计算期间在内存中直接完成适生/非适生二值划分，无需先落盘 Float32/ASC 中间栅格或再借助 GIS/R/Python 二次阈值分割。支持**纯二值模式**（相比官方 ASC 最高提速 **9.4×**，`8400×8400` Byte 产物经 Deflate L6 压缩 **99.3%** 仅 `464,620 字节`），也支持在单次遍历中同时输出多套阈值二值图（`p10`、`maxss`、`mtp`、`eqss` 或固定数值阈值）及可选连续图（`mean`、`std`、`member`、`clamping`）。引擎会自动按当前 `outputScale`（`cloglog`、`logistic`、`raw`、`cumulative`）解析归档 `maxentResults.csv` 中的对应阈值，写出 UInt8（`0/1/255`）或兼容传统的 UInt16（`0/10000/65535`）GeoTIFF，并在 `matrix.json` 中记录精确的 `threshold_value` 与 `suitable_cells` 像元统计（见[阈值规则说明](docs/THRESHOLD_RULES.zh-CN.md)）。
- **纯 Java 原生 GeoTIFF / BigTIFF 与传统栅格读写**：直接以 Java 8+ 字节码流式读取未压缩、Deflate（含预测器 2/3）与 LZW 压缩的 GeoTIFF / BigTIFF（`> 4 GiB`，兼容 Chunky 与单波段 Planar 布局），并原生透明支持 `.mxe`、`.asc`、`.grd`、`.bil`（含 `.prj` 坐标系）输入，统一写出 ArcGIS/QGIS 原生可读的 Deflate GeoTIFF，无需安装 GDAL/JNI（见[支持格式说明](docs/KNOWN_LIMITATIONS.md#5-pure-java-geotiff-codec-scope)）。
- **跨物种共享解码、双缓冲与有界内存**：每个情景的环境栅格条带仅解码一次，在 `memoryBudgetMiB` 预算内跨物种与重复成员复用解压块及联合 NoData 掩膜，并以双缓冲与并行分块压缩跑满多核。

### 多接口生态与桌面端

- **桌面端 (`MaxEnt Turbo GUI v2.2.0`)**：Windows x64 便携包内置 OpenJDK 21 运行时并自适应高分屏，支持无 `.mxe` 训练流程、刀切法/响应曲线/图表独立开关、加权平滑 ETA、训练目录自动联动加入 `current` 情景、情景独立勾选与输出模式覆写（`连续 + 二值` / `仅连续` / `仅二值`）、独立模型推理、预检、可选跳过源栅格审计、无卡顿实时日志与进程树级取消清理（见[桌面端指南](docs/DESKTOP.zh-CN.md)）。
- **JSON / NDJSON CLI**（`bin/maxent` 与 `bin/maxent.bat`）：提供 `train-archive`、`model-import`、`preflight`、`matrix-plan`、`matrix-project --progress-events`、`submit`、`status`、`cancel`、`resume`、`artifacts`，并兼容原版 `density.Project`（见 [CLI 与 SDK 接口](docs/CLI_REFERENCE.zh-CN.md)）。
- **Python SDK (`maxent-matrix`)**：提供类型化请求、流式 NDJSON 进度回调及 `.to_rasterio()` 直接互操作（见 [python/](python/)）。
- **R 接口 (`maxentturbo`)**：无需 `rJava` 的进程隔离封装，支持模型训练、矩阵投影、持久化作业、`sf` 样点输入及 `terra::SpatRaster` 原生读写（见 [R 接口指南](r/README.md)）。

### 独立推理、可复现与断点容错

- **独立模型推理与历史模型迁移**：可直接载入已归档模型包，或通过 `model-import` 导入现有 Maxent 3.4.4 训练目录与独立 `.lambdas` 文件，无需重新训练即可投影至新环境情景。
- **科学可复现性**：在原版确定性模式（单次运行、留出法与交叉验证、`randomseed=false`）下与 Maxent 3.4.4 保持字节级一致，并将固定种子（`randomseedvalue`，默认 `0`）的确定性抽样扩展至 `bootstrap` 与 `subsample` 重复实验。
- **分块级断点恢复**：按窗口落盘检查点并附带源压缩块 SHA-256 摘要校验，遇到断电或强制中断可从已提交块无损续算。

## 快速开始

从 [GitHub Releases](https://github.com/foundanotusedname/maxent-turbo/releases) 下载对应运行包（[CI 验证状态](https://github.com/foundanotusedname/maxent-turbo/actions/workflows/ci.yml)）。

| 发行包 / 接口 | 运行要求 | 自动验证环境 |
| --- | --- | --- |
| 桌面端 ZIP（`zh-CN` / `en`） | Windows x64，内置 OpenJDK 21 | 发布前验证桌面启动与包清单完整性 |
| `maxent-turbo-cli-v2.2.0.zip` | Java 8+，附 Windows 与 POSIX 启动脚本 | Windows 与 Ubuntu（Java 8、21） |
| Python SDK (`maxent-matrix`) | Python 3.9+ 与 Java 8+ | Windows 与 Ubuntu 上的 Python 3.12 |
| R 接口 (`maxentturbo`) | R 4.0+ 与 Java 8+ | Windows 与 Ubuntu 上的 R（Java 21） |

### 桌面端（Windows x64）

解压便携包后直接双击根目录的 `MaxEnt Turbo.bat` 即可启动，无需额外安装 Java。

### 命令行（预检 + 直接二值投影）

解压 `maxent-turbo-cli-v2.2.0.zip`，确保 `java` 在 `PATH` 中（或已设置 `JAVA_HOME`）后运行：

```powershell
# Windows
.\bin\maxent.bat preflight templates\matrix_project_template.json
.\bin\maxent.bat matrix-project templates\matrix_project_template.json --progress-events
```

```sh
# Linux / macOS
sh bin/maxent preflight templates/matrix_project_template.json
sh bin/maxent matrix-project templates/matrix_project_template.json --progress-events
```

### Python SDK (`maxent-matrix`)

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

### R 接口 (`maxentturbo`)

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

### 从源码构建与验证

环境要求：**Python 3.9+** 与 **JDK 8+**（编译目标为 Java 8 字节码，无需下载 Maven/Gradle 外部依赖）。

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
- **上游来源**：未修改的 Maxent 3.4.4 原版源码快照保留于 [upstream/Maxent/](upstream/Maxent/)（固定提交 `963d0114e05a39f92f832dfbe800c22442d9d8a6`，详情见 [upstream/provenance.json](upstream/provenance.json)）。
- **学术引用**：如果在科研论文中使用 MaxEnt Turbo，请同时引用本仓库（[CITATION.cff](CITATION.cff)）与 Maxent 原始文献：
  - Phillips, S. J., Anderson, R. P., & Schapire, R. E. (2006). Maximum entropy modeling of species geographic distributions. *Ecological Modelling*, 190(3–4), 231–259.
  - Phillips, S. J., Anderson, R. P., Dudík, M., Schapire, R. E., & Blair, M. E. (2017). Opening the black box: an open-source release of Maxent. *Ecography*, 40(7), 887–893.
