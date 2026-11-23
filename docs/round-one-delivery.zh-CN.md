# 第一轮投影优化交付报告

第一轮已完成：保留模型、输入和选项含义，消除 GRD/BIL 的细碎文件 I/O、二进制写出的重复预测，以及预测循环内可以确定移出的配置处理。A、B 同时实施，C 同步建立构建、回归和基准，最后合并验收。源码与可运行产物一并交付。

本报告整理于 2026-11-13；最终回归与基准目录使用 2026-11-11 的本地时间标签。原始报告保留实际命令和时间记录。

## 交付文件

| 文件 | 用途 |
|---|---|
| [maxent-round1.jar](../build/maxent-round1.jar) | 可运行 Java 8 JAR，保留 GUI 与 `density.Project` 入口 |
| [maxent-round1-development.zip](../build/delivery/maxent-round1-development.zip) | 可独立解压构建的源码、测试、脚本、上游快照、原发行文件、补丁和最终验证证据 |
| [maxent-round1-upstream.patch](../build/delivery/maxent-round1-upstream.patch) | 相对于保留上游源码的五个修改文件与一个新增文件，可用 `git apply` 应用 |
| [SHA256SUMS](../build/delivery/SHA256SUMS) | JAR、补丁、开发包的外部校验值；开发包内部另有逐文件 `MANIFEST.sha256` |
| [实现说明](round-one-implementation.zh-CN.md) | 兼容策略、修改边界、预测工作状态与块接口 |
| [最终验收记录](../analysis/round1/acceptance-final.json) | 构建、回归与测量结果的机器可读汇总 |

交付 JAR 的 SHA-256：

```text
dfb9c414104acd88adf2ec1d2d4e2e134bdac6cc9087d636893d126f8e23fdb1
```

开发包包含完整的最终回归目录和最终基准目录，包括输入、输出、日志和 HPROF 文件；不包含中途失败或已作废的第一轮运行目录，也不包含本机工具链二进制。报告中的本机绝对路径供追溯，解压后重跑会生成新的结果目录。

## 实施结果

| 工作包 | 已完成内容 | 兼容边界 |
|---|---|---|
| A：栅格 I/O | `LazyGrid`、`GridWriter` 的 GRD/BIL 流增加 64 KiB 缓冲；二进制写出复用一次原生像元求值 | 保留字节序、各原生类型精度、历史 float 范围舍入、NODATA、UBYTE/DIVA 和 clamping 图写出顺序 |
| B：预测内核 | 文件投影固定配置、固定量预计算、有序非零权重求值、按需计算未截断结果；新增同步块接口及独立工作状态 | 全量图层仍参与 NODATA/严格外推；保留 min/fade、输出变换、动态 `Evaluate.getParams()` 和公开 `projectGrid()` 的子类扩展点 |
| C：构建与验证 | 无下载的构建脚本、参数/帮助资源生成、许可打包、独立原版对照、精确回归、交错计时和独立采样 | 162 个生产源文件编译为 366 个 Java 8 类；相同工具链独立构建的 JAR 字节完全相同 |

本轮使用流缓冲聚合 I/O，没有另写整行解码器。第一轮已有调用方持有的块输入、有效性掩码、预测/clamping 输出数组与独立 scratch 状态；线程池、调度器和并行扫描留到第二轮。

生产源码相对于 161 个基础文件只修改五个文件，新增 `PredictionKernel.java`，其余 156 个文件保持相同。修改清单与哈希见 [production-changes.json](../analysis/round1/production-changes.json)。其中 `Extractor.java` 的四处 float 背景存储改为 double 是必要的构建修复：上游定义与调用不一致，发行字节码已经使用 double。原版源码对照也只在临时构建副本应用同样修复，上游快照保持原样。

原版 SHORT 解码历史行为与 BIL 元数据读取器的资源管理问题保留，详见实现说明。第一轮没有将这些历史问题混入数值兼容优化。

## 正确性与构建证据

[最终回归报告](../analysis/round1/regression-20261111-000420/report.json)记录 369 条命令，**122 个精确对照用例全部通过**。每个场景运行原始发行 JAR、独立原版源码构建和优化版。

