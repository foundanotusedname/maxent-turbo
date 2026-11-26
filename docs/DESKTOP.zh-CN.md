# MaxEnt Turbo 桌面版 v2.0.5

解压 Windows x64 发布包，双击 `MaxEnt Turbo.bat`。也可双击 `bin/maxent.bat`。软件包包含 Java 运行时，应用在本机执行计算。命令行用法仍为 `bin\maxent.bat help` 或 `bin\maxent.bat <命令> <请求>`。

脚本调用和二值化说明见[命令行与 SDK 参考](CLI_REFERENCE.zh-CN.md)和[阈值规则](THRESHOLD_RULES.zh-CN.md)。

## 工作区

- **模型训练**包含训练首页、训练参数、投影与运行参数。训练首页可单独训练，也可附加情景，训练后预检并投影。自动特征默认开启。关闭后可手动选择特征类型。
- **独立模型推理**接受模型归档目录或旧 MaxEnt 训练输出目录。只有 `.lambdas` 的模型可输出连续值与自定义数值二值图，规则阈值取决于已选模型、成员和尺度。
- 训练和独立推理可分别调整投影并行度和内存预算。独立推理从旧版产物导入推理所需的权重、遗漏率表和阈值来源，报告保留在原目录。
- 训练环境支持 ASC、MXE、GRD、BIL 或背景 SWD CSV。矩阵投影读取 GeoTIFF 或 MXE 并输出 GeoTIFF。训练 ASC 静态层用于矩阵投影时可提供对应的 GeoTIFF 或 MXE，预检会检查变量、网格和坐标系。
- 重复训练采用固定种子时，可以重现每折的抽样。Bootstrap 和子抽样从同一随机序列依次抽取各折样本。
- 二值化默认全部关闭。每项都由用户显式选择。多成员预测可输出均值和总体标准差。
- 将鼠标停在带虚线下划线的术语上可查看解释。训练进度按当前阶段回传。矩阵投影和续跑按已处理的块回传百分比和 ETA，计算刚开始时 ETA 可能为空。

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

中文版位于 `dist/maxent-turbo-desktop-v2.0.5-windows-x64-zh-CN/`，ZIP 使用同名文件。省略 `--edition` 时同时构建中英文版。可用 `--output-directory` 指定构建暂存目录及解压目录和 ZIP 的存放位置。包内 `MANIFEST.sha256` 记录内容文件的校验值。可选的 `--backend-jar` 接受从当前源码构建的 CLI JAR。
