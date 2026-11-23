# 第一轮投影优化实现说明

目标为数值行为兼容的投影实现，消除小粒度二进制文件 I/O 和确定性重复计算。A、B 按生产文件所有权并行实施，C 同步建立离线构建、原版对照回归和性能测量。第一轮没有引入线程池、任务调度器或并行文件扫描。

## 源码与构建边界

开发源码位于 `src/main/java`，原始官方源码快照与发行 JAR 保留在 `upstream/Maxent` 和 `distribution/maxent`。基础构建包含 161 个 Java 源文件，新预测块边界使总数增加到 162。原始 Makefile 依赖的七个 PtPlot GUI/工具类也纳入标准源码目录。

编译发现官方源码的 `Extractor.Rc.vals` 和构造器已经使用 `double[]`，但四处背景数组/clone 操作仍是 float，无法通过编译。发布 JAR 的 `Rc.vals` 描述符为 `[D`、背景特征捕获矩阵为 `[[D`，因此将四处背景存储对齐为 double。独立的原版源码构建在临时副本应用同一修复，从而可以同时与发布 JAR、优化版做三方比较；未改写快照。

构建入口 `scripts/build.py` 只依赖 Python 和 JDK。它生成 Params 类型化访问器和帮助资源，打包参数表、getopt 语言资源、入口 Manifest 及许可文件，固定 ZIP 时间、条目顺序与属性。相同输入和工具链应得到相同 JAR；不要求不同 javac 版本生成相同 class 文件。

## A：栅格 I/O

`LazyGrid` 为 GRD/BIL 的 little-endian 输入增加 64 KiB 缓冲，`GridWriter` 为 GRD/BIL 输出增加同样大小的缓冲。保持已有类型解码器与字节序，避免逐字节访问直接落到底层文件流。

二进制写出对有效像元读取一次原生值：FLOAT 使用预测值，DOUBLE/INT 等保留原生精度。范围统计仍使用原版 `grid.eval()` 对应的 float 舍入值，数据写出使用原生值。因此既避免重复预测，也保持原有 GRD/BIL 范围字段与数据文件行为。NODATA、UBYTE/DIVA 规则和预测/clamping 图的同像元顺序保留。

本轮使用流缓冲聚合底层 I/O，没有新增整行 byte 数组解码。这样可以保持原始 primitive decoder 的边界行为，包括原版 SHORT 解码的历史行为；修复该历史问题应作为单独的行为变更评估。原版 BIL 元数据读取器的资源管理问题也没有在本轮扩大修改。

## B：预测内核

### 配置和数值操作

文件投影在构建预测器时解析输出格式、clamping、prevalence 等选项，并准备固定的 `exp(entropy)` 和特征范围差值。保留原有乘加次序、除法、float/double 转换及最终预测舍入点；不使用倒数乘法或重新分组来替代原算式。

另建按 `.lambdas` 原顺序排列的非零权重求值数组，仍保留完整 `allFeatures`、输入图层集合和 clamping 范围元数据。零权重图层继续参与 NODATA 和严格外推判定。

### clamping 计算需求

文件投影或点预测仅在需要 clamping 图、`minClamping` 或 `fadeByClamping` 时计算未截断预测。`doClamp=false` 时复用同一个结果。保留原版 min、严格外推、fade 以及 exponent 的处理顺序；没有通过关闭 clamping 来换取速度。

公开 `projectGrid()` 返回的预测/clamping 网格对继续提供两个结果，因此仍保留其对未截断结果的需求。`Evaluate` 使用只需要预测值的内部入口。

### 动态 API 兼容

`Evaluate.getParams()` 保持可变，输出格式、doClamp、defaultprevalence 的变更继续作用于后续预测。公开 `projectGrid()` 的 entropy、exponent 和 prior 行为也继续保持动态。

原版在创建网格时固定的 fade/min/extrapolate 选项继续采用创建时的值。原版 cumulative 表的初始化规则也保留。文件投影可以固定配置，这项优化不会传播到既有点预测 API。

`Explain` 对 `allFeatures` 和 `Pfeature.eval()` 的读取方式继续兼容；最后一次 clamping 设置保留供该内部检查接口使用，实际预测计算通过显式参数传递 clamping 状态。

继承 `Project` 并覆盖公开 `projectGrid()` 的扩展点也保留。`doProject()` 先调用虚方法，对默认网格对创建固定配置及独立状态的副本；自定义网格对沿用原写出路径。定向测试先复现优化中引入的绕过覆盖方法问题，再验证自定义网格和调用 `super` 的覆盖方法在有/无 clamping 文件时都可工作。

## 预测块接口与第二轮落点

`PredictionKernel` 是包内同步边界，接收调用方拥有的变量 float 数组、完整有效性掩码、可选 prior 数组，以及预分配的预测/clamping 输出数组。变量顺序通过 `variableNames()` 明确，输出允许指定 offset。

`PredictionState` 保存每次调用的 scratch；每个网格对或工作调用独立拥有状态。块计算通过数组访问输入，不会推动 `LazyGrid`，也不会改写环境变量 map。掩码由读取方合并所有必要图层和 prior，其中包括只服务于 NODATA/clamping 元数据的零权重图层。

该接口为第二轮的“按块读取 → 独立计算状态 → 顺序写出”提供落点。本轮没有实现生产者/消费者队列、线程池或调度策略；也没有声称旧的顺序文件网格本身变为线程安全。

## 验证方法

- `RasterIoTest` 验证六种原生数据类型的输出字节、范围舍入、NODATA、DIVA、大行跨缓冲边界，以及有效像元只求值一次。先在发布 JAR 观察到 7 个有效像元被求值 14 次，再验证优化版的单次求值。
- `ProjectionKernelTest` 验证按需计算、配置冻结、动态 Evaluate、零权重依赖、子类扩展点和独立状态/块缓冲。块对照包含 256 组多特征场景，组合四种输出变换、clamp/min/fade/严格外推/exponent、prior 开关、多行输入、输出 offset、可选 clamping 缓冲及完整有效性掩码。
- `CompatibilityProbe` 及 `ProjectionOracleReview` 对发布 JAR、原版源码构建、优化版运行同一探针，比较浮点位模式和序列摘要，覆盖多种特征、越界、缺失值及动态修改。
- `scripts/regression.py` 对比实际文件，覆盖 ASC/MXE/GRD/BIL/CSV、raw/logistic/cloglog/cumulative、clamping 图开关、min/fade 和严格外推。GRD 的 Created 时间字段单独规范化，其余数值和数据文件按字节比较。
- 小型 SWD/ASC 训练对照保护完整重构建产物的训练行为；本轮性能计时只测独立投影。
- `scripts/benchmark.py` 为原版和优化版生成相同输入，先热身再交错计时，记录操作系统峰值工作集、进程 CPU 时间、GC 日志与独立采样。进程工作集包含 JVM 原生内存和堆，不能当作纯 Java 堆峰值。

性能和最终产物的验收数据以交付报告为准；原版分析中的数字仅作为历史观测。