| 验证 | 结果与覆盖 |
|---|---|
| 栅格 I/O 定向测试 | 306,533 项检查通过；覆盖六种原生类型、单次求值、范围舍入、NODATA、DIVA、跨缓冲边界 |
| 预测内核定向测试 | 全部通过；包括 256 组多特征标量/块场景、独立状态、offset、掩码、可选 clamping 输出、prior 与子类兼容 |
| 118 个文件投影场景 | ASC/MXE/GRD/BIL/CSV，四种输出变换，clamping 图开关、min/fade/严格外推，缺失/越界、分类、hinge、product 等特征与零权重依赖 |
| 动态 API 探针 | 180 次 Evaluate 参数变更与 640 次 Project 状态变更，与原版结果一致 |
| 独立预测探针 | 8,256 个场景摘要一致，包括无穷边界、动态/构造时固定选项及 Explain 所读特征 |
| 训练保护 | 小型 SWD 与 ASC 训练的 lambdas、样本预测及 omission 输出与发行版一致 |
| 构建与回归保护 | 两项构建路径与回归输出保护测试通过，防止清理覆盖源码及空输出被误判为相等 |
| 可重复构建 | 独立构建 JAR 与交付 JAR 的 SHA-256 相同，全部 class 版本为 52，资源、语言包、许可和固定 ZIP 时间检查通过 |

文件比较只规范化 GRD 的 `Created=` 时间字段，其余输出按字节相等；预测探针按 float 位模式/序列摘要比较，不设置数值容差。上述覆盖是有限的兼容性证据，不代表已经穷尽所有模型、栅格组合或训练流程。

[优化构建记录](../build/optimized/build-report.json)、[独立构建记录](../build/repro/build-report.json)与[原版源码构建记录](../build/original/build-report.json)保留编译器、资源、源码哈希及测试输出。独立审查已通过 A/B 的范围与代码质量审查，以及 C 的范围、代码质量和最终证据审查。

## 优化前后测量

[完整基准报告](../analysis/round1/benchmark-20261111-001911/report.json)包含 **36 次计时运行、12 次排除在统计外的热身、6 次单独的 HPROF 采样**。每项取三组原版/优化版交错运行的中位数；计时运行不加载 HPROF。

测量使用相同编译器构建的原版源码对照与优化版，运行于同一真实 Java 8 JVM，每次启动新进程，`-Xms32m -Xmx256m`。输入是确定生成的 512×512 栅格、两个连续变量、15 条特征记录，其中 13 条权重非零。所有像元有效；测量没有写出 clamping 图，除明确关闭 clamping 的场景外保持 clamping 开启。

| 输入 → 输出 | 原版耗时 s | 优化后 s | 加速倍数 | 原版峰值工作集 MiB | 优化后 MiB |
|---|---:|---:|---:|---:|---:|
| 已缓存输入 → ASC，clamping 开 | 1.118 | 0.880 | 1.27× | 75.88 | 64.77 |
| 已缓存输入 → ASC，clamping 关 | 1.033 | 0.841 | 1.23× | 74.55 | 65.97 |
| 已缓存输入 → MXE | 1.171 | 0.564 | 2.07× | 54.42 | 42.93 |
| 已缓存输入 → GRD | 5.696 | 0.511 | 11.15× | 43.79 | 44.54 |
| BIL → ASC | 20.012 | 0.877 | 22.81× | 49.95 | 64.57 |
| BIL → BIL | 24.063 | 0.504 | 47.76× | 42.52 | 45.13 |

每一对计时输出与采样输出均精确相同，仅排除 GRD 创建时间。这里的“已缓存输入”是 ASC 目录在排除的热身阶段自动生成的 MXE 缓存，不能用前四行推断原始 ASC 文本解析的加速。BIL 场景直接读取 BIL。

内存并非全部下降：BIL → ASC 增加约 14.62 MiB，BIL → BIL 增加约 2.61 MiB，GRD 输出增加约 0.75 MiB。峰值工作集是操作系统观察到的整个 JVM 进程内存，包含 Java 堆、JIT 和其他原生内存，不能当作纯堆峰值，也不能只归因于 64 KiB 缓冲。

