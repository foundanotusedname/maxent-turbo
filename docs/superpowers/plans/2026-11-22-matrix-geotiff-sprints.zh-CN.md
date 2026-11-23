# MaxEnt 模型归档与矩阵投影实施计划

> **执行方式** 使用 `superpowers:executing-plans` 按 Sprint 实施与验收。涉及明确分工的任务可使用 `superpowers:subagent-driven-development`。复选框记录实际实施进度。

**目标** 完整保留 MaxEnt 科研报告并封存可移动的模型资产，让同一批模型按需投影到当前和多个其他情景，直接写出可恢复的压缩 GeoTIFF。

**架构** 归档训练复用原 `Runner`。一个矩阵作业对每个情景共享环境窗口，独立的模型工作状态在 `ForkJoinPool` 求值，有界压缩队列将连续和二值产物提交给 TIFF 写入器。

**技术栈** Java 8、当前 Python 构建与 CLI/API 基础设施。独立验收使用 Python `rasterio` 与 R `terra`。

规范、请求 schema 和指标定义见 [MaxEnt 科研模型包与矩阵投影设计规范](../specs/2026-11-22-matrix-geotiff-design.zh-CN.md)。

## 交付依赖

| Sprint | 初始排期估计 | 负责范围 | 阶段产物与通过条件 |
| --- | --- | --- | --- |
| S0 | 11 月 23–25 日 | 验收、基线 | 冻结输入、模型、机器及对照配置。输出可重跑的基线命令，启动完整基线，验证至少一个真实物种的三个重复预测。 |
| S1 | 11 月 26 日–12 月 4 日 | 模型归档与栅格 I/O 并行 | 原报告归档、包校验与迁移。独立 GeoTIFF 读写及经典 TIFF、BigTIFF 文件，由两个下游读取器验收。 |
| S2 | 12 月 7–11 日 | 矩阵执行、管线兼容 | 单工作线程能在一个请求中投影当前及多个未来情景，多模型共享输入。完整核对预测、clamping、重复聚合和二值分类。 |
| S3 | 12 月 14–18 日 | 调度、内存与恢复 | 多核调度、受限缓冲、故障注入和恢复通过。交付小图、中图与完整全球网格的资源记录。 |
| S4 | 12 月 21–25 日 | 真实矩阵验收、打包 | 发布候选包、科研管线迁移说明、真实矩阵的数值与性能报告。全部发布门槛通过后标记正式可用。 |

按依赖和验证结果推进，阶段通过后立即进入可执行的后续任务。表内日期为 2026 年制定的初始耗时估计。S0 启动原版基线，计时窗口记录 CPU 和磁盘测试条件。S1 的归档与 TIFF 可以独立合入，以模型身份和栅格窗口接口汇合。S4 的正式发布依据全规模复测结果。

## 文件与接口分工

| 范围 | 新建或修改的生产文件 | 边界 |
| --- | --- | --- |
| 科研归档 | `src/main/java/density/ArchiveTraining.java`、`src/main/java/density/backend/ModelArchive.java`、`src/main/java/density/backend/ThresholdArchive.java`、`src/main/java/density/backend/TrainingService.java` | `ArchiveTraining` 调用原 `Runner` 的报告及阈值逻辑。`ModelArchive` 封存、校验和加载模型包。阈值保存尺度、作用范围与原始来源。 |
| 栅格 I/O | `src/main/java/density/backend/GridGeometry.java`、`RasterWindowSource.java`、`TiffDirectory.java`、`GeoTiffWindowSource.java`、`GeoTiffWriter.java`、`TiffCompressor.java`、`TiffLzw.java`（均在 `src/main/java/density/backend/` 下） | TIFF 目录与长偏移、地理参考、块解码及压缩写入分别有明确入口。模型和调度配置由调用方提供。 |
| 矩阵与恢复 | `src/main/java/density/MatrixKernel.java`、`src/main/java/density/backend/MatrixProjection.java`、`SharedScenarioSource.java`、`StripPlanner.java`、`MatrixScheduler.java`、`TileJournal.java`、`PipelineProductProfile.java`（后六个在 `src/main/java/density/backend/` 下） | `MatrixKernel` 通过 `PredictionKernel` 求值。共享层控制源窗口生命周期，计算器持有独立工作状态，产品写入遵循条带提交协议。 |
| 持久化入口 | `src/main/java/density/backend/BackendCli.java`、`src/main/java/density/backend/JobService.java`、`src/main/java/density/backend/JobWorker.java` | 接入归档、计划、矩阵执行和现有状态/取消/恢复协议。CLI 的新命令与 Java API 使用同一请求校验。 |
| 构建与验证 | `scripts/matrix/freeze.py`、`scripts/matrix/baseline.py`、`scripts/matrix/acceptance.py`、`scripts/matrix/check_terra.R`、`docs/matrix-projection.zh-CN.md` | 检查工作目录独立存放。使用现有构建脚本，固定基准输入，产出读者可重跑的 JSON 证据。 |

