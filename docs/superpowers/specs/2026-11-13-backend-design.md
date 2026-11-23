# Maxent 主体后端设计

用户已确认继续推进此前讨论的模型/推理解耦、多情景、恢复、批处理与选择性输出架构，并明确不开发前端。主体提供 Java API、JSON CLI 和供前端接入的契约；HTTP 适配是否本轮提供另行收集偏好，核心不依赖 HTTP。

## 范围与取舍

推荐方案是扩展现有 Java 内核，并在独立包 `density.backend` 实现模型、训练和任务服务。与单纯外部脚本包装相比，可以直接复用第一轮块预测接口、在写盘前阈值化；与重写训练/预测相比，保留现有数值和参数行为。保留旧 GUI、Project、Evaluate 入口，新增后端入口，不重写训练算法。

本轮主体实现：模型导入与校验、无地图训练、任意所选情景投影、任务/块恢复、连续/clamping/二值产品独立选择、受限多进程批任务、提交/查询/取消/恢复、JSON 错误与结果、CLI/API 文档。输入/输出使用原生 ASC/MXE/GRD/BIL；CSV/SWD 训练保留。GeoTIFF 转换器、HTTP/前端、自动调参、分布式集群和 MCP/Skill 适配是独立集成，不作为原生核心已实现能力宣称。

## 模块和依赖

1. `density.backend.Json`：Java 8 标准库 JSON 读写，拒绝重复键、非有限数字、尾随内容；UTF-8、稳定键序列。
2. `density.backend.FilesEx`：SHA-256、原子 JSON/文件提交、已验证目录内路径、输入文件清单。
3. `density.ModelInspector`：包内桥接现有 Project，列出完整变量依赖与特征元数据；不自行简化特征语法。
4. `density.backend.ModelBundle`：不可变模型目录，导入/open/inspect，验证相对路径、文件 SHA 和模型 ID。导入复制，不修改源文件。
5. `density.backend.TrainingService`：独立 JVM 调用现有训练，强制禁用自动地图和投影，保留训练选项/诊断；验证新产物，再导出模型包，记录原始请求、输入身份、命令、退出和日志。失败不能因退出码 0 被当作成功。
6. `density.ResumableProjection`：读取完整变量集、按行块调用 PredictionKernel、提交所选产品块、恢复、验证最终输出。每次独立 Project/PredictionState，不并发共享旧静态运行状态。
7. `density.backend.JobService`：持久化请求/状态、独占锁、子进程、取消标记、批并发上限、失败隔离与恢复。
8. `density.backend.BackendCli`：统一 JSON 命令入口。CLI 是适配层，所有业务可从 Java 服务调用。

## 模型包契约

目录 `model.json`、`model.lambdas`、可选 `model_omission.csv`。清单包含 schemaVersion=1、modelId、engine、完整变量/特征、predictionDefaults、thresholds、metadata、files（相对路径→SHA256）。modelId 为排除自身后的规范清单摘要。未知版本、被篡改文件、路径越界、缺失归一化参数或依赖应明确失败。累计输出必须具有 omission 表；其他输出允许无该表。

最小 Java 契约：

```java
ModelBundle.importModel(Path lambdas, Path destination,
    Map<String,Object> defaults, Map<String,Object> metadata);
ModelBundle.open(Path directory);
bundle.lambdas(); // Path
bundle.manifest(); // Map<String,Object>, defensive copy
TrainingService.train(Map<String,Object> request); // Map result
```

## 投影请求

```json
{
  "schemaVersion": 1,
  "model": "D:/models/species-a",
  "outputDirectory": "D:/jobs/species-a",
  "blockRows": 64,
  "options": {"outputformat":"cloglog", "doclamp":true},
  "scenarios": [
    {"id":"current", "layers":{"bio1":"D:/env/current/bio1.bil"}},
    {"id":"future", "layers":{"bio1":"D:/env/future/bio1.bil"}}
  ],
  "products": [
    {"id":"binary", "kind":"binary", "format":"mxe", "threshold":0.4,
     "thresholdScale":"cloglog"}
  ]
}
```