| 场景 | 原版 CPU s → 优化后 | GC 次数 | GC 暂停总量 ms |
|---|---:|---:|---:|
| ASC，clamping 开 | 2.344 → 1.969 | 6 → 7 | 12.52 → 11.27 |
| ASC，clamping 关 | 2.234 → 2.031 | 6 → 6 | 10.80 → 10.36 |
| MXE 输出 | 1.531 → 0.859 | 5 → 1 | 9.30 → 1.44 |
| GRD 输出 | 6.031 → 0.984 | 6 → 1 | 10.19 → 1.79 |
| BIL → ASC | 20.844 → 2.172 | 10 → 6 | 15.09 → 11.04 |
| BIL → BIL | 24.031 → 0.813 | 6 → 1 | 10.18 → 1.80 |

以上也为各指标中位数；GC 次数没有一致下降。CPU 时间累加整个 JVM 的线程，可能超过墙钟时间，不能据此判断预测已并行。墙钟时间包括 JVM 启动、JIT 与写出，三次重复和小型合成模型不足以支持普遍的加速倍数承诺。

## 热点变化与第二轮依据

[采样汇总](../analysis/round1/final-hotspots.json)由最终六份 HPROF 的完整调用栈统计：

| 热点 | 原版样本 | 优化后样本 | 解释 |
|---|---:|---:|---|
| BIL → ASC 的逐字节原生文件读 | 1,205 / 1,264（95.33%） | 0 / 46 | 流缓冲消除了本次采样中的细碎原生读取热点 |
| GRD 输出的逐字节原生文件写 | 337 / 364（92.58%） | 0 / 26 | 流缓冲和预测值复用消除了本次采样中的细碎原生写出热点 |
| 像元循环的配置解析 | ASC/BIL→ASC/GRD 分别为 8/18/5 | 三者均为 0 | 文件配置已移出循环；动态 API 仍由独立回归保护 |

优化后的 ASC 输出可见 `DecimalFormat`/`FloatingDecimal` 格式化开销，另有预测与二进制解码开销。优化进程较短，单次只有 26–50 个采样，且包含启动/JIT；“0 样本”只表示本次没有观察到，不能将这些比例当作精确耗时分解。

第一轮指定的主要开销已有直接证据消除。第二轮应先用更大栅格、实际复杂模型和目标存储测量稳定热点，再选择：

- 单核预测计算占主导时，使用现有块接口实现分块读取、独立状态并行计算、顺序写出。
- 特征求值仍占主要 CPU 时，优先紧凑特征表示和按特征类型计算。
- 解压或实际存储吞吐占主导时，优先共享输入块、缓存复用和读写流水线。

本轮没有证据足以直接决定上述哪一项应当先实施；格式化开销也应纳入下一次测量。

## 重现命令与来源

在项目根目录执行；构建需要 Python 3.8+、JDK 8+，基准需要带 HPROF 的 Java 8 运行时。其他平台用 `python` 替代 `py` 并修改工具链路径。

```powershell
py scripts/build.py --source upstream/Maxent --output build/original --repair-upstream-extractor
py scripts/build.py --tests density.RasterIoTest density.ProjectionKernelTest --artifact build/maxent-round1.jar
py scripts/build.py --output build/repro --tests density.RasterIoTest density.ProjectionKernelTest
py scripts/test_build_guards.py
py scripts/regression.py
py scripts/benchmark.py --java 'C:/Program Files/Java/jre1.8.0_481/bin/java.exe' --repeats 3
py scripts/package.py
```

构建脚本可用 `--javac`、`--java` 指定工具链，详见[脚本说明](../scripts/README.md)。开发包解压后可重建，不需要访问网络；重新测量会产生与本机不同的耗时和工作集。

原发行来自用户提供的 `F:/download/maxent.zip`，保留的 JAR SHA-256 为 `4c856e55412f70c5597b03cf9aaaf27e0782e0921f937262273b68bdcb8fee5e`。源码采用保留的固定提交 `963d0114e05a39f92f832dfbe800c22442d9d8a6`，见[来源记录](../upstream/provenance.json)。工具链来自本机已安装的 JetBrains JBR 21.0.6 与 Oracle JRE 8u481，没有安装或下载工具链；版本、来源、七个工具链文件的校验值及机器信息见 [environment.json](../analysis/round1/environment.json)。

早期 `benchmark-20261110-163008` 监控到了 Oracle PATH 包装器且早于最终兼容修复，已明确作废，不用于任何最终结果。
