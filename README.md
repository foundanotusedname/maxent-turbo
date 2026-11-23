# Maxent 主体后端

本项目基于 Maxent 3.4.4，提供模型导入与训练、多情景投影、块级恢复、选择性输出及多进程批任务。Java API 和 JSON 命令行使用同一后端。共享输入制备保存完整环境掩膜和文件摘要，后续投影可按模型读取实际参与计算的数值层。

## MaxEnt 2.0 科研软件包

矩阵投影支持一次生成多张阈值二值图，按场景和物种记录实际阈值与适生像元数。`preflight` 检查图层、模型依赖与输出资源，`--progress-events` 提供 NDJSON 进度。Python SDK 可通过 `pip install -e ./python` 安装。

```powershell
py scripts/build.py --output build/matrix-release --main-class density.backend.BackendCli --artifact build/maxent-matrix.jar
py scripts/package_matrix_release.py --jar build/maxent-matrix.jar
```

发布目录为 `dist/maxent-sdm-v2.0/`。使用说明见 [CLI 与 SDK 接口](docs/CLI_REFERENCE.zh-CN.md)和[阈值规则](docs/THRESHOLD_RULES.zh-CN.md)。

## 使用和验证

构建需要 Python 3.8+ 和 JDK 8+，产物使用 Java 8 字节码。构建无需下载依赖。

```powershell
py scripts/build.py --output build/backend --main-class density.backend.BackendCli --artifact build/maxent-backend.jar
java -jar build/maxent-backend.jar help
py scripts/backend_demo.py

# 传统入口及独立投影的兼容构建
py scripts/build.py --output build/backend-engine --artifact build/maxent-engine.jar
py scripts/regression.py --optimized build/maxent-engine.jar --output analysis/backend/regression-local
```

如工具链不在 PATH，可通过 `--javac`、`--java` 指定可执行文件；详情见 [脚本说明](scripts/README.md)。

传统入口和独立投影命令如下。

```powershell
java -jar build/maxent-engine.jar
java -cp build/maxent-engine.jar density.Project model.lambdas environment prediction.asc visible=false writeclampgrid=true
```

## 代码与交付资料

- [后端接入契约](docs/backend-api.zh-CN.md)和[请求示例](examples/backend/README.md)说明训练、共享输入、投影和作业管理。
- [模型归档与 GeoTIFF 矩阵投影](docs/matrix-projection.zh-CN.md)说明多情景请求、断点恢复和已有科研管线迁移。
- [单物种性能优化](docs/performance-real-grid.zh-CN.md)记录完整项目范围内的同格式计时与文件核验。
- [第一轮交付报告](docs/round-one-delivery.zh-CN.md)和冻结的开发包记录原始基准与第一轮产物。复现第一轮构建时使用该冻结包。
- [第一轮实现说明](docs/round-one-implementation.zh-CN.md)：文件边界、兼容策略、预测工作状态与第二轮接口。
- [src/main/java](src/main/java/)：可构建的开发源码。
- [src/test/java](src/test/java/)：原生栅格 I/O、预测内核与独立原版对照探针。
- [src/main/resources](src/main/resources/)：参数定义、帮助模板和 getopt 语言资源。
- [scripts](scripts/)：离线构建、三方回归和性能验证入口。
- [原始发行文件](distribution/maxent/)：来自用户提供的 `F:/download/maxent.zip`。
- [官方源码快照](upstream/Maxent/)及[来源记录](upstream/provenance.json)：固定提交 `963d0114e05a39f92f832dfbe800c22442d9d8a6`。

以下资料记录修改前的分析与观测，可用于追溯优化依据：

- [代码解析与架构初评](docs/architecture-review.zh-CN.md)
- [原版推理性能分析](docs/inference-performance-review.zh-CN.md)
- [原版行为基线](analysis/README.md)

官方源码与发行 JAR 来源对照已完成。源码中的四处 Extractor 背景数组类型不一致按发行字节码修复为 `double[]`，从原版源码构建的对照版会应用同样的独立构建修复；上游快照不被改写。许可证与第三方许可文件随源码和 JAR 一并保留。
