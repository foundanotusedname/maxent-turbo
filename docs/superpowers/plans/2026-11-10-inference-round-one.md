# 第一轮投影优化实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan. Steps use checkbox syntax for tracking.

**Goal:** 交付数值行为兼容、消除细碎二进制 I/O 和确定性重复计算的 Maxent 投影实现。

**Architecture:** 保留官方源码与发行 JAR 作独立对照，将直接包中的 154 个 Java 源文件及七个必要的 PtPlot 依赖复制到 `src/main/java`，共 161 个基础源文件。A、B 按文件所有权并行实施，C 从开工同步准备构建、测试和基准。计算配置允许在文件投影中冻结；已有 `Evaluate` 的可变参数行为继续支持。第一轮提供独立预测工作状态/块输入输出的接口落点，线程池与调度留到第二轮。

**Tech Stack:** Java 8 兼容字节码，Java 开发工具链与标准构建入口，Python 标准库回归/基准驱动，原版 `distribution/maxent/maxent.jar` 为行为参照。

## 已确认的范围与约束

用户已明确授权三个工作包同步实施并合并交付，无需逐项等待验收。保持原有模型、输入、默认值和选项含义，覆盖 clamping 图、minClamping、fadeByClamping、缺失值、越界、分类/hinge/product、各输出格式以及 Evaluate.getParams() 的运行时修改。保留完整 NODATA 支持图层与 clamping 元数据；禁止用过滤零权重特征的方式改变有效像元集合。

## 工作包 A：栅格 I/O

**所有权：** `src/main/java/density/LazyGrid.java`、`src/main/java/density/GridWriter.java`；独立测试 `src/test/java/density/RasterIoTest.java`。

- [x] 先写并运行单次求值与二进制输出一致性的失败测试。原版可观测的重复求值应触发计数断言。
- [x] 为 GRD/BIL 流增加输入/输出缓冲；可在这些文件内完成的行块读写保持字节序和所有现有类型。
- [x] 缓存每个有效像元的预测值，范围更新与二进制写出复用该值；明确保持 NODATA、原生 double/int/byte 的写出精度、UBYTE/DIVA 行为以及 clamping 图顺序。
- [x] 运行测试并将文件变更、实测命令及已知边界告知协调者。

## 工作包 B：预测内核

**所有权：** `src/main/java/density/Project.java`、`Evaluate.java` 和必要的新预测接口；独立测试 `src/test/java/density/ProjectionKernelTest.java`。

- [x] 先写并运行按需计算/动态参数/零权重 NODATA 的失败或行为特征测试。
- [x] 文件投影配置解析移出像元循环；固定量预计算，保持原浮点计算顺序与舍入点。
- [x] 按调用方需求决定是否计算未截断结果，完整保留 clamping 图、minClamping、fadeByClamping、extrapolate 及 exponent 行为。
- [x] 保留全量图层和 clamping 元数据，另建有序非零权重求值数组。
- [x] 保留 Evaluate.getParams() 的动态配置；提供独立预测工作状态以及明确块输入输出的接口落点，避免引入线程池或调度器。
- [x] 运行测试并向协调者说明接口、结果兼容性和舍入风险。

## 工作包 C：构建、回归、基准

**所有权：** 根构建配置、`scripts/`、`src/main/resources/`、`src/test/java/density/CompatibilityProbe.java`、测试驱动、基准与结果目录。不得修改 A/B 所有权文件。

- [x] 获取或定位项目内 JDK，记录固定版本、来源和校验值；不修改系统 JAVA_HOME/PATH。
- [x] 建立从干净源码可重复执行的构建，明确 Params/帮助资源生成与第三方许可打包。先构建未改动源码并与原版 JAR 比较，为源码来源差异建立证据。
- [x] 建立原版/优化版双运行对照，至少覆盖 ASC/MXE/GRD/BIL/CSV、缺失值、边界、越界、分类/hinge/product/threshold、各输出变换和 clamping 选项组合。
- [x] 用共享 Java 探针分别加载原版与优化版，验证 Evaluate.getParams() 修改在调用后仍生效。
- [x] 基准采用相同输入、原版/优化版交错运行，记录耗时、进程峰值内存/GC 可用指标、CPU 样本，分开首次缓存生成与稳态投影。
- [x] 留下可重跑命令、完整输出和机器/工具链限制。

## 合成与验收

- [x] 审查 A/B 所有权与接口契约，运行一次完整构建和回归，排查数值/输出语义差异。
- [x] 对生产修改进行独立审查，修复发现的问题并只重跑受影响检查。
- [x] 验证可重复 JAR 构建与原始快照未修改。
- [x] 输出可运行 JAR、变更补丁、回归/基准报告及第二轮热点建议。

成功标准：代码与可运行产物一并交付，回归覆盖上述语义，明确说明数值比较方式、测量条件、未覆盖项与第二轮取舍。无需达到任意预设加速倍数，但必须用优化前后实测证明已消除第一轮指定开销。
