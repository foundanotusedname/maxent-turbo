# Maxent 主体后端 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox syntax for tracking.

**Goal:** 交付训练与模型独立、支持多情景/恢复/选择性输出/批任务的无前端后端。

**Architecture:** 沿用已经讨论并由用户授权继续实施的设计，Java 8 标准库服务与 JSON CLI，共用原有训练器和 PredictionKernel。先稳定模型/JSON/文件接口，再按文件所有权并行完成训练修复、块投影和任务层；各自使用独立构建目录。每个模块先运行失败测试，再实现，并按范围/代码质量两个阶段审查后合成。

**Tech Stack:** Java 8、Python 离线构建、原生 Maxent 栅格、独立 JVM worker；无 Maven/GIS 服务/前端依赖。

## Task 1：模型和训练基础

**Files:** Create `src/main/java/density/backend/{Json,FilesEx,ModelBundle,TrainingService}.java`、`src/main/java/density/{ModelInspector,BackendTraining}.java`；Create `src/test/java/density/backend/ModelBundleTest.java`；Modify `scripts/build.py` 增加 backend 包和可选 main-class。

- [ ] 测试 JSON 非法键/数字、模型移位加载、篡改/路径拒绝、缺失累计表、原样归一化语义及训练没有自动地图。用以下契约先确认编译/行为失败：

```java
ModelBundle b = ModelBundle.importModel(lambda, out, defaults, metadata);
if (!Files.isRegularFile(b.lambdas())) throw new AssertionError();
Files.write(b.lambdas(), "changed".getBytes("UTF-8"));
try { ModelBundle.open(out); throw new AssertionError("tamper accepted"); }
catch (IOException expected) { }
```

- [ ] 实现设计约定的共享 JSON/原子 IO、ModelInspector、ModelBundle 和 fork 训练；所有产物位于请求目录，保留源文件。
- [ ] Run `py scripts/build.py --output build/backend-foundation --tests density.backend.ModelBundleTest`，检查实际训练与校验测试通过。
- [ ] 独立范围审查通过后进行质量审查，修复并重跑受影响检查。

## Task 2：多情景块投影与恢复

**Files:** Create `src/main/java/density/ResumableProjection.java` 及必要的独立 reader/chunk 类；Create `src/test/java/density/ResumableProjectionTest.java`。不改变旧 Project/Evaluate 数值路径。

- [ ] 先测试直接二值、三态 NODATA、仅选定情景、四种尺度、块恢复与输入指纹拒绝：

```java
Map<String,Object> first = ResumableProjection.run(request);
Map<String,Object> resumed = ResumableProjection.run(request);
if (!first.get("requestId").equals(resumed.get("requestId"))) throw new AssertionError();
// Test fixtures additionally compare every output pixel with Project and force
// interruption/corrupt a chunk before verifying full recovery equality.
```

- [ ] 实现完整变量掩膜、固定预测配置、块原子提交/摘要、状态/取消、产品导出和最终产物校验；仅 binary 请求不写连续图/连续块。
- [ ] Run `py scripts/build.py --output build/backend-projection --tests density.ResumableProjectionTest density.ProjectionKernelTest density.RasterIoTest`。
- [ ] 独立范围审查、随后质量审查，修复并重跑。

## Task 3：作业生命周期、进程批处理与 CLI

**Files:** Create `src/main/java/density/backend/{JobService,BackendCli}.java` 及独立 DTO/worker 类；Create `src/test/java/density/backend/BackendCliTest.java`。

- [ ] 先写进程级测试：CLI 单 JSON 输出、submit→status→result、取消/恢复、两个任务的并发上限、一个失败其余成功、目录冲突拒绝。
- [ ] 实现设计中的全部命令；训练和投影服务共用请求/状态，worker 独立 JVM，后台执行不依赖前端。
- [ ] Run `py scripts/build.py --output build/backend --main-class density.backend.BackendCli --artifact build/maxent-backend.jar --tests density.backend.ModelBundleTest density.ResumableProjectionTest density.backend.BackendCliTest`。
- [ ] 范围审查后质量审查，修复并重跑。

## Task 4：合成、回归和后端交付

**Files:** Create `docs/backend-functions.zh-CN.md`、`docs/backend-api.zh-CN.md`、`examples/backend/*.json`；Update `README.md`、`scripts/README.md`；Create `analysis/backend/acceptance.json`。

- [ ] 依据实际实现写完整命令、字段、状态/错误/恢复语义、输入格式限制和前端接入示例，区分已实现与后续适配。
- [ ] 运行全部旧定向测试和新增端到端测试；对新 JAR 运行原三方回归（使用独立构建目录，不覆盖第一轮固定产物）。
- [ ] 独立重建新 JAR 并比较 SHA；验证第一轮 JAR 未变。
- [ ] 输出接口规格、JAR、测试记录及完整功能边界；不提交前端文件。
