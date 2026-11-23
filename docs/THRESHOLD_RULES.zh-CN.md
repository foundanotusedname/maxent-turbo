# MaxEnt 2.0 二值化阈值规则

## 规则别名

下表每行的写法等价，汇总中将规范名称写入 `threshold_rule`。

| 规则 | 可用简写 | 规范名称 |
| --- | --- | --- |
| 训练出现点上的第 10 百分位 | `p10`、`10pct` | `10_percentile_training_presence` |
| 训练灵敏度与特异度之和最大 | `maxss`、`max_sens_spec` | `maximum_training_sensitivity_plus_specificity` |
| 训练出现点上的最小预测值 | `mtp`、`min_presence` | `minimum_training_presence` |
| 训练灵敏度与特异度相等 | `eqss`、`equal_sens_spec` | `equal_training_sensitivity_and_specificity` |
| 绝对阈值 | JSON 非负有限数值，或该数值的字符串 | `absolute` |

旧请求的 `training_presence_p10` 仍可使用。例如 `"threshold":"p10"` 选择归档规则，`"threshold":0.35` 和 `"threshold":"0.35"` 都表示当前输出尺度上的绝对阈值 0.35。零是有效阈值。阈值以预测产品的尺度解释，`cumulative`、`raw`、`logistic` 和 `cloglog` 各有自己的数值含义。

对象写法同样可用，例如 `"threshold":{"rule":"p10","scale":"cloglog","scope":"species-average"}` 或 `"threshold":{"value":0.35,"scale":"cloglog"}`。`scale` 省略时推断为请求的 `outputScale`，显式填写时须与该字段相同。`scope` 可省略，由产品的聚合方式确定。

## 阈值与预测成员对齐

- 多成员 `statistic: "mean"` 使用模型包内 `diagnostics/maxentResults.csv` 的 `<species> (average)` 行。在同一预测尺度对应的阈值列读取实际数值。显式选择部分成员时，多个成员的均值仍关联归档的原始物种汇总行。
- 单成员产品使用该成员在 `maxentResults.csv` 中对应的分折行。例如 `statistic: "member", member: "rep-0"` 表示第一个分折。也可以只填 `member: "rep-0"`。一个模型只选择了一个成员时，均值产品同样关联该成员。
- 原始 MaxEnt 的结果表通常省略 `raw` 阈值列。单成员可使用训练归档中保留的 `raw` 阈值。多成员均值可使用与所选尺度相符的汇总行阈值，或由请求显式指定数值。
- 使用历史模型归档时，可用 `model-inspect` 核对所选规则、输出尺度和成员是否有相应阈值。归档缺少请求的阈值时，请补充训练结果或提供明确的绝对阈值。

## 一次投影生成多个阈值产品

在同一 `products` 数组中加入多个二值项。每个环境块只读一次，每个模型成员只求值一次，然后把所需的聚合值交给每个产品判定。

```json
[
  {"id":"binary_p10","kind":"binary","statistic":"mean","threshold":"p10"},
  {"id":"binary_maxss","kind":"binary","statistic":"mean","threshold":"maxss"},
  {"id":"binary_rep0","kind":"binary","member":"rep-0","threshold":"mtp"},
  {"id":"binary_fixed","kind":"binary","statistic":"mean","threshold":0.35}
]
```

当有效预测值等于或高于阈值时，像元为适生。小于阈值时为不适生。输入无效导致预测缺失时写入该产品的 NoData。默认配置输出 UInt8 二值图，编码分别为 1、0、255。兼容的 `legacy-uint16` 配置分别使用 10000、0、65535。

## 命名与留痕

GeoTIFF 文件名遵循 `{species}_{scenario}_{productId}_{dtype}.tif`。`species`、`scenario` 和 `productId` 分别取请求的模型、情景和产品 ID，默认类型后缀为 `uint8`（二值）或 `float32`（连续或 clamping）。兼容配置的类型后缀为 `uint16`。

输出目录下的 `matrix.json` 在 `binary_products` 中逐一记录各情景、物种和二值产品。作业结果的 `summaryPath` 提供该文件路径。

| 字段 | 含义 |
| --- | --- |
| `threshold_rule` | 规范规则名称，绝对阈值填 `absolute`。 |
| `threshold_value` | 实际生效的阈值。 |
| `threshold_scale` | 阈值使用的预测尺度。 |
| `suitable_cells` | 达到阈值的有效像元数。 |
| `scenario`、`species`、`productId`、`path` | 对应的情景、模型、产品 ID 与 GeoTIFF 路径。 |
