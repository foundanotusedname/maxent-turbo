# Maxent 后端接入契约

接口版本为 1。本文面向后续接前端、HTTP 或 MCP 的开发者；业务应调用已有 Java 服务或 JSON CLI，不直接编辑检查点文件。机器可读示例位于 `examples/backend/`。

## 入口与响应

```powershell
java -jar build/maxent-backend.jar help
java -jar build/maxent-backend.jar model-import import.json
java -jar build/maxent-backend.jar inputs-prepare inputs.json
java -jar build/maxent-backend.jar project projection.json
java -jar build/maxent-backend.jar submit submission.json
java -jar build/maxent-backend.jar status D:/jobs/species-a
```

标准输出只有一个 UTF-8 JSON 对象；运行日志写 stderr 或任务日志。前端解析 JSON，不依赖进度文本、文件名猜测或日志语言。

```json
{"ok":true,"command":"status","result":{"status":"running"}}
```

```json
{"ok":false,"command":"project","error":{"code":"INVALID_REQUEST","message":"可读错误信息"}}
```

退出码：0 成功、2 请求无效、1 执行失败、3 取消。错误不能仅凭 JVM 退出码判断，必须读取 JSON 及任务状态。请求中的文件/目录路径使用绝对路径；JSON 可使用正斜线，避免 Windows 反斜线转义混淆。模式文件、数据和输出路径均由调用者明确提供。

## 命令

| 命令 | 参数 | 职责 |
|---|---|---|
| help | 无 | 列出接口版本和支持命令 |
| model-import | 请求 JSON 文件 | 复制现有 lambdas 与辅助表，生成并校验模型包 |
| model-inspect | 模型包目录 | 校验模型，返回模型清单 |
| inputs-prepare | 请求 JSON 文件 | 审计共享环境图层并生成可复用的 SHA-256 清单与联合掩膜 |
| train | 请求 JSON 文件 | 前台等待独立训练作业 |
| project | 请求 JSON 文件 | 前台等待可恢复投影作业 |
| batch | 请求 JSON 文件 | 前台等待受限进程批任务，保留各子任务状态 |
| submit | 请求 JSON 文件 | 启动独立后台 worker，返回任务位置 |
| status | 作业目录 | 查询持久化状态、进度和错误 |
| cancel | 作业目录 | 请求停止，不清除已提交检查点 |
| resume | 作业目录 | 使用原请求恢复，不在此处偷偷替换参数 |
| artifacts | 作业目录 | 列出已完成并验证的产物 |
| cleanup | 作业目录 | 清除已完成作业的中间检查点，保留最终产物与记录 |

`train/project/batch` 与 `submit` 使用同一业务服务，前台等待不改变任务含义。接口适配层可为它们提供按钮或 HTTP 路由，不得重新实现预测公式或检查点判断。

## 导入模型

```json
{
  "lambdas":"D:/existing/species.lambdas",
  "outputDirectory":"D:/models/species-a",
  "defaults":{"outputformat":"cloglog","doclamp":true},
  "metadata":{"species":"species-a","source":"existing study"}
}
```

目标必须为新目录或空目录。辅助表随 lambdas 原名称查找并复制为包内 `model_omission.csv`；输入文件不改变。默认值用于新预测接口，旧 Evaluate 的动态参数行为不受影响。模型检查返回 schemaVersion、modelId、engine、variables、features、predictionDefaults、thresholds、metadata 和文件摘要。

## 训练请求

```json
{
  "samples":"D:/data/samples.csv",
  "environment":"D:/data/background.csv",
  "outputDirectory":"D:/jobs/train-species-a",
  "options":{
    "randomseed":false,
    "threads":1,
    "betamultiplier":1.0,
    "maximumiterations":500,
    "replicates":1,
    "pictures":false,
    "responsecurves":false,
    "jackknife":false
  }
}
```

environment 可以为背景 SWD CSV 或环境图层目录。既有 Maxent 训练参数通过 options 提供；生命周期、样本/环境位置、输出目录和地图开关由服务控制，不能用 options 越过这些边界。训练不自动投影；重复训练产生的各个模型分别入包。

训练结果包含模型目录、实际生效参数和引擎日志/provenance。未完成训练恢复时以独立 attempt 重新训练；不承诺继续旧优化迭代器。

## 制备共享输入

```json
{
  "schemaVersion":1,
  "outputDirectory":"D:/prepared/current-bio1-bio12",
  "layers":{"bio1":"D:/env/current/bio1.mxe","bio12":"D:/env/current/bio12.mxe"}
}
```

`inputs-prepare` 在新目录生成 `inputs.json` 和 `valid.bits`。它检查网格几何和可用的 CRS 信息，扫描完整 NODATA 掩膜，记录每层统计和内容摘要。MXE 解压与原始文件 SHA-256 在同一次数据扫描中完成。源栅格保持原位。每个需要相同变量集合和栅格路径的模型可复用这份清单。

