# MaxEnt 科研模型包与矩阵投影设计规范

制定日期为 2026-11-22。本规范与[实施排期](../plans/2026-11-22-matrix-geotiff-sprints.zh-CN.md)一起交付。范围是六项后端建设及其验收，运行环境继续支持 Java 8。科研报告直接沿用 MaxEnt 3.4.4 的生成程序，新矩阵入口以 GeoTIFF 为计算产物。

## 基线与科研契约

| 已核对的现状 | 对设计的约束 |
|---|---|
| `Runner` 中已有 HTML、响应曲线、Jackknife、ROC/AUC、遗漏率、阈值和 CSV。`BackendTraining` 当前抑制重复模型汇总地图，`TrainingService` 的诊断开关默认关闭。 | 完整归档训练走原 `Runner` 诊断路径。保存原始导出文件和相对目录，归档逻辑放在训练完成之后。 |
| `ModelBundle` v1 能校验 `.lambdas` 和 omission 表，目前 `thresholds` 默认为空，诊断文件在训练任务目录。 | 新增 v2 包含诊断、重复模型、带尺度的阈值及可移动的完整文件清单。v1 仍可投影，完整性等级如实报告。 |
| `PreparedInputs` 的联合掩膜绑定精确变量集合，`ResumableProjection` 以单模型为工作单位。`PredictionKernel` 已支持共享数组输入和独立工作状态。 | 在该内核上增加场景共享输入、逐模型掩膜和受预算控制的并发，保留原浮点路径。 |
| `F:/maxentallspecies/sdm_climate_pipeline` 的 `models_swd` 有 184 个目录满足“三份 `.lambdas` 加 `maxentResults.csv`”。就绪索引有 12 个当前图层及 192 个未来图层，组成 16 个未来情景，每情景 12 层。 | 验收数据清单分别记录物种、重复模型和情景。现有未来任务共有 2,944 个物种情景组合、8,832 个重复模型情景组合。 |
| 抽查的当前、未来、古气候 TIFF 均为 8400×8400、单行 Deflate、EPSG:4326。NoData 分别为 `-3.3999999521443642e38`、`NaN`、`-32768`。各时期的仿射参数有浮点数差异。 | 读取器按图层 dtype、NoData 和原始坐标元数据解码。每个情景独立验证图层对齐，尺寸和范围从输入继承。 |
| 既有脚本对三个重复模型做 Float32 `nanmean` 和 `nanstd(ddof=0)`，采用 `(average)` 行优先的 Cloglog 10-percentile 阈值，最后输出 mean、std、binary 三份 UInt16 图。 | 矩阵流程保留成员顺序、合法性判断、聚合及阈值顺序。旧 UInt16 迁移设独立像元对照。 |

依据为 `src/main/java/density/Runner.java` 的 `writeThresholds`、`replicateHtmlPage`，`src/main/java/density/backend/ModelBundle.java`，`src/main/java/density/PredictionKernel.java`，以及实际管线的 `scripts/project_future_uint16_batch.py`、`PROJECTION_MODULE_README.md`、`config/maxent_climate.yml` 和 `climate_ready_index.csv`。单物种对照仅给出本机量级，第一轮 ASC 121.88 秒、共享输入 ASC 46.74 秒、一次 Byte MXE 26.50 秒。记录见 [11-21 性能复测](../../performance-real-grid.zh-CN.md)。

```mermaid
flowchart LR
    A["原 MaxEnt 诊断训练或已训练资产"] --> B["只读模型包 v2 与诊断清单"]
    C["当前及未来情景的对齐 GeoTIFF / MXE"] --> D["情景计划与共享环境块"]
    B --> E["ForkJoinPool 预测与重复模型聚合"]
    D --> E
    E --> F["同一预测值进入 Float32 与 Byte 编码"]
    F --> G["有界异步压缩与条带提交"]
    G --> H["GeoTIFF、产品清单与校验记录"]
    G --> I["恢复日志"]
    I --> D
```

## 任务 1 和 2 · 诊断与模型资产

