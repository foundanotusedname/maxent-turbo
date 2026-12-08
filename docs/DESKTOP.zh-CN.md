# MaxEnt Turbo 桌面版 v2.2.0

解压 Windows x64 发布包，双击 `MaxEnt Turbo.bat`。也可双击 `bin/maxent.bat`。软件包包含 Java 运行时，应用在本机执行计算。命令行用法仍为 `bin\maxent.bat help` 或 `bin\maxent.bat <命令> <请求>`。

脚本调用和二值化说明见[命令行与 SDK 参考](CLI_REFERENCE.zh-CN.md)和[阈值规则](THRESHOLD_RULES.zh-CN.md)。

## 工作区

- **模型训练**包含训练首页、训练参数、投影与运行参数。训练阶段默认关闭旧内核 `.mxe` 栅格输出（`outputgrids=false`），仅负责建模、模型归档（`.lambdas`、`model.json`、阈值表）与统计诊断；所有用户侧空间栅格统一由多核矩阵引擎输出为 ArcGIS/QGIS 原生可读的 Deflate 压缩 GeoTIFF（`.tif`）。自动特征默认开启，关闭后可手动选择特征类型；并支持独立开关刀切法检验（Jackknife）、响应曲线与诊断图表以按需加速训练。
- **情景自由勾选与自动联动**：选择栅格目录作为训练环境图层后，桌面端会自动将该目录作为默认勾选启用的 `current` 情景加入推理情景表（SWD CSV 背景不自动添加）。每行情景均支持独立启用勾选与输出模式覆写（`跟随全局` / `连续 + 二值` / `仅连续` / `仅二值`）；取消勾选全部情景时仅执行纯训练且不报错。
- **独立模型推理**接受模型归档目录、旧 MaxEnt 训练输出目录或独立 `.lambdas` 文件。只有 `.lambdas` 的模型可输出连续值与自定义数值二值图，规则阈值取决于已选模型、成员和尺度。
- 训练和独立推理可分别调整投影并行度、内存预算以及“跳过源栅格 SHA-256 核验”开关（适用于超大全球栅格提速）。独立推理仅导入推理所需的权重、遗漏率表和阈值来源，原报告保留在原目录。
- 训练环境与矩阵投影均原生透明支持 GeoTIFF、MXE、ASC、GRD、BIL（含 `.prj` 坐标系）输入，并统一输出 Deflate 压缩 GeoTIFF；预检会检查变量、网格和坐标系一致性。
- 重复训练采用固定种子时，可以重现每折的抽样。Bootstrap 和子抽样从同一随机序列依次抽取各折样本。
- 支持全局默认输出模式（`连续 + 二值` / `仅连续` / `仅二值`）、连续图开关（`mean.tif`、`stddev.tif`）、附加 `clamping.tif` 以及阈值规则/自定义阈值。当情景处于`仅二值`模式时，仅分配 1 字节 UInt8 通道，不压缩也不写盘任何 Float32 连续图。
- 将鼠标停在带虚线下划线的术语上可查看解释。训练、归档/校验与矩阵投影阶段均提供按计算量加权的实时百分比与平滑 ETA，日志区解除旧限速并自动快进大积压避免卡顿。
- **秒级取消与进程树清理**：点击取消后，无状态命令（预检、模型导入）立即终止；有状态训练/投影作业通过零损耗内存取消标志位在审计、归档、读块及调度边界快速退出并保留已完成检查点。若 10 秒内仍未退出，取消按钮自动切换为「强制终止」，按整棵子进程树精准清理，避免 Windows 残留后台 JVM。

## 输出与恢复

在界面指定输出根目录。假定选择 `outputs`，模型归档与矩阵产品的直接路径如下。

```text
outputs/<species>/model/
outputs/<species>/projections/<scenario>/
outputs/.maxent-jobs/
```

`.maxent-jobs` 保存作业状态、日志、输入记录和恢复所需的检查点。保留整个输出根及原始输入，使用作业状态区的续跑功能。矩阵从已提交的数据块继续，未完成的训练阶段由引擎重新开始。物种与情景 ID 作为路径组成部分，界面可单独显示情景别名。

## 构建

从源码构建需要 Python 3.8+ 与 JDK 8+。下载官方 FlatLaf 3.4.1 JAR 和 Eclipse Temurin Windows x64 JRE ZIP，并取得运行时的官方 SHA-256，然后运行以下命令。

```powershell
py scripts/package_desktop.py --edition zh-CN --flatlaf-jar C:/deps/flatlaf-3.4.1.jar --runtime-zip C:/deps/OpenJDK21U-jre_x64_windows_hotspot.zip --runtime-sha256 <官方SHA256>
```

中文版位于 `dist/maxent-turbo-desktop-v2.2.0-windows-x64-zh-CN/`，ZIP 使用同名文件。省略 `--edition` 时同时构建中英文版。可用 `--output-directory` 指定构建暂存目录及解压目录和 ZIP 的存放位置。包内 `MANIFEST.sha256` 记录内容文件的校验值。可选的 `--backend-jar` 接受从当前源码构建的 CLI JAR。
