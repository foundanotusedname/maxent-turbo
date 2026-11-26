# MaxEnt Turbo (`maxent-turbo`)

[English](README.md)

**MaxEnt Turbo (v2.0.4)** 基于开源 **Maxent 3.4.4**（Phillips et al., 2006, 2017；MIT 许可证）进行现代高性能重构与增强，提供物种分布模型（SDM）训练、高吞吐多情景 GeoTIFF 矩阵投影、独立模型推理、断点恢复以及桌面客户端、CLI、Python SDK 与 R 接口。*本项目为独立衍生版本，与原版 Maxent 作者无隶属关系。*

MaxEnt Turbo 完整保留 Maxent 3.4.4 的统计优化核心，确保训练结果与原版数值一致；在此基础上全面重构栅格 I/O、多物种调度、分块检查点恢复、模型归档封装及多语言工作流接口。

## 核心特性

### 1. 高性能多情景矩阵投影与位级一致

- **零 GDAL 原生 GeoTIFF / BigTIFF 与 MXE 流式读写**：纯 Java 8+ 字节码直接读写未压缩、Deflate（含整型/浮点预测器 2 和 3）以及 LZW 压缩的 GeoTIFF / BigTIFF（`> 4 GiB`，兼容 Chunky 与单波段 Planar 布局），无需低效的 `.asc` 中间文本转换。
- **跨物种共享解码与单次求值**：每个情景的环境变量栅格条带仅解码一次，在物种、重复成员、连续图统计（`mean`、`std`、`member`、clamping）以及多阈值二值图（`p10`、`maxss`、`mtp`、`eqss` 或固定数值阈值）之间共享解压块与联合 NoData 掩膜。
- **与 Maxent 3.4.4 位级一致**：四种输出尺度（`raw`、`logistic`、`cloglog`、`cumulative`）、六类特征函数、clamping、fade-by-clamping 及联合掩膜在 122 个原版回归用例、50 个随机多特征模糊模型及 3,483 万有效像元真实栅格上与原版 **0 比特差异**。

| 实测基准场景 | 原版 (Maxent 3.4.4) | MaxEnt Turbo | 加速比 / 关键指标 |
| --- | ---: | ---: | --- |
| **单物种 3 重复投影**（`8400×8400`、12 图层、34,829,706 有效像元、8 核；含 `mean`/`std`/`binary` 与全图核验） | 1,716.84 秒 | 62.83 秒 | **端到端约 27.3 倍加速**（原生 Float32+Byte 投影相对 MXE 参考：636.37 秒 → 50.05 秒，`rasterio` 与 `terra` 核验 0 差异） |
| **4 物种共享情景矩阵**（12 个模型、`8400×8400`、12 图层、12 张 UInt16 GeoTIFF 含核验、8 核、768 MiB 预算） | 4,568.35 秒 | 125.21 秒 | **36.5 倍加速**（计入 31.28 秒一次性模型封存为 **29.2 倍**）；跨物种共享读取压缩源数据减少 **75%**（431.73 MB / 100,800 条带 vs 1,726.93 MB / 403,200 条带） |
| **全球 30 角秒网格与 BigTIFF**（`43200×21600`，单产品 933,120,000 像元，768 MiB 预算） | — | **峰值 687 MiB** | 有界内存分窗稳定完成；**4,295,102,920 字节 BigTIFF** 经 Java/`rasterio`/`terra` 验证无损读写；1,000 模型压测峰值约 207 MiB |

### 2. 多接口生态与开箱即用桌面端

- **现代化桌面端 (`MaxEnt Turbo GUI v2.0.4`)**：Windows x64 便携包内置 OpenJDK 21 运行时并自适应高分屏与屏幕可用区域，集成模型训练、独立模型推理、预检（Preflight）、独立投影并行度与内存预算控制、实时进度监控与日志恢复（见 [桌面端中文文档](docs/DESKTOP.zh-CN.md)）。
- **JSON / NDJSON CLI**（`bin/maxent` 与 `bin/maxent.bat`）：提供 `preflight`、`matrix-plan`、`matrix-project --progress-events`、`submit`、`status`、`cancel`、`resume`、`artifacts`，并兼容原版 `density.Project`（见 [CLI 与 SDK 接口](docs/CLI_REFERENCE.zh-CN.md)）。
- **Python SDK (`maxent-matrix`)**：提供类型化请求、流式进度回调以及与 `rasterio` 的直接对接（见 [python/](python/)）。
- **R 接口 (`maxentturbo`)**：无需 `rJava` 的进程隔离封装，支持模型训练、矩阵投影、持久化作业、`sf` 样点输入以及与 `terra::SpatRaster` 原生互操作（见 [R 接口指南](r/README.md)）。

### 3. 独立推理、科学可复现与断点容错

- **独立模型推理板块**：支持直接载入已归档模型包或导入历史 MaxEnt 训练产物，无需重新训练即可对新环境情景执行单情景或多情景投影。
- **科学可复现性**：支持固定随机种子（`randomseedvalue`，默认 `0` 或任意整数）及变动随机种子，在交叉验证、Bootstrap 与子抽样重复训练中保持抽样可复现且各折互不重复，并在所有原版确定性模式下保持与 Maxent 3.4.4 字节级一致。
- **分块级断点恢复与容错**：矩阵投影按内存窗口落盘检查点并校验源数据 SHA-256 摘要，遇到中断或断电后可从已提交窗口无损续算。

## 快速开始

### 桌面发布版（Windows x64）

解压 Windows x64 便携发布包后，直接双击根目录的 `MaxEnt Turbo.bat` 即可启动，无需额外配置 Java 环境。

### Python SDK

```bash
python -m pip install -e ./python
```

### R 接口（`maxentturbo`）

```r
install.packages("r", repos = NULL, type = "source")
```

### 从源码构建

环境要求：**Python 3.9+** 与 **JDK 8+**（编译产物目标为 Java 8 字节码，无需下载外部构建依赖）。

```powershell
# 1. 构建矩阵后端 CLI JAR
python scripts/build.py --output build/matrix-release --main-class density.backend.BackendCli --artifact build/maxent-matrix.jar

# 2. 验证命令行入口
java -jar build/maxent-matrix.jar help

# 3. 打包便携发行包（CLI + Python SDK + R 接口，可选）
python scripts/package_matrix_release.py --jar build/maxent-matrix.jar

# 4. 构建兼容传统入口的引擎 JAR（可选）
python scripts/build.py --output build/backend-engine --artifact build/maxent-engine.jar
```

若工具链不在 `PATH` 中，可通过 `--javac` 与 `--java` 显式指定路径。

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