## S0 · 冻结数据、原版对照和计时边界

- [ ] `scripts/matrix/freeze.py` 以 `--data-root` 读取气候就绪索引和模型目录。对 `--output` 下的 `manifest.json` 写入数据与配置版本、路径、字节数、SHA-256、源 TIFF 栅格标记及其块布局。每层记录 CRS、仿射、dtype、NoData 和显式掩膜。冻结 JDK、原版 JAR、Python、NumPy、rasterio/GDAL、R/terra 的版本及文件系统、CPU 亲和性和有效物理核数。写 `preflight.json`，输入缺件、目标盘不够或缺少读取器时列出实际阻塞。所有真实输入从只读目录读取，证据写入 `--output`，缓存和栅格放入清单登记的独立暂存目录；脚本读取 `MAXENT_MATRIX_SCRATCH` 或使用 `analysis/matrix/scratch`，按可用空间和预估峰值判断能否运行。
- [ ] 维护四组可复查的清单。`fixtures` 包括 500×500、非整条带、窄高、超宽、NoData 和高熵图。`real-subset` 对活动特征数分四组，每组选变量重叠率有差异的四个物种，覆盖两个时期与两个 SSP，各组合选不同 GCM，保留每物种三份重复模型。`real-full` 使用 184 个物种、16 个未来情景及 8,832 个成员情景任务，产品为 mean/std/binary；用于功能测试的当前情景与古气候图层单列。`global` 使用完整 43200×21600 网格，选同尺寸实源或可复现地生成完整图层，记录来源；验证规模时顺序核对全图像元。
- [ ] `scripts/matrix/baseline.py` 接受 `--manifest`、`--dataset`、`--mode`、`--output`。`legacy-serial` 使用发行 JAR 和旧脚本的单 worker，`legacy-production` 使用同一脚本及同机同资源的现有多进程设置。两种都调用旧流程的情景级共享缓存预热，完整生成其 GeoTIFF 和同范围的统计。将配置的输入暂存、日志及输出根全部指向已登记的独立目录。`legacy-float32` 用发行 JAR 的 `Project` 和无损输入作 MXE 逐块位对照，保留原有输出尺度与 clamping 选项。一次性输入准备及缓存构建单列，冷运行计入端到端，热运行只复用经过清单验证的缓存。
- [ ] 从启动作业到完成全部产品、索引与校验的时间定义为端到端。计时 JSON 同时记录复制、SHA-256、元数据审计、掩膜、环境解压、求值、聚合、压缩、落盘、完整验证各阶段的时间/字节/计数。记录 CPU 秒、峰值工作集、成员求值次数、读写量和峰值临时磁盘。配对子集至少三次，同机、版本固定、旧新版交错，无混跑。完整矩阵每条基线至少一轮，有可验证的同范围既有记录时可直接采用。串行全矩阵较长，须在 S0 启动并记进度。
- [ ] S0 的小范围门槛是同一真实物种三份原 `.lambdas` 产生完整 mean/std/binary，且冻结清单重复运行的 SHA 和选择顺序一致。缓存实验包括首次封存、强制整文件核验、预封存共享三组，观察 SHA/准备成本是否随模型数增长。