每个情景的 layers 必须覆盖全部变量，含零权重依赖；不隐式补值、重采样或改变分类编码。不同图层的维度/范围/分辨率必须一致；已知 CRS 不一致拒绝。只输出请求中的情景/产品。products.kind 是 continuous/clamping/binary；原生 format 是 asc/mxe/grd/bil。多个阈值使用不同产品 ID。binary 使用 `< threshold → 0`、`>= threshold → 1`、NODATA→2，阈值尺度必须等于生效预测尺度。仅二值输出时，块中不保存完整连续预测；内存临时预测值用后释放。

最小 Java 契约：

```java
ResumableProjection.run(Map<String,Object> request); // Map result
```

返回请求摘要、情景/块进度、有效/缺失数、产品路径/字节数/SHA256、已恢复块数及阶段时间。支持取消标记/线程中断，停止于块边界，不提交半块。新运行不会覆盖其他请求拥有的目录。

## 恢复和数据一致性

请求身份覆盖引擎版本、模型内容、输入数据及元数据、预测选项、阈值/尺度、产品和块布局。输入身份包含数据与必要头文件；不能只信文件存在、大小或 mtime。首次运行/恢复校验内容摘要。

块先写临时文件，flush/close 后原子提交，再原子更新状态。已提交块需要长度/摘要校验。恢复重用相符完整块，损坏块重新计算；身份不符拒绝复用旧检查点。最终导出同样先提交临时产物；GRD/BIL 的数据与头文件以清单作为完整性边界。任务仅在全部产物校验后 complete。

ASC/MXE 的原生 reader 为顺序流，恢复可跳过已完成块的预测，但仍可能扫描/解压输入前缀；必须在报告中说明。高效随机访问/共享输入块作为后续 reader 优化，不虚称本轮已消除前缀扫描。

保留产品块供恢复；成功后可以通过明确 cleanup 命令删除本任务的中间块，保留模型/请求/结果清单。失败时不自动清除检查点。不默认保存未选择的连续图。

## 任务、CLI 和接口

命令包括 `model-import`、`model-inspect`、`train`、`project`、`batch`、`submit`、`status`、`cancel`、`resume`、`artifacts`、`cleanup`、`help`。业务输入使用 JSON 文件，标准输出单个 JSON，日志走 stderr/文件；退出码 0 成功、2 无效请求、1 执行失败、3 取消/暂停。

JobService 持久化 request.json/status.json/result.json、日志和取消标记；单任务写锁阻止重复执行。同目录的不同请求拒绝复用。状态为 queued/running/completed/failed/cancelled；陈旧 running 在确认无持锁进程后可恢复。submit 启动独立 JVM 并立即返回任务位置；进度来自文件，不依赖调用者或 AI 会话存活。

batch 接受独立 train/project 请求列表，默认每 worker 独立 JVM；workers/workerHeapMiB/内存预算显式校验，限制活跃 worker 数。一个失败不丢失其他任务结果。外部取消传达给活跃任务；强杀后已提交块仍可恢复。不同进程不能写同一 jobDirectory。训练内部 threads 与外层 workers 的配置写入计划及结果。

## 验收

完整模型迁移后可加载；篡改拒绝；小型 SWD/ASC 训练只产模型与所选诊断，不自动投影。仅 current、仅 future、多个情景分别成功。与旧 Project 对照连续/clamping 的浮点位，覆盖分类/hinge/product/零权重 NODATA、四种输出尺度与 min/fade/strict。二值边界和掩膜精确一致。中断/强杀后恢复与完整运行结果相同，损坏块修复、输入变更拒绝旧状态、重复执行有锁保护。批任务并发上限/失败隔离、JSON CLI stdout、取消/状态/产物契约有进程级测试。

最终交付 backend JAR、可重复命令、中文后端功能/接口文档、可供其他 AI 接前端的 JSON 示例。第一轮 JAR/基准产物保持固定，后台真实数据测量不受影响。
