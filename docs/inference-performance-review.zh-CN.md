# Maxent 3.4.4：生成适生区的推理性能分析

分析日期：2026-11-10。对象为原版发行 JAR，业务源码未修改。这里的推理指读取已有 `.lambdas` 后生成栅格预测；计时中不包含模型训练、PNG、MESS、响应曲线或 jackknife。

## 结论

当前实现已考虑流式读取和环境栅格缓存，常规栅格投影的工作内存较省；吞吐优化仍有明显空间。已通过采样确认的突出问题是 **GRD/BIL 路径按字节进行无缓冲文件 I/O**。在命中 MXE 输入缓存且输出 ASC 的路径中，浮点格式化、反复查询参数和逐特征计算均出现在采样中，但本轮样本量不足以对它们的占比作精确排序。

独立于 I/O，还存在两层可从代码确认的重复计算：默认 clamping 使一次预测调用执行两次特征求和；二进制写出又为同一像元调用预测两次。优化应先处理这些明确的重复和小粒度 I/O，再考虑分块并行与特征表示。

## 1. 已有的优化

- **行式读取：** `LazyGrid.currentRow` 只保留当前行，按栅格行顺序推进。稳态栅格输入内存主要随“变量数 × 行宽”增长，不需要创建完整的像元×特征矩阵。首次缓存生成等路径可能另有整幅栅格的临时内存。
- **ASC 缓存：** `Project.newGrid()` 调用 `Extractor.CachedGridFilename()`，可复用压缩的 MXE 文件，避免每次重新解析 ASC 文本。MXE 读取仍需解压，并非全图驻留内存。
- **模型预解析：** `.lambdas` 在遍历像元之前解析为特征对象和权重数组；各特征复用图层对象。图层名称到对象的 HashMap 查询主要发生在构建阶段。
- **零权重跳过：** `plainsum()` 已跳过 `lambda == 0` 的特征求值，但依然遍历整个权重数组。
- **同像元写预测与 clamping 图：** clamping 图复用刚刚计算的截断/未截断结果，主体路径不必为第二张图重新扫描全部输入。