按全矩阵两张 Float32 和一张 Byte 计算，未压缩产品约 1.87 TB，按原定压缩率约需 69–168 GB 的输出盘预算，再计入旧管线 ASC、独立对照、压缩条带日志及重试空间。2026-11-22 查询工作区所在盘约剩余 4.6 GB，F 盘约剩余 252 GB。当前全矩阵预检使用 `F:/maxent-matrix-bench` 作为独立暂存目录，真实输入仍从 `F:/maxentallspecies` 读取。S0 按实际首景核算压缩、临时文件、磁盘吞吐和并行峰值。长基线可以逐情景形成耐久对照摘要并累积同一范围的端到端时间。旧输出全遍历验证，确认数据与校验记录持久化后再回收试验生成的暂存数据。各原始模型、输入和正式产物单独保留。

```powershell
$env:MAXENT_MATRIX_SCRATCH = 'F:/maxent-matrix-bench'
py scripts/matrix/freeze.py --data-root 'F:/maxentallspecies' --output analysis/matrix/s0
py scripts/matrix/baseline.py --manifest analysis/matrix/s0/manifest.json --dataset real-subset --mode legacy-float32 --output analysis/matrix/base-f32
py scripts/matrix/baseline.py --manifest analysis/matrix/s0/manifest.json --dataset real-full --mode legacy-serial --output analysis/matrix/base-serial
py scripts/matrix/baseline.py --manifest analysis/matrix/s0/manifest.json --dataset real-full --mode legacy-production --output analysis/matrix/base-production
```

证据为 `analysis/matrix/s0/manifest.json`、`preflight.json`、三个基线目录的 `run.json` 与产品清单。S0 先冻结范围再计时，保留旧规模数据的原始记录用于解释差异。

## S1A · 任务 1、2 · 科研报告与模型包

- [ ] 新建 `src/test/java/density/ArchiveDiagnosticsTest.java` 和 `src/test/java/density/backend/ModelArchiveTest.java`。固定种子与样本，训练一个有两个以上变量的重复模型。用原版发行 JAR 确定应有的报告和资源清单，检查每个 HTML 入口、相对图像/CSV 链接、ROC/AUC、遗漏率、原始与单变量响应、Jackknife、阈值表及 `maxentResults.csv`。验收比较仅规范化时间、耗时与绝对路径。新包断言如下。

```text
diagnostics.mode == "complete"
all(reportAssets.contains(target) for each resolved local diagnostic link)
originalThresholdDecimal == archiveThresholdDecimal
originalLambdasSha256 == archiveLambdasSha256
predict(movedPackage, currentAndFuture).windowHashes == originalWindowHashes
```

- [ ] 实现 `ArchiveTraining`，保留 `Runner` 诊断和重复模型图的调用。`writeThresholds` 后记录已计算的阈值，`ThresholdArchive` 将可用值按 `rule`、`scope`、`scale` 归档；保留 CSV 十进制文本、SHA 和行号。验证原 CSV 数值、原模型成员 `.lambdas`、特征范围、CPU/预测设置和包内引用。缺失/`na` 和已知无法由原版生成的栏目进入清单。
- [ ] `ModelArchive` 实现 v2 的同卷封存与检验。临时目录仅在权重、诊断、清单验证全部通过后重命名。测试多次重试、已有目标、修改一字节、改写符号链接、移动目录、训练路径已取消挂载、旧包缺少报告和阈值、等价重复成员顺序。既有资产按完整性导入，历史 `jackknife=false` 对应 `projection-only` 的缺失项。
- [ ] `TrainingService` 与 CLI 接入 `train-archive`、`model-verify`。`model-import` 继续处理 v1，扩充已有包导入 v2 的请求分支。完成 S1A 后，发布含有完整训练诊断的样例包和任选一个实际管线物种的可复用迁移包。训练产物清单与原版对照一起归档。

```powershell
py scripts/build.py --output build/matrix-s1a --main-class density.backend.BackendCli --tests density.ArchiveDiagnosticsTest density.backend.ModelArchiveTest density.backend.ModelBundleTest
```

先添加接口测试，初次运行须因新功能缺失而失败。完成实现后同一命令须成功，报告列出完整文件、阈值和移动后预测的对照结果。

