# MaxEnt 模型归档与矩阵投影

同一份模型包可投影到当前、单个未来或多组气候情景。每个情景由对齐的 GeoTIFF 或 MXE 图层组成。同一窗口的环境值和有效性由当前情景的所有模型共享，连续值与阈值分类在一个预测窗口中生成。

## 入口

| 命令 | 输入 |
| --- | --- |
| `train-archive` | 训练请求，包含 `samples`、`environment`、`outputDirectory`、可选 `options`。 |
| `model-import` | 历史资产请求，包含 `sourceDirectory`、`speciesId`、`outputDirectory`、可选 `defaults`。也接受原有单份 `.lambdas` 导入。 |
| `model-verify` | 一个模型包目录。检查清单、文件 SHA-256、阈值和诊断资源。 |
| `preflight` | 矩阵请求。检查变量、网格、输出卷可用空间及内存估计。 |
| `matrix-plan` | 矩阵请求。返回图层绑定、输出块、产品数及资源估计。 |
| `matrix-project` | 矩阵请求。同步等待独立的后端 JVM，支持 `--progress-events`。 |
| `submit` | 包含 `kind: "matrix-project"` 和 `request` 的 JSON，可选 `workerHeapMiB`。 |
| `status`、`cancel`、`resume`、`artifacts` | 矩阵作业的 `outputDirectory`。 |

```powershell
java -jar build/maxent-matrix.jar train-archive 'F:/jobs/train-request.json'
java -jar build/maxent-matrix.jar matrix-plan 'F:/jobs/matrix-request.json'
java -jar build/maxent-matrix.jar matrix-project 'F:/jobs/matrix-request.json'
java -jar build/maxent-matrix.jar resume 'F:/jobs/run-001'
```

嵌入 Java 时使用 `density.backend.MatrixProjection.plan(Map<String,Object>)` 和 `run(Map<String,Object>)`。需要进程隔离与持久状态时使用 `density.backend.JobService`。

## 模型和情景

归档训练沿用 MaxEnt 的报告生成逻辑。`model.json` 记录每个成员的权重和遗漏率表、输出选项、阈值来源、报告链接及文件摘要。`diagnostics/` 中的 HTML 可在包移动后打开。历史训练若缺少 Jackknife 等报告，校验结果给出 `projection-only` 等级与缺失清单。后续投影读取已有权重和阈值。

下列例子投影当前和一个未来情景。`layers` 需要覆盖所选模型的所有变量。实际物种可从 `model-inspect` 的成员记录获取变量与成员 ID。

```json
{
  "schemaVersion": 1,
  "outputDirectory": "F:/jobs/run-001",
  "memoryBudgetMiB": 768,
  "parallelism": 8,
  "outputScale": "cloglog",
  "scenarios": [
    {"id": "current", "layers": {"bio01": "F:/climate/current/bio01.tif"}},
    {"id": "ssp245-2050", "layers": {"bio01": "F:/climate/ssp245-2050/bio01.tif"}}
  ],
  "models": [
    {"id": "species-a", "package": "F:/models/species-a", "members": ["rep-0", "rep-1", "rep-2"]}
  ],
  "products": [
    {"id": "mean", "kind": "continuous", "statistic": "mean", "codec": "deflate", "predictor": 3},
    {"id": "binary", "kind": "binary", "statistic": "mean", "codec": "deflate", "level": 6,
     "threshold": "p10"}
  ]
}
```

也可以用 `{"value":0.4,"scale":"cloglog"}` 显式指定阈值。只需要适生区时，`products` 可只保留 `binary`。连续图为 Float32，二值图采用 UInt8，类别为 0、1，NoData 为 255。`codec` 可选 `deflate`、`lzw` 或 `none`。均值、总体标准差和单成员可分别通过 `mean`、`std` 和 `member` 指定。clamping 作为独立产品时使用 `kind=clamping`。

可在一个请求中声明多个阈值产品。所有二值产品的规则、实际阈值和适生像元数写入输出目录的 `matrix.json`。详见 [阈值规则](THRESHOLD_RULES.zh-CN.md)与 [CLI 接入说明](CLI_REFERENCE.zh-CN.md)。

`productProfile: "legacy-uint16"` 用于迁移既有 `sdm_climate_pipeline`。该模式保留旧 ASC 网格坐标舍入、旧预测精度、Float32 聚合、UInt16 缩放及原有的分类值 `0/10000/65535`。可用情景的 `legacyPath` 指定 `时期/SSP/气候模型` 目录。适生面积、有效像元及 clamping 统计写到情景的 `summaries/matrix.json`。

每个情景单独校验 CRS、仿射、无效值和变量。原生 GeoTIFF 保留输入几何；已有 CRS 标签直接读取，MXE 缺少 `.prj` 时需要在情景指定 `epsg`，投影坐标系同时指定 `projectedCrs: true`。所有图层的统计分辨率和掩膜直接来自各层文件。

## 校验和恢复

`inputVerification: "blocks"` 是默认模式。首次扫描保存压缩块摘要。解压前在同一缓冲区核对压缩数据，精确模型依赖的掩膜仍逐像元应用。需要整文件 SHA-256 时选择 `sha256`。对相同输入开展新作业时，可用 `sourceSealDirectory` 指向已完成作业返回的摘要目录，复用有效的摘要并在读取时验证来源。

`memoryBudgetMiB` 控制工作 JVM 堆上限与窗口、并行模型批次和原生解码缓存的规划。`matrix-plan` 给出估计峰值，验收脚本直接采样并报告进程树峰值工作集。读取器会说明超过预算或当前编解码范围的单个源 TIFF 块。一般气候栅格可使用常见的分条带或瓦片布局。

作业把压缩块写入 `.tif.part`，强制持久化之后再提交共同的检查点。`resume` 根据文件摘要和请求身份校验已完成窗口，从最近持久化的窗口继续。通过检查的最终产品原子发布，`artifacts` 可重新验证成品完整 SHA-256。

```python
import rasterio

with rasterio.open("F:/jobs/run-001/scenarios/current/species/species-a/species-a_current_binary_uint8.tif") as src:
    suitability = src.read(1, masked=True)
```

```r
library(terra)
suitability <- rast("F:/jobs/run-001/scenarios/current/species/species-a/species-a_current_binary_uint8.tif")
```

实测可用 `scripts/matrix/freeze.py`、`scripts/matrix/baseline.py` 和 `scripts/matrix/acceptance.py` 重跑。真实数据对照需要使用相同的冻结清单、情景、物种和产物配置。