**归档训练。** `train-archive request.json` 复用现有训练服务的 `samples`、`environment`、`outputDirectory`、`options`，返回各物种的 `packageId`、目录和诊断等级。该入口使用 `Runner` 原有诊断逻辑，开启 `responsecurves`、`jackknife`、`plots` 和 `writeplotdata`。有预测图示时使用原版支持的 MXE 数据路径，`pictures=true` 下的 PNG、摘要地图及其 HTML 链接随报告保留。复用原代码生成物种及各重复模型 HTML、单变量与边际曲线、Jackknife 图、ROC/AUC、遗漏率图、检验和贡献统计。测试数据缺失时记录原版对应的栏目和原因。冻结版本、工具链、随机策略、样点和背景摘要，对照原版同一配置运行。只对验收比较副本规范化实际日期、绝对目录和计时，归档的文件字节保留原貌。

阈值以 `Runner.writeThresholds` 已计算的 `Thresholdinfo` 为依据。在 `density.ArchiveTraining` 调用原方法后，用一个只读观察器记录规则名、raw、cumulative、logistic 或 cloglog 数值及尺度，保持原来的表格、统计及绘图执行顺序。记录原表确实存在的值和来源，`na` 保留为不可用。物种平均阈值按旧管线读取 `maxentResults.csv` 的 `(average)` 行及列名，保存原十进制串、解析的 Float64 值、行与列及 CSV 摘要。重复模型阈值与物种阈值分别编码。迁移已有模型读取原 CSV 和报告，缺少的阈值留空，拒绝自动换尺度。

**模型包 v2 布局。** `model.json` 含 `schemaVersion=2`、`packageId`、`speciesId`、`engine`、`trainingIdentity`、`members`、`predictionDefaults`、`thresholds`、`diagnostics` 与 `files`。`members` 的每条记录含稳定成员 ID、权重文件、累积映射表、完整变量依赖、特征范围、归一化参数和文件摘要。`diagnostics` 记录报告入口、相对资源、完整性等级和缺失项。`files` 为 `relativePath → {bytes, sha256}`，校验覆盖所有存档文件。`packageId` 来自排除自身的规范 JSON。示例布局如下。

```text
species-a/
  model.json
  training.json
  kernels/rep-0/model.lambdas
  kernels/rep-0/model_omission.csv
  kernels/rep-1/...
  diagnostics/maxentResults.csv
  diagnostics/species-a.html
  diagnostics/species-a_0.html
  diagnostics/plots/...
```

诊断目录保持原相对结构，复制每张报告的 `href`、`src` 依赖和须保留的原始资源。成员权重的计算副本另入 `kernels/`，累计预测继续按 `.lambdas` 与 `_omission.csv` 的配对名称查找。原报告中指向外部训练环境的 Explain 命令及路径作为来源记录保留，HTML 内嵌诊断图和 CSV 链接在迁移后独立可用。归档在同卷临时目录写入并封存，拒绝覆盖已有包、目录越界和符号链接。`model-verify <package-directory>` 独立校验文件与诊断清单，返回 `packageId`、校验状态和诊断等级。加载投影时仅打开包内计算资产，新情景的输入由请求给出。已有不全资产可按 `projection-only` 导入，保留已存在的资料，明确标记缺失图表，继续直接复用权重。

## 任务 3 · 流式 GeoTIFF 与自适应空间元数据

**输出契约。** `density.backend.GeoTiffWriter` 只依赖 Java 8 标准库。`TiffCompressor` 提供 Deflate（TIFF Compression=8，JDK `Deflater`）和 TIFF LZW（Compression=5，独立条带字典和协议位宽切换）。编码默认 Deflate，保存压缩算法和级别。连续、均值、标准差及所选 clamping 产品使用单波段 Float32（`BitsPerSample=32`, `SampleFormat=3`），二值使用单波段 UInt8（`BitsPerSample=8`, `SampleFormat=1`），类别 `0/1`，NoData `255`。连续优先采用一致、可无损表示且与预测范围不冲突的源 NoData 标记，其余情形默认 `-9999f`，可显式指定。发现有效像元与输出 NoData 标记碰撞时，提供产品与像元位置并令任务失败。有效性掩膜独立于数值生成，压缩保留预测值的原始位模式。产物清单记录各层的源 NoData、输出标记、像元范围、尺度、阈值和输入摘要。