## S1B · 任务 3 · TIFF 与 GeoTIFF

- [ ] 新建 `src/test/java/density/backend/GeoTiffWriterTest.java`、`GeoTiffWindowSourceTest.java`。检查 TIFF 的单波段、`SampleFormat`、每样本位数、压缩标签、地理参考及 NoData。对比 Deflate 和 LZW 栅格数据，LZW 单测覆盖 9→10→11→12 位、清空字典、结束码与短最后条带。在小图、边界 tile、随机有效 Float32、Byte 0/1/255、源 NoData 为 NaN/有限数/Int16 的组合下检查全图。
- [ ] `GridGeometry` 统一像元参考，验证 EPSG、非退化仿射、列数和行数；保留 PixelIsArea/PixelIsPoint，处理带旋转的栅格。实测源图层对齐容限 `1e-8` 像元，测试浮点序列化噪声通过、半像元位移/CRS 冲突失败，预检先于产物创建。
- [ ] `TiffDirectory` 以长索引迭代 IFD 和块偏移，`TiffCompressor` 提供按条带压缩和解压。`GeoTiffWriter` 预算内依次写压缩数据并保存磁盘端偏移表，完成后回填经典或 BigTIFF 头、IFD 和 GeoKeys。对文件容量计算用 checked 乘法、加法与压缩上界。验证 `offset > 0xffffffff` 的条带能从真实文件位置读取；另跑整张全球 TIFF，以覆盖实际数据生成及写入时的内存。
- [ ] `RasterWindowSource` 提供 `geometry()`、`read(window, values, validity)` 与 `close()`，`window` 持有 `long` 全局行列和 `int` 局部宽高。`GeoTiffWindowSource` 接入无压缩/Deflate/LZW、条带与 tile、字节序、支持的 predictor 与掩膜。在一个输入窗口读取中保留原 dtype 的 NoData 检测，再转为 Float32。对于超预算原生块，先流式解压到预算内缓存或磁盘窗口；损坏数据返回图层、块索引及失败原因。
- [ ] 在 `scripts/matrix/acceptance.py`、`scripts/matrix/check_terra.R` 加入独立读取器。遍历 TIFF 窗口，以 `np.array_equal(valid, referenceValid)` 验证掩膜，以 `np.array_equal(values[valid].view(np.uint32), reference[valid].view(np.uint32))` 核对 Float32 原始位，Byte 逐值比较。`terra` 独立分块执行 `readValues`、核对几何与 NoData，并将有效数值摘要与参考交叉校验。测试记录解码后的基准摘要、实际读到的长偏移及文件字节数。

```powershell
py scripts/build.py --output build/matrix-s1b --main-class density.backend.BackendCli --tests density.backend.GeoTiffWriterTest density.backend.GeoTiffWindowSourceTest
py scripts/matrix/acceptance.py --stage geotiff --jar build/matrix-s1b/maxent.jar --manifest analysis/matrix/s0/manifest.json --output analysis/matrix/s1b
```

首次运行在读写入口或交叉读验证缺失时应失败。通过条件是两个独立读取器能遍历 Deflate、LZW、经典 TIFF 与 BigTIFF，栅格和空间元数据符合规范。

## S2 · 任务 4、6 · 场景共享、双输出及管线兼容

