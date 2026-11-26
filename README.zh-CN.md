# MaxEnt Turbo (`maxent-turbo`)

[English](README.md)

**MaxEnt Turbo (v2.0.5)** 是 **Maxent 3.4.4**（Phillips et al., 2006, 2017，MIT 许可证）的独立衍生版本，提供物种分布模型训练、多情景 GeoTIFF 矩阵投影与断点恢复，可通过桌面客户端、CLI、Python SDK 或 R 使用。*本项目与原版 Maxent 作者无隶属关系。*

训练沿用 Maxent 3.4.4 的统计求解器。已测试的固定种子 SWD 和栅格配置中，模型权重及所核对的训练产物与原版一致。下面的计时从已有模型开始，测量投影。训练速度仍待配对基准验证。

## 核心特性

### 1. 多情景矩阵投影

- **零 GDAL 原生 GeoTIFF / BigTIFF 与 MXE 流式读写**：纯 Java 8+ 字节码直接读写未压缩、Deflate（含整型/浮点预测器 2 和 3）以及 LZW 压缩的 GeoTIFF / BigTIFF（`> 4 GiB`，兼容 Chunky 与单波段 Planar 布局），无需低效的 `.asc` 中间文本转换。
- **共享栅格解码**。同一情景中的模型复用已解码的环境数据块。每个模型根据自己依赖的图层确定 NoData 掩膜。同一次投影可生成连续预测统计和二值图。
- **数值对照**。旧接口回归和真实网格测试核对了指定条件下与 Maxent 3.4.4 的数值一致性。独立投影验证器还对照 NumPy 核验了 50 个生成模型，其中 10 个同时与 Maxent 3.4.4 对照。 [投影验证脚本](scripts/verify_reference_equivalence.py) · [训练种子验证脚本](scripts/verify_seed_parity.py)

#### 配对投影基准

在同一 Windows 工作站和 Java 运行时上比较 Maxent 3.4.4 与 Turbo **v2.0.1**。批量试验使用 10 个物种，每个物种 3 个已训练的重复模型，投影到两个情景。两条流程均生成 Float32 均值、总体标准差和 Byte P10 图。原版逐折投影后用 NumPy 和 GDAL 汇总并写出 GeoTIFF，Turbo 使用矩阵投影命令。每对试验分配相同数量的物理核心。

| 投影负载 | Maxent 3.4.4 | Turbo v2.0.1 | 原版用时 ÷ Turbo 用时 |
| --- | ---: | ---: | --- |
| 批量裁窗，1024 × 1024，输入已就绪（8 核，3 对中位数） | 43.12 秒 | 22.26 秒 | 1.94 倍 |
| 批量全幅，8400 × 8400，输入已就绪（4 核，1 对） | 2,087.58 秒 | 574.72 秒 | 3.63 倍 |
| 同格式 MXE，一个重复模型投影到两个全幅情景（1 对） | 217.90 秒 | 87.59 秒 | 2.49 倍 |

加上分别实测的一次性准备耗时，裁窗首次使用估算为原版 47.48 秒、Turbo 97.44 秒，全幅为原版 2,293.47 秒、Turbo 655.21 秒。裁窗估算包含 Turbo v2.0.1 的旧模型导入。批量计时包含文件写出，另行进行的独立核验显示每对试验的 60 张 GeoTIFF 像元值与 NoData 掩膜一致。文件缓存状态和 TIFF 分块布局可能不同。 [配对计时与试验口径](docs/projection-benchmark-data.json)

早期报告中的较高倍数分别来自旧 ASC/UInt16 工作流迁移，以及历史串行作业与八核共享作业的比较。 [单物种迁移](docs/performance-matrix.zh-CN.md) · [四物种历史对照](docs/performance-bounded.zh-CN.md)

### 2. 多接口生态与开箱即用桌面端

- **Windows 桌面端**。x64 便携包内置 OpenJDK 21，提供模型训练、独立推理、预检、投影资源设置和实时进度。 [桌面端指南](docs/DESKTOP.zh-CN.md)
- **JSON / NDJSON CLI**（`bin/maxent` 与 `bin/maxent.bat`）：提供 `preflight`、`matrix-plan`、`matrix-project --progress-events`、`submit`、`status`、`cancel`、`resume`、`artifacts`，并兼容原版 `density.Project`（见 [CLI 与 SDK 接口](docs/CLI_REFERENCE.zh-CN.md)）。
- **Python SDK (`maxent-matrix`)**：提供类型化请求、流式进度回调以及与 `rasterio` 的直接对接（见 [python/](python/)）。
- **R 接口 (`maxentturbo`)**：无需 `rJava` 的进程隔离封装，支持模型训练、矩阵投影、持久化作业、`sf` 样点输入以及与 `terra::SpatRaster` 原生互操作（见 [R 接口指南](r/README.md)）。

### 3. 独立推理、科学可复现与断点容错

- **独立模型推理板块**：支持直接载入已归档模型包或导入历史 MaxEnt 训练产物，无需重新训练即可对新环境情景执行单情景或多情景投影。
- **可复现抽样**。固定随机种子（`randomseedvalue`，默认 `0`）可重现抽样序列。交叉验证将数据分折。Bootstrap 允许有放回抽样，子抽样的不同重复可共享训练或测试样点。
- **分块级断点恢复与容错**：矩阵投影按内存窗口落盘检查点并校验源数据 SHA-256 摘要，遇到中断或断电后可从已提交窗口无损续算。

## 快速开始

从 [GitHub Releases](https://github.com/foundanotusedname/maxent-turbo/releases) 下载适合使用环境的发行包。

| 发行包或接口 | 运行要求 | 自动测试覆盖 |
| --- | --- | --- |
| 中英文桌面 ZIP | Windows x64，内置 OpenJDK 21 | 发布前检查桌面启动与发行包完整性 |
| `maxent-turbo-cli-v2.0.5.zip` | Java 8 或更高版本，提供 Windows 和 POSIX 启动脚本 | Windows 和 Ubuntu 上的 Java 8、21 |
| CLI ZIP 内的 Python SDK | Python 3.9 或更高版本，以及 Java | Windows 和 Ubuntu 上的 Python 3.12 与实际 CLI |
| CLI ZIP 内的 R 接口 | R 4.0 或更高版本，以及 Java | Windows 和 Ubuntu 上的 R 与 Java 21 |

[GitHub Actions 结果](https://github.com/foundanotusedname/maxent-turbo/actions/workflows/ci.yml)

### 桌面发布版（Windows x64）

解压 Windows x64 便携发布包后，直接双击根目录的 `MaxEnt Turbo.bat` 即可启动，无需额外配置 Java 环境。

### 命令行

解压 CLI ZIP，确保 `PATH` 中有 `java` 或已设置 `JAVA_HOME`，然后在解压目录运行。

```powershell
.\bin\maxent.bat help
```

```sh
sh bin/maxent help
```

### Python SDK

在 CLI 解压目录执行 `python -m pip install "./python[rasterio]"`。从该目录运行 Python 时，可把 `bin/maxent-matrix.jar` 作为 `jar_path` 传给 `MatrixProjector`。 [Python SDK 参考](docs/CLI_REFERENCE.zh-CN.md)

### R 接口（`maxentturbo`）

在 R 中安装 `jsonlite` 和 `processx`。需要读取栅格时也安装 `terra`。在 CLI 解压目录执行 `R CMD INSTALL r`，从该目录使用 `maxent_client()` 时可传入 `jar_path = "bin/maxent-matrix.jar"`。 [R 接口指南](r/README.md)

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