写入 TIFF IFD 的关键字段包括尺寸、样本格式、压缩、`RowsPerStrip` 或 `TileWidth/TileLength`、偏移与字节数。数据分块独立压缩，IFD 和块索引在流结束时按标签号写入并回填文件头。偏移、条带序号、全局行列号及像元计数采用 `long` 和 checked 算术，数组仅分配单块长度。在压缩后最坏大小、索引及元数据可能超过经典 TIFF 偏移上限时，提前选择 BigTIFF，使用 64 位偏移和计数，禁止在文件写入后截断偏移。支持大于 4 GiB 的真实物理偏移验收。块索引按文件存储并流式回填，避免内存随高度或产物数按块数增长。依据 [LibTIFF BigTIFF 设计](https://libtiff.gitlab.io/libtiff/specification/bigtiff.html) 与 [TIFF 6.0 编解码覆盖](https://libtiff.gitlab.io/libtiff/specification/coverage.html)。

**地理参考。** `GridGeometry` 保留行列数、仿射系数、EPSG、PixelIsArea/PixelIsPoint 和像元中心解释。北向且无剪切时编码 `ModelPixelScaleTag` 和 `ModelTiepointTag`，有旋转或剪切时编码 `ModelTransformationTag`。GeoKeyDirectory 写入栅格类型和已验证的 Geographic/Projected EPSG GeoKey。PixelIsPoint 在读入时统一中心/角点约定，对外写出继承源几何和语义。NoData 输出在 TIFF 内使用读取器通用的 ASCII tag 42113，注明该标签是 GDAL 互操作扩展。自动从源 TIFF GeoKeys 或有权威标识的 `.prj` 与清单获取 EPSG。无元数据的 MXE 需要请求提供可验证的 CRS。有冲突时返回错误，拒绝猜测 EPSG 或重采样。依据 [OGC GeoTIFF 1.1](https://docs.ogc.org/is/19-008r4/19-008r4.html)、[GDAL 像元参考规则](https://gdal.org/en/stable/development/rfc/rfc33_gtiff_pixelispoint.html) 和 [GDAL NoData 标签](https://gdal.org/en/stable/drivers/raster/gtiff.html#nodata-value)。

**输入契约。** `RasterWindowSource` 客户端接入 Java 单波段 GeoTIFF 读取器与既有 MXE 数值解码。GeoTIFF 支持实测的 Strip Deflate Float32 / Int16，额外覆盖无压缩、LZW、常见 tiled 形式、Byte/UInt16、两种字节序及声明的 predictor。输入有效性来自 NoData、NaN 及已支持的显式 TIFF 掩膜，遇到未识别的编码或掩膜类型时返回输入路径、标签和可接受编码。模型绑定与来源校验在任务写盘前完成。每个情景严格对齐本身的网格及 CRS，情景之间可以有不同的大小、分辨率和范围。统一像元参考后，比较尺寸、EPSG 及四角换算到参考图层后的像元偏移，初始容限为 `1e-8` 像元，报告实际最大偏移。保留科学变量的名称、单位和分类编码，需要重采样或转换单位时由上游显式提供对齐结果。超过单行预算时以列窗口分块、写 TIFF tile；大原生块用分段解码或单次解码到可寻址的磁盘缓存。动态范围受 TIFF 可表达的尺寸及文件系统容量约束，全球 43200×21600 为实际验收尺寸。

## 任务 4 · 多物种与多情景命令

`matrix-plan request.json` 只做可执行计划与输入校验，返回环境层并集、预测依赖、GeoTIFF 布局、资源预算、产品数和作业身份。`matrix-project request.json` 使用相同 schema，提供同步等待和 `submit` 后台执行，沿用 `status`、`cancel`、`resume`、`artifacts` 的持久化接口。Java 公共入口为 `MatrixProjection.plan(Map<String,Object>)` 与 `MatrixProjection.run(Map<String,Object>)`。每个情景独立工作和恢复，总内存及核心预算覆盖同一作业的所有执行线程。参数随模型、产品、输入身份及代码版本进入指纹。

```json
{
  "schemaVersion": 1,
  "outputDirectory": "D:/matrix/run-001",
  "parallelism": 8,
  "memoryBudgetMiB": 768,
  "outputScale": "cloglog",
  "productProfile": "native-float32",
  "scenarios": [
    {"id": "current", "layers": {"bio01": "D:/climate/current/bio01.tif", "bio04": "D:/climate/current/bio04.tif"}},
    {"id": "ssp245-2041-2060", "layers": {"bio01": "D:/climate/future/bio01.tif", "bio04": "D:/climate/future/bio04.tif"}}
  ],
  "models": [
    {"id": "species-a", "package": "D:/models/a", "members": ["rep-0", "rep-1", "rep-2"], "reducer": "pipeline-float32-v1"},
    {"id": "species-b", "package": "D:/models/b", "members": ["rep-0"], "reducer": "pipeline-float32-v1"}
  ],
  "products": [
    {"id": "mean", "kind": "continuous", "statistic": "mean", "format": "geotiff", "codec": "deflate"},
    {"id": "std", "kind": "continuous", "statistic": "std", "format": "geotiff", "codec": "deflate"},
    {"id": "binary", "kind": "binary", "statistic": "mean", "format": "geotiff", "codec": "deflate",
      "threshold": {"rule": "training_presence_p10", "scope": "species-average", "scale": "cloglog"}}
  ]
}
```

示例中的图层映射需要完整覆盖两个模型的依赖。情景可填写同网格的 `prior` 路径。`threshold` 也接受 `{"value":0.4,"scale":"cloglog"}`，同一个阈值声明适用于当前产品的所有物种。使用模型内规则时，按每个物种的 `rule`、`scope` 与 `scale` 找到对应数值，缺失时预检返回具体的模型和字段。`statistic` 可选 `mean`、`std` 或 `member`，指定成员时提供 `member` ID。请求只生成列出的情景与产品，`kind=clamping` 时应用同一套聚合约定。每个模型可提供验证通过的 `predictionOptions`，作业的 `outputScale` 统一覆盖各模型的输出尺度。已有 `Project` 和 `Evaluate` 继续使用原数值、选项与调用方式。

**共享输入及科学语义。** 每个情景按照 `(realPath, band, inputIdentity)` 合并物理层。读取线程按原生块解码一次，同时产生 Float32 值及逐层有效性位图。在同一逻辑块中，多个物种共享只读缓冲区引用，按照各自的完整变量和 prior 合并掩膜。权重为零的依赖仍先参与 NODATA，严格外推所需的范围检查仍获取数值。`PredictionKernel.numericVariables()` 用于准备数值读取并集。每个执行线程持有独立 `PredictionState`，持续使用原特征顺序、clamping/min/fade、四种输出变换和 IEEE 浮点行为。完整矩阵的计数要求 `decodedNativeBlocks == uniqueNativeBlocks`，并保存每层物理读取字节、解压计数及涉及模型数。首次封存按输入文件流式计算 SHA-256、布局摘要和压缩块摘要，持久化的清单复用于该情景各次运行。热路径在读取压缩块的同一缓冲区核对块身份，按源文件记录尺寸、几何、NoData 与掩膜。整文件核验模式仍可按需执行，记录时间及字节。文件大小及修改时间用于快速检测明显变化，内容身份以摘要为准。布局互异造成重叠行时以有界滚动条带或一次性重分块缓存复用，计入准备开销。矩阵执行期间的源层解压次数与物种数无关。

**迁移既有 `sdm_climate_pipeline`。** 保留重复号排序、每像元忽略无效成员、Float32 均值和总体标准差、先对未量化均值比较阈值再写产物的顺序。声明 `pipeline-float32-v1` 时，用明确的 Float32 运算顺序验证 NumPy 行为。请求根的 `productProfile` 默认为 `native-float32`，可显式选择 `legacy-uint16`。兼容策略复现旧 ASC 数值舍入的数学效果、`rint(clipped * 10000)`、`65535` 缺失、二值适生值 `10000`、旧 TIFF 缩放标签及目录和文件命名。旧管线所需面积、clamping、运行摘要按同一范围对照，聚合计数与直方图随窗口提交，数值排序和公开舍入位数与旧脚本一致。该策略在同一内核结果上流式写出 GeoTIFF。原生 Float32 产品采用未经过旧 ASC 文本舍入的数值，对照原版 MXE Float32。两种工作流保留各自的全图精确对照，报告迁移与保真两类结果。总耗时比只使用交付内容相同的两条管线。

## 任务 5 · 内存预算、调度与恢复

`StripPlanner` 由实际列数、图层并集、产品组合及 `memoryBudgetMiB` 决定布局。预算先保留 JVM/线程栈、模型缓存、输入压缩解码窗口、压缩器与文件缓冲，再计算可分配给窗口的字节。设 `L` 为同时驻留的数值层，`Qe` 为在途环境块数，`Qp` 为计算或等待压缩的产物块数，`P` 为一个活跃产物批次每像元最大字节数（含重复聚合、有效性、Float32 与 Byte 缓冲）。记 `B` 为剩余分配预算，`W` 为逻辑窗口列数。

```text
layerBytes = 4 × L + ceil(maskLayers / 8) + priorBytes
bytesPerCell = Qe × layerBytes + Qp × P
capacityCells = floor(B / bytesPerCell)
blockRows = min(rowsRemaining, floor(capacityCells / W), 数组元素安全上限 / W)
```

先以整行条带计算，上式产生 0 行时逐次减少在途和产物批次大小、再缩小窗口列数并切换到合法 TIFF tile。真实缓冲区对齐、mask 舍入、压缩最大缓冲和边缘 tile 填充在最终分配前计入预算。预算达到可行最小时接受任务并给出估计峰值。小网格优先用大条带，依据源 TIFF 块能力和上一窗口读、算、写的耗时在预算内调整块行数。输出 TIFF 的 `RowsPerStrip` 或 tile 形状在作业或文件创建时固定，计算条带自适应改用整块组合和调度粒度，保持文件索引及恢复边界一致。模型描述按预算分页，所有物种完成该环境块之后才释放环境引用。文件描述符和每产品写入缓冲均限量，并记录恢复后的持久化偏移。

采用显式 `ForkJoinPool` 计算不同条带与同条带的物种批次，线程数从作业总 `parallelism` 中分配。读、压缩和写均使用有界任务队列与缓冲许可，ForkJoin worker 在取得许可后开始计算，磁盘阻塞交给 I/O 线程。就绪队列满时暂停读取，按完成的最大连续逻辑块推进状态。压缩线程数共享总 CPU 配额，使用独立编码状态，`FileChannel` 每个文件由单一流所有者提交。全局 CPU 利用率以进程 CPU 秒除以墙钟秒与分配物理核数之积计算。Oracle 的 ForkJoin 规范为工作窃取及阻塞边界提供实现依据。[Java SE 8 ForkJoinPool](https://docs.oracle.com/javase/8/docs/api/java/util/concurrent/ForkJoinPool.html)

阶段性输出文件名为 `.tif.part`，条带记录包含窗口号、每个产品的偏移、大小、摘要和已提交状态。文件数据先成功落盘，再提交日志。按有限大小的日志批次强制持久化以控制额外 flush，失败后重新验证尾部并补写未提交部分。每个预测块的产品齐全后才标记可跳过。已完成 TIFF 在 IFD 写毕、尺寸和图层清单校验成功后原子发布。恢复比对请求、已封存的源身份、模型包、阈值、引擎及产品布局，取消保留耐久条带。可寻址 TIFF 按缺失窗口重读，顺序 MXE 先通过同一份有界分块缓存建立随机访问，或从已确认的最近安全点重新解压。运行内存对网格总像元和条带数保持有界，输出、索引和恢复日志占用磁盘。JVM 堆参数只作资源的一部分，验收测整个工作进程的峰值工作集，单独报告系统文件缓存。若部署要求系统级硬限额，需在目标 OS 证明限制覆盖整个工作进程组的实际占用，并记录超限中止的可恢复行为。

## 任务 6 · 连续图与二值图同次生成

每个成员的连续预测每有效像元只求值一次。重复模型组合在同一窗口产生连续 Float32 统计值。连续分支保留已选统计值参与压缩，分类分支使用同一个未量化 Float32 值并对比该模型与尺度的阈值，`p >= t` 写 1，`p < t` 写 0，无有效像元写独立 NoData。只选择二值产品时，Float32 中间值仅活在当前窗口，二值 TIFF 直接压缩写盘。双产品需要额外比较、压缩和写出一条 Byte 数据流。验收“零开销”针对不重复读取环境、不再次调用 PredictionKernel、不落盘再读取连续图三个工作计数，双输出额外墙钟与字节单独实测。

## 验收指标及证据

| 指令 | 可判定的通过条件 |
|---|---|
| 诊断完整与可复用 | 归档文件集合、HTML 章节、链接、ROC/AUC、遗漏率、边际和单变量响应、Jackknife、CSV 字段与原版对照一致。包独立校验、搬迁后可对当前及未来情景运行，外部训练路径不可用时仍能投影。 |
| 空间尺度和内存 | 500×500、实际 8400×8400、43200×21600，全流程生成并逐块核对地理参考与数据。覆盖非整行/非整列边缘、窄高及超宽切 tile、BigTIFF 超 4 GiB 偏移。所有记录的工作进程峰值工作集均不超过预算，固定预算下扩大网格仍有界。 |
| 写出与可读性 | `rasterio` 和 `terra` 独立打开 Deflate、LZW、经典 TIFF、BigTIFF，核对 EPSG、仿射、尺寸、dtype、NoData 和全图数据。目标存储上分别记录打开及读取首个 512×512 窗口，秒级目标按合计不超过 2 秒验收，冷热分别列出。 |
| 数值保真 | 同 JVM 原版 MXE 与 Float32 TIFF 有效像元位完全一致，逐像元掩膜与类别一致，覆盖阈值等于预测及相邻 ULP。现有管线迁移还要通过旧 mean/std/binary UInt16 全图逐位比较。 |
| 压缩目标 | 报告 `1 - TIFF完整文件字节/(rows × cols × dtypeBytes)`。真实矩阵的每图压缩率和带总字节权重的合计均入报告。连续按 90% 下限与 96% 目标验收，Byte 按 99% 以上验收。高熵合成用例仍以无损正确为条件，结果独立披露。 |
| 共享与并行 | 单情景不同物种数下每个必要源物理块解码一次，重复输入读取计数不随 K 线性上升。8 个分配物理核上，从首块开始计算计到最后一份 GeoTIFF 提交。每物种情景的栅格像元计一次，同时输出两个产品或三个重复模型均不翻倍计数。15 Mpixels/s 为区间下限、25 为上沿，平均进程 CPU 利用率至少 85%。另报源栅格像元/秒、有效像元/秒、实际模型像元求值/秒和写出字节/秒。 |
| 批量目标 | 冻结真实物种、情景、重复模型和产品清单，记录旧版串行与现有生产并发两个基线。匹配输出语义，计入预检、输入准备、预测、聚合、压缩、提交和验收校验。要求如实给出 100–200 倍目标及绝对耗时，分别验证。排期以全矩阵 60 分钟作为“数十分钟”的初始绝对用时上限，将 30 分钟及 60 分钟达标情况分别报告。 |

压缩取决于位模式的熵，Float32 的位保真和内容无关的压缩率下限不能同时保证。双输出也会产生非零的新增写入字节。性能结果采用事先冻结的真实场景矩阵验证，任何未达指标保留为待通过的发布门槛。完整未来矩阵共 207,728,640,000 个物种情景像元，15–25 Mpixels/s 对应约 3.85–2.31 小时的计算和写出。若以 60 分钟为全流程上限，该矩阵要求至少 57.70 Mpixels/s 的端到端吞吐，30 分钟要求至少 115.40 Mpixels/s。以历史单次原版 160.44 秒按 8,832 次重复投影等比例外推，串行约 16.4 天，100–200 倍分别约 3.94 和 1.97 小时。后两项是排期推算，真实矩阵仍需实测。窗口级及端到端测试记录、制备重用次数、模型构成、8 核配置、冷热缓存和压缩参数随版本交付。