- [ ] 新建 `src/test/java/density/backend/MatrixProjectionTest.java`、`BackendMatrixCliTest.java`。最小用例为模型 A 依赖 `bio01,bio02`、模型 B 依赖 `bio01,bio03`，其中 `bio02` 只有零权重。在一个窗口使 `bio02` 与 `bio03` 缺失像元互不重合。断言两个模型在共同层使用同一个源块、各自掩膜与原版一致，丢失某层只影响依赖它的模型。增加分类、hinge、product、threshold、越界、prior 和四种输出尺度；阈值用 Float32 相邻位点及精确相等点。
- [ ] `density.MatrixKernel` 转发完整 `variableNames()` 与数值 `numericVariables()`，组装现有 `PredictionInput`/`PredictionOutput` 并持有独立 `PredictionState`。若旧 `int` 全局坐标触达边界，扩展为 `long`，保持已有调用签名的适配。测试三个重复成员工作状态不串用，以及 `doclamp`、`minclamping`、`fadebyclamping`、`extrapolate=false` 的组合全部对照通过。
- [ ] `SharedScenarioSource` 打开各物理文件一次，生成输入压缩块计数、掩膜及校验索引。对一次作业内的每个必要源块，执行 `read → digest → decode → distribute`；布局互异时明确缓存边界。先用一条计算线程对 K=1、2、16 运行，固定并集后断言 `decodedNativeBlocks == uniqueNativeBlocks`。输入大小/时间不变、原压缩块内容被替换的测试，确保在使用相应块之前失败。封存、头部对齐审计及输入摘要结果可跨物种复用；结果写出保存文件字节和逐窗口摘要，验收单独流式核验全图。
- [ ] `PipelineProductProfile` 处理 `native-float32` 和 `legacy-uint16`。前者用未量化连续值比较经验证的同尺度阈值。后者在内存模拟旧环境 AAIGrid/MaxEnt 缓存的数值路径、旧预测 ASC 舍入和 NumPy 的 Float32 统计及阈值提升规则，保留 UInt16 标签、文件名与摘要字段。用真实环境的舍入边界、重复成员全有效/部分有效/全缺失、阈值 `t` 的邻值、UInt16 中点和旧面积/截断摘要测试。复用同一工作状态的输出实现双分支。

```text
predict each requested member exactly once per window
mean, std, valid = reduce_members_in_frozen_order(member_values, member_validity)
class = 255 if !valid else (1 if mean >= threshold else 0)
publish only requested products using bounded window buffers
```

- [ ] `MatrixProjection.plan` 在写带前校验模型包、成员、依赖、CRS、请求阈值尺度和输出范围。`MatrixProjection.run` 的单线程版本作为调度基线，`matrix-plan` 与 `matrix-project` 公用请求适配器。添加含当前和至少两个未来情景的新目录冷启动测试，随后只选择 `binary` 的请求重复测试。全图执行原版 MXE 位保真和旧 UInt16 等价性对照。
- [ ] 记录只写连续、只写二值、同时写两者三组的 `predictionCalls`、`sourceBlocksDecoded`、`continuousRereadBytes` 和输出字节数。三组前两项在相同模型窗口与掩膜下相等，第三项为零，额外写入的 Byte 数据实际计时。

```powershell
py scripts/build.py --output build/matrix-s2 --main-class density.backend.BackendCli --tests density.ProjectionKernelTest density.backend.MatrixProjectionTest density.backend.BackendMatrixCliTest
py scripts/matrix/acceptance.py --stage semantics --jar build/matrix-s2/maxent.jar --manifest analysis/matrix/s0/manifest.json --output analysis/matrix/s2
```

初次测试应在共享计数、阈值或新命令断言失败。完成后不匹配的像元、掩膜、类别均为 0，`report.json` 列出实现与旧管线路径在默认配置上的一致范围。

## S3 · 任务 5 · 动态条带、受限并行与恢复