相关入口：[Project.java:93](../upstream/Maxent/density/Project.java#L93)、[LazyGrid.java:30](../upstream/Maxent/density/LazyGrid.java#L30)、[GridWriter.java:293](../upstream/Maxent/density/GridWriter.java#L293)。

## 2. 实测条件与结果

- Oracle JRE 8u481，64 位，`-Xmx256m`，原版 JAR。
- 合成栅格 512×512，共 262,144 个有效像元，两个连续环境变量。
- 使用前一轮训练产生的同一个模型：15 个特征记录，其中 13 个权重非零。
- 使用独立的 `density.Project` 入口。clamping 保持默认开启；所有计时均关闭 clamping 图输出。
- 每项热条件运行两次，表中为中位数；每次都启动新的 JVM，包含启动与 JIT 成本，没有清除操作系统文件缓存。
- “ASC 输入命中缓存”实际读取的是 Maxent 的 MXE 缓存文件；BIL 输入的值与 ASC 输入解析后的 float 值一致。

| 输入 | 输出 | 两次运行中位数 |
| --- | --- | ---: |
| ASC，命中 MXE 缓存 | ASC | 1.1935 秒 |
| ASC，命中 MXE 缓存 | MXE | 1.1456 秒 |
| ASC，命中 MXE 缓存 | GRD + GRI | 5.6230 秒 |
| BIL | ASC | 19.0037 秒 |

首次 ASC 输入建缓存、输出 ASC 的单次观测为 1.5377 秒，不能视为稳定的冷启动基准。另有关闭 `doClamp` 的诊断对照，中位数为 1.1033 秒；关闭 clamping 会改变越界输入的预测语义，不作为等价加速方案。

BIL 与命中缓存的 ASC 输入生成的 ASC 文件逐字节一致。GRD 中的 float 预测与 ASC 数字比较，最大绝对差小于 `5.1e-7`，符合本轮 ASC 输出的文本舍入精度。不同机器、模型特征数、数据量和存储条件可能有不同的耗时比例，这些结果不用于推断统一的实际业务加速倍数。

实际命令见 [timings.json](../analysis/inference/timings.json)，校验及摘要见 [summary.json](../analysis/inference/summary.json)。

## 3. 瓶颈一：GRD/BIL 无缓冲的逐字节读写

### 输入

[LazyGrid.java:148](../upstream/Maxent/density/LazyGrid.java#L148)：

```java
leobjin = new LittleEndianInputStream(new FileInputStream(gri));
```

`LittleEndianInputStream.readFloat()` 经 `readInt()` 调用底层 `in.read()` 四次。底层直接是文件流，因此 float32 的每个值会产生四次单字节读取调用。

BIL 采样记录共 1,140 个样本，其中 1,079 个（约 **94.65%**）位于这条单字节文件读取路径。主要栈为：

```text
FileInputStream.read0
  ← LittleEndianInputStream.readInt / readFloat
  ← LazyGrid.readRowGRD
  ← Project$3.hasData
  ← GridWriter.writeASC
```

### 输出

[GridWriter.java:107](../upstream/Maxent/density/GridWriter.java#L107)：

```java
out = new LittleEndianOutputStream(new FileOutputStream(grifile));
```

`writeFloat()` 经 `writeInt()` 调用底层 `out.write(int)` 四次，写出一个 float 不是一次批量写入。

GRD 采样记录共 349 个样本，其中 320 个（约 **91.69%**）位于上述单字节写出路径。主要栈为：

```text
FileOutputStream.write
  ← LittleEndianOutputStream.writeInt / writeFloat
  ← GridWriter.writeBinary
  ← GridWriter.writeGrids
```

这解释了为何本次二进制 GRD 输出明显慢于 ASC。它反映的是当前实现的小粒度调用开销；采样比例不是精确的墙钟时间占比。

**首选优化：** 在 little-endian 流外侧增加明确的输入/输出缓冲，再评估按行或按块读写 float 数组。应验证像元顺序、字节序、NODATA、数值及元数据一致；对数据文件要求逐字节相同。尚未修改实现或测量修改后的收益。

## 4. 瓶颈二：同一像元重复执行完整预测

### clamping 默认计算两遍

[Project.java:293](../upstream/Maxent/density/Project.java#L293) 中，默认 `doClamp=true` 时：

```text
pred(clamped)
pred(unclamped)
结合 minClamping、fadeByClamping 等选项得到结果
```

两次 `pred()` 都调用 `plainsum()`，遍历特征并计算输出变换。即使没有输出 clamping 图、`minClamping=false`、`fadeByClamping=false`，仍会计算未截断预测。

因此，当前仅设置 `writeClampGrid=false` 主要减少第二张输出文件，并不会自动消除第二遍特征求和。候选优化是在构建预测器时判断是否真的需要未截断结果，保留 clamping 的结果语义。对于没有变量/特征越界的像元，还可研究复用两路结果，但需要覆盖不同特征类型与原有舍入行为。

### 二进制输出再调用两次 eval

[GridWriter.java:197](../upstream/Maxent/density/GridWriter.java#L197) 的 `writeBinary()` 先执行：

```java
double val = grid.eval(i, j); // 更新最小/最大值
```

随后 FLOAT 分支再次执行 `grid.eval(i,j)` 来写出数据。MXE 与 GRD 的 float 预测输出均经过这条路径。

因此一个有效像元在默认 clamping 下，ASC 通常执行两次完整特征求和，二进制预测写出通常执行四次。数据读取大部分命中当前行缓冲，但特征计算、参数访问和输出变换仍会重复。

**候选优化：** 有效性判断一次、预测一次，用同一个 float 结果更新范围并写文件；如果同时输出 clamping 差值，则通过可复用的任务缓冲保存相应结果，避免每个像元创建新对象。这里的工作量减少比例不等于整个投影耗时的减少比例。

## 5. 瓶颈三：像元内的配置查询和特征调用链

`Project$3.pred()` 每次检查 `params.logistic()`、`params.cloglog()` 和 `cumulative()`，它们会读取字符串配置并调用 `toLowerCase()`。`Parameters.getParameter()` 本身也会对 key 调用 `toLowerCase()` 后查询 HashMap。`eval()` 还逐像元查询 `doClamp`。这部分确实出现在本轮 ASC 与二进制输入的采样中。

输出变换中的 `Math.exp(entropy)` 也表达为每次预测计算；是否已被 JIT 优化不能仅从源码判断。

特征求值仍采用包装对象调用：如 `ScaledGrid → SquareGrid → ClampedGrid → LazyGrid`。多个 hinge 特征可能反复访问同一个变量。同一像元的输入行数据已在内存，但调用、比较、缩放和除法仍会按特征发生。

**候选优化：**

1. 将输出变换类型、clamping 选项、prevalence 等在构建时解析为原始字段或枚举；将固定的数值系数在构建时准备好。
2. 为参与加权求和的非零权重生成紧凑数组，同时保留原有 NODATA 判定、图层支持和 clamping 元数据；不能简单删除零权重变量的全部信息。
3. 按像元/块读取变量值，再执行数组形式的特征计算。特征求和顺序、float/double 转换点及 clamping 边界都要有数值回归。

命中缓存的 ASC 采样只有 58 个样本，能看到 `DecimalFormat`、`FloatingDecimal`、`String.toLowerCase` 和 `plainsum` 等路径，不能据此断言其中某一项精确占多少或一定最慢。复杂模型下特征计算的占比可能提高，需要用真实模型另测。

## 6. 瓶颈四：投影没有随 threads 并行

`GridWriter.writeGrids()` 是顺序的行×列循环，没有调用 `ParallelRun`。当前 `threads` 主要加速部分 jackknife、响应曲线和图片任务，不能据此预期单张适生区的逐像元投影会使用多个工作线程。

直接对现有对象进行行并行不合适：`LazyGrid` 只能向前读行；`Project` 的 `doClamp`、`predclamp`、`prednoclamp` 和 `outGridHasData` 是可变共享字段。

**后续架构方向：** 环境栅格按块读入 → 计算线程使用独立预测状态 → 按顺序批量写出。多个物种或情景共享同一输入块，还能减少反复读取/解压环境数据。这属于候选架构，尚未实现或测量。

## 7. 建议优先级

| 顺序 | 优化项 | 依据 |
| --- | --- | --- |
| 1 | GRD/BIL 的缓冲与批量 I/O | 代码路径和采样同时支持；当前二进制输入/输出条件下最突出 |
| 2 | 每像元预测只求值一次；按需计算未截断预测 | 代码确认有重复，可在保留语义的条件下设定回归目标 |
| 3 | 配置解析移出热循环，固定系数预计算 | 代码与采样都能观察到反复字符串处理 |
| 4 | 分块数据流和独立工作线程 | 解决单图吞吐和多模型共享输入，但涉及读取器、预测器和写出器的边界 |
| 5 | 紧凑特征表示、特定特征组的专门求值 | 需要真实复杂模型的热点证据及更广数值回归 |

ASC 文本输出的逐数值格式化也值得后续处理。它通过 `PrintWriter` 的字符输出链写出，不能与 GRD 的底层单字节文件写出混为一谈。首次 ASC 缓存生成、MXE 解压、NODATA 稀疏程度以及 PNG/MESS 等附加产物，应在真实业务计时中分别计量。

原始 HPROF 文本、命令、合成数据、输出与采样解析均位于 [analysis/inference](../analysis/inference/)。本轮完成 14 次独立投影运行（含 3 次采样），另有 10 项输出一致性/数值检查。当前结果说明原版瓶颈，未声称已获得源码优化后的加速。
