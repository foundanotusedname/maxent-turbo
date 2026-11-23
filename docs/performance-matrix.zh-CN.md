# MaxEnt 矩阵投影实测

实测使用 8 个物理核心，真实数据为 `Anisoptera_costata_Korth` 的三个重复模型及 `2041–2060 / SSP245 / INM-CM5-0` 的 12 层 8400×8400 栅格。两条管线在 F 盘独立目录运行。模型包封存可跨次复用，候选投影计时从已封存模型开始。真实数据由清单绑定文件摘要和地理元数据。[单物种输入清单](../analysis/matrix/s0-one/manifest.json)

| 实测项目 | 原版 | 新版 |
| --- | ---: | ---: |
| 旧管线 UInt16 交付，含栅格校验 | 1,716.84 秒 | 62.83 秒 |
| 旧管线兼容模式计算、写出及校验 | 环境 TIFF 转 ASC 548.69 秒，重复模型聚合和压缩 244.09 秒 | Java 计算及写出 39.24 秒，投影命令 57.25 秒，独立全图对照 5.58 秒 |
| 原生 Float32 和 Byte 对照 | 原版 MXE 生成参考，636.37 秒 | 投影 50.05 秒，两个读取器全图验证后合计 102.65 秒 |
| 全部有效像元、适生像元 | 34,829,706，1,575,505 | 34,829,706，1,575,505 |

UInt16 两条管线均生成 mean、std、binary。旧版三张图、掩膜、适生面积及 clamping 统计均与兼容模式一致，端到端约 27.3 倍加速。原生 Float32 和 Byte 以原版 MXE 作为位级参考，经 `rasterio` 和 `terra` 独立读取，每张图的有效像元位模式、类别和掩膜差异均为零。两种新版模式都只解码 100,800 个唯一的物理源条带，分类与连续值共用求值结果。[旧管线对照](../analysis/matrix/candidate-one-final-legacy/report.json) · [原生位级对照](../analysis/matrix/candidate-one-final-native/comparisons.json)

旧 UInt16 三图共 29.90 MB，新版兼容模式的 Deflate 三图共 35.96 MB。两套原生和兼容产物的时间、压缩率与位保真均按各自的参考格式测量。[旧管线产物清单](../analysis/matrix/base-one/run.json) · [兼容产物清单](../analysis/matrix/candidate-one-final-legacy/comparisons.json)

## 尺寸和诊断

- 500×500、29×257、79×10007、10007×79 及完整 43200×21600 网格通过全图测试。全球尺寸核对了连续图和 Byte 图各 933,120,000 个像元，两个产品的读解压共享同一套 675 个原生条带。缩小宽栅格工作窗口并增加 JVM 预留后，全球测试进程树峰值为 687 MiB，预算 768 MiB。[规模和峰值记录](../analysis/matrix/scale-budget/report.json)
- Deflate 和 LZW 的浮点样本可无损读回。真实 BigTIFF 文件 4,295,102,920 字节，尾部数据块位于偏移 4,294,967,312，Java、`rasterio` 和 `terra` 均读取到 0.75。[格式互操作记录](../analysis/matrix/format-interop.json)
- 训练归档的 4 份 HTML、60 张图、10 份 CSV 和 3 份权重通过原版对照。PNG 与权重的 SHA-256 一致，CSV 科研字段一致，模型包搬迁后通过独立校验。[归档对照](../analysis/matrix/archive-oracle/report.json)
- 强制结束进程后复用了 8 个已提交窗口，并验证了未提交尾部截断和发布前中断。旧入口通过 122 个原版精确对照用例。[构建与恢复测试](../build/matrix-delivery/build-report.json) · [原版回归](../analysis/matrix/legacy-regression/report.json)
- 一个当前和两个未来情景通过双产品、连续单产品和二值单产品的对照。三种组合的预测调用次数相同。1000 个模型 ID 共用同一份权重和 16 个物理源块，核对了全部 1000 张 500×500 二值图，峰值工作集约 207 MiB。[产品选择测试](../analysis/matrix/projection-product-selection.txt) · [模型数量压力测试](../analysis/matrix/model-count-stress/report.json)

## 发布指标

在这组真实数据上，原生 Float32 mean 和 std 相比未压缩 Float32 分别减少 62.94% 和 62.46%，低于 90% 下限。Byte 从 Deflate 级别 1 的 861,728 字节降到级别 6 的 464,620 字节，相比未压缩 Byte 缩减 99.34%，全图分类保持一致。同一次复测复用了 12 个源摘要，额外输入摘要扫描为 0 字节。单物种的三成员投影计算及写出约 1.8 Mpixels/s。[原生产品门槛](../analysis/matrix/candidate-one-final-native/release-gates.json) · [Byte 压缩与摘要复用](../analysis/matrix/candidate-one-warm-level6/report.json)

完整输入清单已核对 184 个物种、16 个未来情景、1 个当前情景和 7 个古气候情景。原版全矩阵串行基线已停止。以首个情景的 4 个已完成物种进行了共享和独立投影对照，计入原版历史运行时间的实验总时长约 1 小时 24 分钟。全矩阵性能指标仍待在相应规模上验证。[缩小范围后的实测报告](performance-bounded.zh-CN.md) · [原版作业停止记录](../analysis/matrix/base-full-serial/run.json)