- [ ] 新建 `src/test/java/density/backend/StripPlannerTest.java`、`MatrixResumeTest.java`。`StripPlanner` 根据源宽度、掩膜、模型批次、在途窗数、编解码和 JVM 预留计算实际块预算。小图用大条带，输入增长后由预算确定块行数，低预算先减小在途块数和模型批次，再降到合法列窗口或返回最小预算。确保极值尺寸 checked 算术、尾窗与输出条带对齐，以及不同尺寸固定预算下计算量和分配一致。对候选块行数组合记录读、算、写三段墙钟，以实际吞吐决定续块组合大小。
- [ ] `MatrixScheduler` 以显式 `ForkJoinPool` 分配模型批次和条带任务。协调器先预留环境、计算和输出槽，再投递计算。压缩与写盘线程使用有界队列；写入器按产品顺序提交，在输出满载时暂停上游。压力用例令写盘消费者慢于计算器，断言活跃块数、产品缓冲及文件句柄数量不超过计划，且块顺序正确。追加 500×500、1000 个模型 ID 的规模压力测试，覆盖模型分页、文件句柄复用和按情景共享环境。重复执行 1 核、2 核、8 核，逐像元数据及掩膜相等。
- [ ] `TileJournal` 对窗口提出唯一提交标识。可恢复序列为 `write payloads → force data → append journal → force journal → publish committed window`。每个产品以持久化偏移恢复，索引从耐久记录流式生成。硬结束进程分别模拟压缩后、最后产品 flush 前、日志落盘前后、重命名前以及重命名后状态更新前。截断尾部、替换源数据、篡改模型及阈值测试恢复行为；完整终态的逐窗摘要与干净运行一致，同时报告跳过的已提交条带数。
- [ ] 持久化任务接入 `submit kind=matrix-project`、`status`、`cancel`、`resume` 和 `artifacts`。工作目录由单一有效写锁持有，恢复任务以原引擎、清单身份及布局运行。产物状态只在所请求产品与清单均发布后切到完成。完成任务重复调用只校验和返回已发布的结果。
- [ ] 在 500×500、实际 8400×8400、完整 43200×21600 三个尺寸用相同档位预算运行。记录所有工作进程同时驻留的峰值、预算保留值、JVM 配置及系统页缓存；验收峰值包含协调器与工作 JVM。另测中途取消后续跑、最小预算界限和一次任务中超过单行预算的 tile 路径。在 8 核真实子集上预演 S4，按实测输出首份端到端容量预测。

```powershell
py scripts/build.py --output build/matrix-s3 --main-class density.backend.BackendCli --tests density.backend.StripPlannerTest density.backend.MatrixResumeTest density.backend.BackendMatrixCliTest
py scripts/matrix/acceptance.py --stage scale-and-resume --jar build/matrix-s3/maxent.jar --manifest analysis/matrix/s0/manifest.json --output analysis/matrix/s3
```

初次测试先暴露预算、并发或恢复缺口。通过后产出 `resource-peaks.json`、`recovery.json`、规模测试 TIFF 目录及全图对照，包含每次故障位置及最终数据等价记录。

## S4 · 真实管线集成、性能证据与发布

- [ ] 依规范运行 `real-subset` 的配对三轮和 `real-full` 的完整对照，使用 8 个已分配物理核，每个任务生成三个等价产物和已冻结的摘要。流水性能分解环境准备、审计、解压、特征求值、压缩、落盘、最后独立验证；旧管线和候选包使用同等强度的最终校验。原版 Float32 对照从 `legacy-float32` 的只读文件流式比较。UInt16 性能对照从既有管线的 mean/std/binary 得出，原生 Float32/Byte 的绝对吞吐、体积和科学保真独立报告。
- [ ] 测量 CPU、条带/核心利用率和阶段停顿，按下表记录达标状态。若读盘或 SHA 领先，利用清单重用和同一压缩缓冲验证；若计算领先，根据环境块、活跃特征和模型批次评估多核分配；若写盘领先，在保持位保真、产品完全相同情况下测 Deflate/LZW 及无损 predictor。关闭一部分产物的结果只作为该产品组合的独立测量。
- [ ] 计算整个端到端队列从起始到最后一个产品交付的耗时。全矩阵 207,728,640,000 个物种情景像元达到整套 ≤60 分钟至少需要 57.70 Mpixels/s，≤30 分钟至少需要 115.40 Mpixels/s，15–25 Mpixels/s 作为独立的 8 核实测门槛。报告区分完整真实数据、完整规模试验、真实子集及外推结果，超时、失败、跳过与重试计入实际观测。
- [ ] 输出一次可复现构建的 JAR、SHA-256、一个完整档案样例、矩阵请求样例、验证脚本和 `docs/matrix-projection.zh-CN.md`。说明 Java 与 CLI 命令、模型包搬迁、情景配对、资源预算、恢复条件、GeoTIFF 标签、Python/R 读取和旧脚本迁移。使用两份独立构建比较 JAR SHA-256，同机已有入口跑完整回归。

