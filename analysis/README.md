# 原版行为基线

这里保存本次架构分析使用的合成数据与运行结果，均来自用户提供的原版 Maxent 3.4.4 JAR。没有使用真实物种数据，也没有修改训练算法。

Git 基线保留合成输入、基线断言及原始发行清单。包含本机绝对路径的运行日志和实验输出保存在本地。下面的命令可重新生成基础运行产物。

| 文件/目录 | 用途 |
| --- | --- |
| `fixtures/background.csv` | 144 个背景点，两个连续变量 |
| `fixtures/samples-swd.csv` | 24 个合成出现点，附环境变量 |
| `fixtures/samples-raster.csv` | 相同位置的出现点，仅含物种与坐标 |
| `fixtures/layers/*.asc` | 12×12 栅格；左下角为一个 NODATA 单元 |
| `runs/swd-1`、`runs/swd-2` | 无界面 SWD 重复运行 |
| `runs/raster-1`、`runs/raster-2` | 无界面栅格重复运行 |
| `runs/swd-diagnostics-threads-1`、`runs/swd-diagnostics-threads-2` | 开启 jackknife 和响应曲线后的线程数对照 |
| `baseline-runs.json` | 四次基础运行的完整命令、退出码和输出文件 SHA-256 |
| `baseline-checks.json` | 十项检查：八个重复文件对照、两项预测/缺失值检查 |
| `parallel-diagnostics.json` | 两次诊断运行、文件 SHA-256 和三项线程数对照 |
| `error-behavior.json` | 不存在的输出目录：报错但退出码为 0 |
| `release-inventory.json` | 发行文件 SHA-256、字节码版本、包清单和源码规模 |
| `selected-class-structure.json` | 从发行字节码读取的关键类字段、方法描述符和类引用 |

SWD 与 ASC 的 NODATA 情况不同，因此分别保留基线，不要求两个分支训练出的模型相同。运行日志、HTML、耗时等内容可能随时间、路径或机器变化，不作为逐字节比较目标。

## 复现基础运行

在工作区根目录使用 PowerShell，创建一个新的输出目录运行。下面选项均依据源码中的参数定义和本次成功执行记录整理。

```powershell
$auditRoot = (Get-Location).Path
$auditOut = Join-Path $auditRoot ('analysis/runs/manual-swd-' + (Get-Date -Format 'yyyyMMdd-HHmmss'))
New-Item -ItemType Directory -Path $auditOut | Out-Null
$auditArgs = @(
    '-Djava.awt.headless=true'
    '-Xmx256m'
    '-jar'
    (Join-Path $auditRoot 'distribution/maxent/maxent.jar')
    'visible=false'
    'warnings=false'
    'plots=false'
    'pictures=false'
    'askoverwrite=false'
    'randomseed=false'
    'threads=1'
    'cache=false'
    'appendtoresultsfile=false'
    ('outputdirectory=' + $auditOut)
    ('samplesfile=' + (Join-Path $auditRoot 'analysis/fixtures/samples-swd.csv'))
    ('environmentallayers=' + (Join-Path $auditRoot 'analysis/fixtures/background.csv'))
)
& java @auditArgs
$LASTEXITCODE
```

栅格输入使用 `samples-raster.csv` 和 `fixtures/layers` 目录。诊断对照另外设置 `jackknife=true`、`responsecurves=true`、`writeplotdata=true`，分别运行 `threads=1` 与 `threads=2`。结果 JSON 中保存了实际使用的完整命令，包含本机绝对路径。

## 如何解释结果

目前十项基础检查、三项线程数对照均成立。这个小型基线只覆盖两个连续变量的默认 cloglog 输出及部分诊断流程；不证明生态学结果正确、全面兼容或具有任何性能优势。

`error-behavior.json` 则是一个失败行为记录：程序确实报告输出目录不存在，进程却返回 0。后续修复应改变这个失败场景的退出码，并保留成功训练路径的模型和预测行为。

只有发行 JAR 已实际运行；源码构建和源码修改后的回归仍待完成。

## 独立推理计时与采样

后续针对生成适生区的分析保存在 `inference/`。它使用已有模型和 512×512 合成栅格，直接调用 `density.Project`，包含 ASC/MXE/GRD 输出以及等值 BIL 输入对照。命令及计时见 [timings.json](inference/timings.json)，输出校验见 [summary.json](inference/summary.json)，HPROF 栈与采样统计见 [profiles-summary.json](inference/profiles-summary.json)。这些计时包含每次 JVM 启动成本，仅用于定位原版实现的开销。

结论及限制详见 [推理性能分析](../docs/inference-performance-review.zh-CN.md)。