情景可使用 `{"id":"current","preparedInputs":"D:/prepared/current-bio1-bio12"}`。清单中的变量名必须与模型完整依赖集合相同。窗口内有效性来自全部图层的联合掩膜，数值读取覆盖非零特征及严格外推需要的范围检查。情景附带的 `prior` 继续独立读取，其缺失像元仍参与掩膜。

`inputVerification` 默认 `sha256`，从源文件计算摘要并比较清单，同时复用已经审计的掩膜。对于内容在整个运行阶段固定的可信本地数据，可显式使用 `"inputVerification":"metadata"`，根据实际路径、文件大小、时间戳和可用的文件标识检查源文件，且校验掩膜 SHA-256。这一模式以输入只读为前提。同大小且时间戳被恢复的内容变更应使用 `sha256` 检测。文件变化后重新制备输入并创建新作业。

## 投影请求

```json
{
  "schemaVersion":1,
  "model":"D:/models/species-a",
  "outputDirectory":"D:/jobs/project-species-a",
  "blockRows":64,
  "options":{"outputformat":"cloglog","doclamp":true},
  "scenarios":[
    {"id":"current","layers":{"bio1":"D:/env/current/bio1.bil","bio12":"D:/env/current/bio12.bil"}},
    {"id":"future","layers":{"bio1":"D:/env/future/bio1.bil","bio12":"D:/env/future/bio12.bil"}}
  ],
  "products":[
    {"id":"binary","kind":"binary","format":"mxe","threshold":0.4,"thresholdScale":"cloglog"}
  ]
}
```

| 字段 | 规则 |
|---|---|
| schemaVersion | 1；未知版本拒绝 |
| model | 已校验的模型包目录 |
| outputDirectory | 本任务独占的输出根目录 |
| blockRows | 正整数，按完整行分块；内存与输入变量数、列数共同相关 |
| options | 模型默认值的显式覆盖，保持 Maxent 参数含义 |
| scenarios | 非空列表，唯一安全 ID，每项使用 `layers` 或 `preparedInputs` 覆盖完整模型变量 |
| inputVerification | `preparedInputs` 情景可指定，默认 `sha256`，可信只读数据可选 `metadata` |
| products | 非空列表，唯一安全 ID，kind 为 continuous/clamping/binary |
| format | asc/mxe/grd/bil；不能将 tif 当作本轮支持格式 |
| threshold | binary 必须提供的有限数字；等于阈值视为 1 |
| thresholdScale | binary 必须声明，与生效 outputformat 相同 |

NODATA 与二值 0 分开。只请求 binary 时不落盘连续预测。clamping 图是额外可选产品，不通过关闭 clamping 来省图。直接改变 job 请求、阈值或输入数据后重用同目录会触发身份冲突，应创建新任务。

## 提交与批任务

```json
{
  "kind":"project",
  "request":{
    "schemaVersion":1,
    "model":"D:/models/species-a",
    "outputDirectory":"D:/jobs/species-a",
    "blockRows":64,
    "scenarios":[{"id":"current","layers":{"bio1":"D:/env/bio1.bil"}}],
    "products":[{"id":"suitability","kind":"continuous","format":"mxe"}]
  }
}
```

kind 是 train/project/batch。submit 返回后，调用者关闭也不取消作业。状态和结果依旧从 outputDirectory 查询。

batch 请求包含自身 outputDirectory、workers、workerHeapMiB、memoryBudgetMiB 与 jobs；jobs 每项为唯一 id、kind（train/project）和完整 request。子任务必须拥有不同的输出目录。workerHeapMiB 是 Java 堆上限，预算还要考虑包装进程和原生内存；不能将这个参数当作操作系统进程内存上限。

## 状态和恢复

状态为 queued、running、completed、failed、cancelled。completed 表示最终产物已验证；failed/cancelled 可能仍有可恢复块。前端显示相应任务错误和进度，不把文件存在当作 completed。

取消是请求停止，允许当前安全单元结束；没有完成取消前仍可显示 running。resume 使用保存的原请求：重新校验模型/输入、修复缺失或坏块，再导出结果。活动作业受锁保护，不能重复启动。强杀后没有正常写回状态时，锁释放是恢复判断的一部分。

status/artifacts 不要求加载完整地图。调用者不得读取半写文件作为结果；以结果清单列出的、验证通过的路径为准。

## Java 接入

```java
ModelBundle bundle = ModelBundle.open(modelDirectory);
Map<String,Object> manifest = bundle.manifest();
Map<String,Object> training = TrainingService.train(trainingRequest);
Map<String,Object> prepared = density.PreparedInputs.prepare(inputRequest);
Map<String,Object> projection = density.ResumableProjection.run(projectionRequest);
```

后续前端优先通过 JobService 管理长任务，而不是在 UI 线程同步执行训练或投影。Map 请求/结果使用和 CLI 相同的 JSON 类型，禁止传入执行代码。Java 服务中的 IO/参数异常需要转成宿主接口的明确失败。