```powershell
py scripts/build.py --output build/matrix-s4 --main-class density.backend.BackendCli --tests density.backend.BackendCliTest density.backend.BackendMatrixCliTest density.backend.MatrixResumeTest
py scripts/build.py --output build/matrix-s4-repro --main-class density.backend.BackendCli
py scripts/build.py --output build/matrix-s4-legacy --main-class density.MaxEnt
py scripts/regression.py --original build/original/maxent.jar --optimized build/matrix-s4-legacy/maxent.jar --output analysis/matrix/legacy-regression
py scripts/matrix/acceptance.py --stage full-matrix --jar build/matrix-s4/maxent.jar --manifest analysis/matrix/s0/manifest.json --output analysis/matrix/release
```

两个后端构建的 `maxent.jar` SHA-256 须相同。带有 `density.MaxEnt` 主类的构建供原有回归脚本以 `java -jar` 运行训练。`acceptance.py` 通过进程状态和累计采样写 `report.json`、`timings.json`、`resource-peaks.json`、`comparisons.json` 和 `release-gates.json`。每个门槛记录输入清单摘要、实际值、阈值、状态及证据路径，达标退出码为 0，失败和未测按各自原因报告。

| 重点开销 | 实施后的对照 | 正常运行与验收的证据 |
| --- | --- | --- |
| 共享输入复制与 SHA-256 | 直接读取封存源 GeoTIFF，读取、校验和解码使用同一份压缩缓冲。必须重分块的源只准备一次。 | 比较冷、热及强制整文件校验的读写字节、遍数和耗时。记录 K 增长后源触达字节及摘要遍数。 |
| 12 层输入、网格及掩膜审计 | 尺寸、CRS、仿射与 NoData 在情景级预检。解码时构建逐层掩膜，对相同依赖集合复用合并结果。 | 测不同缺失分布、不同依赖集和零权重变量，保留每层掩膜与不同模型最后有效像元数。 |
| 原版输出完整校验 | 将冻结原版产品和全图摘要作为可复用基准。新产物压缩时记窗口摘要，恢复时校验候选条带，最终用独立读取器逐窗比对。 | 分别记录生成与校验成本，验收保留全图比较及首个差异坐标。重复验证复用同一份已封存的原版数据。 |

## 发布门槛与验收负责范围

| 门槛 | 证据与通过值 | 对应 Sprint |
| --- | --- | --- |
| 完整科研诊断与长期复用 | 原报告及依赖完整，关键字段逐项对照。修改权重后校验失败，移动后覆盖当前和未来情景，训练调用次数为零。 | S1A、S2 |
| GeoTIFF 与全尺度预算 | Deflate 及 LZW 全图读回，长偏移、CRS、NoData、仿射均通过。三组尺寸实测总峰值工作集 ≤ `memoryBudgetMiB`；目标盘打开加首窗 ≤2 秒。 | S1B、S3、S4 |
| 位保真及双输出 | Float32 原版位差为 0，NoData/原生 Byte 分类像元差为 0，旧 UInt16 各产品像元差为 0。双输出和连续单输出的源块解码、预测调用次数相等，连续图回读字节为 0。 | S2、S4 |
| 环境共享及恢复 | 必需源块在每个情景正常执行时解码一次，随着物种增加仍保持该计数。中断恢复数据一致，已提交窗口可验证并跳过。 | S2、S3 |
| 压缩与体积 | 连续图相对原始 Float32 体积减少至少 90%，并报告 96% 目标。Byte 图相对原始 Byte 体积减少至少 99%。真实产品逐图与总字节权重均记录，压缩率和高熵边界单列。 | S4 |
| 单机吞吐 | 8 物理核下从开始首块计算到提交最后一份 TIFF，至少 15 Mpixels/s 并报告 25 Mpixels/s 目标，平均 CPU ≥85%。像元按物种情景组合计一次。 | S3、S4 |
| 管线吞吐与绝对时限 | 同产物的冷缓存完整矩阵，分别比较旧版串行和现有生产并发。100× 为最低目标，报告 200× 上沿。绝对时限单列 ≤60 分钟和 ≤30 分钟的实测状态。 | S0、S4 |
