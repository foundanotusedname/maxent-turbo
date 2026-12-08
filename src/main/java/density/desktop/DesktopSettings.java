package density.desktop;

import java.awt.BorderLayout;
import java.awt.GridLayout;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import javax.swing.BorderFactory;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.JToggleButton;

import static density.DesktopText.text;
import static density.desktop.DesktopForms.add;
import static density.desktop.DesktopForms.help;
import static density.desktop.DesktopForms.labeled;
import static density.desktop.DesktopForms.section;
import static density.desktop.DesktopForms.stack;

final class DesktopSettings {
    private static int availableCores() {
        return Math.max(1, Runtime.getRuntime().availableProcessors());
    }

    private static int defaultParallelism() {
        int cores = availableCores();
        return Math.max(1, cores <= 2 ? 1 : cores - 2);
    }

    private static int defaultWorkerHeapMiB() {
        int cores = availableCores();
        int mib = cores * 512;
        return Math.min(32768, Math.max(1024, mib));
    }

    private static int defaultProjectionBudgetMiB() {
        int cores = availableCores();
        int mib = Math.max(2048, cores * 256);
        return Math.min(8192, mib);
    }

    private final Map<String,Supplier<?>> options = new LinkedHashMap<>();
    private final JCheckBox automatic = new JCheckBox(text("Auto features", "自动特征"), true);
    private final JCheckBox extrapolate = new JCheckBox(text("Allow extrapolation", "允许外推"), true);
    private final JCheckBox clamp = new JCheckBox(text("Enable clamping", "启用钳制"), true);
    private final JCheckBox fade = new JCheckBox(text("Fade by clamping", "按钳制差值衰减预测"));
    private final NumberField workerHeap = integer(text("Training JVM heap (MiB)", "训练 JVM 堆（MiB）"),
        String.valueOf(defaultWorkerHeapMiB()), 32, 65536);
    private final ProjectionResources projectionResources = new ProjectionResources();
    private final DesktopForms.PathField bias = new DesktopForms.PathField(text("Bias raster", "采样偏差栅格"), JFileChooser.FILES_ONLY,
        text("Training rasters (ASC, MXE, GRD, BIL)", "训练栅格（ASC、MXE、GRD、BIL）"), "asc", "mxe", "grd", "bil");
    private final DesktopForms.PathField testSamples = new DesktopForms.PathField(text("Test samples CSV", "测试样点 CSV"), JFileChooser.FILES_ONLY,
        text("CSV files", "CSV 文件"), "csv");

    JComponent trainingPage() {
        JPanel features = section(text("Feature classes", "特征类型 (Feature Classes)"));
        options.put("autofeature", automatic::isSelected);
        add(features, help(automatic, text("Auto features", "自动特征 (Auto Features)"),
            text("Automatically limits eligible feature classes by sample size: Linear (all sizes), Quadratic (>=10 samples), Hinge (>=15 samples), Product and Threshold (>=80 samples). Turn this off to select manually.",
                "按样点数自动限制候选特征：线性（所有样点）、二次项（≥10 个样点）、铰链（≥15 个样点）、乘积与阈值（≥80 个样点）。关闭此选项可手动自选特征。")));
        List<JCheckBox> candidates = new ArrayList<>();
        candidates.add(feature(features, "linear", text("Linear", "线性 (Linear)"), true,
            text("Uses the original predictor values as linear terms.", "将预测变量的原始值用作线性项。")));
        candidates.add(feature(features, "quadratic", text("Quadratic", "二次项 (Quadratic)"), true,
            text("Uses squared predictor values to allow curved responses.", "使用预测变量的平方项，以拟合曲线响应。")));
        candidates.add(feature(features, "product", text("Product", "乘积 (Product)"), true,
            text("Multiplies two continuous predictors to model their interaction.", "将两个连续预测变量相乘，以拟合它们的交互作用。")));
        candidates.add(feature(features, "threshold", text("Threshold", "阈值 (Threshold)"), false,
            text("Creates a feature based on whether a continuous predictor exceeds a cutoff. Binary output thresholds are set separately.",
                "根据连续预测变量是否超过切分点生成特征。输出栅格的二值化阈值另行设置。")));
        candidates.add(feature(features, "hinge", text("Hinge", "铰链 (Hinge)"), true,
            text("Creates piecewise linear features whose slope changes at a breakpoint.", "生成在切分点改变斜率的分段线性特征。")));
        JPanel limits = stack();
        NumberField quadratic = option(limits, "l2lqThreshold",
            integer(text("Minimum samples for quadratic features", "二次项最少样点数 (Quadratic Threshold)"), "10", 0, Integer.MAX_VALUE),
            text("Training sample count required for quadratic features in Auto features mode.", "自动特征模式下启用二次项所需的训练样点数（默认 10）。"));
        NumberField hinge = option(limits, "hingeThreshold",
            integer(text("Minimum samples for hinge features", "铰链特征最少样点数 (Hinge Threshold)"), "15", 0, Integer.MAX_VALUE),
            text("Training sample count required for hinge features in Auto features mode.", "自动特征模式下启用铰链特征所需的训练样点数（默认 15）。"));
        NumberField product = option(limits, "lq2lqptThreshold",
            integer(text("Minimum samples for product and threshold features", "乘积与阈值特征最少样点数 (Product & Threshold)"), "80", 0, Integer.MAX_VALUE),
            text("Training sample count required for product and threshold features in Auto features mode. The threshold feature class must also be enabled.",
                "自动特征模式下启用乘积和阈值特征所需的训练样点数（默认 80）。"));
        Runnable updateFeatures = () -> {
            boolean useAuto = automatic.isSelected();
            candidates.forEach(candidate -> candidate.setEnabled(!useAuto));
            quadratic.field.setEnabled(useAuto);
            hinge.field.setEnabled(useAuto);
            product.field.setEnabled(useAuto);
        };
        automatic.addItemListener(e -> updateFeatures.run());
        updateFeatures.run();
        add(features, disclosure(text("Auto features sample thresholds", "自动特征样点数阈值 (Sample Thresholds)"), limits));

        JPanel optimization = section(text("Regularization and optimization", "正则化与优化 (Regularization & Optimization)"));
        option(optimization, "betaMultiplier", decimal(text("Regularization multiplier", "正则化倍数 (Regularization Multiplier)"), "1", n -> n >= 0),
            text("Scales the automatic regularization coefficients. Larger values generally produce simpler models.",
                "为自动估计的正则化系数乘以同一倍数。较大的倍数通常会使模型更简单。"));
        option(optimization, "maximumiterations", integer(text("Maximum iterations", "最大迭代次数 (Maximum Iterations)"), "500", 1, Integer.MAX_VALUE),
            text("Maximum number of iterations allowed for model optimization.", "模型优化允许的最大迭代次数。"));
        option(optimization, "convergenceThreshold", decimal(text("Convergence threshold", "收敛阈值 (Convergence Threshold)"), "0.00001", n -> n >= 0),
            text("Stops optimization when the improvement in loss between iterations falls below this value.",
                "相邻两次迭代的损失改善量低于此值时停止优化。"));
        option(optimization, "defaultprevalence", decimal(text("Default prevalence", "默认出现概率 (Default Prevalence)"), "0.5", n -> n > 0 && n < 1),
            text("Prevalence used for the logistic output transformation. Enter a value strictly between 0 and 1.",
                "用于 Logistic 输出变换的出现概率，请输入严格介于 0 和 1 之间的值。"));
        JPanel coefficients = stack();
        beta(coefficients, "beta_lqp", text("Linear, quadratic, and product beta", "线性、二次项与乘积的 β (Beta LQP)"));
        beta(coefficients, "beta_categorical", text("Categorical beta", "分类变量的 β (Beta Categorical)"));
        beta(coefficients, "beta_threshold", text("Threshold beta", "阈值特征的 β (Beta Threshold)"));
        beta(coefficients, "beta_hinge", text("Hinge beta", "铰链特征的 β (Beta Hinge)"));
        add(optimization, disclosure(text("Regularization by feature class", "分特征类型的正则化系数 (Beta Coefficients)"), coefficients));

        JPanel background = section(text("Presence and background points", "出现样点与背景点 (Presence & Background)"));
        option(background, "maximumbackground", integer(text("Maximum background points", "背景点数上限 (Max Background Points)"), "10000", 1, Integer.MAX_VALUE),
            text("MaxEnt samples background points if the number of available points exceeds this limit.",
                "可用点数超过此上限时，MaxEnt 对背景点进行抽样。"));
        option(background, "nodata", integer(text("SWD NoData value", "SWD 缺失值标记 (NoData)"), "-9999", Integer.MIN_VALUE, Integer.MAX_VALUE),
            text("Integer that marks missing environmental data in Samples With Data (SWD) tables. GeoTIFF NoData is identified in the raster metadata.",
                "使用此整数在附带环境数据的样点表（SWD）中标记缺失值。GeoTIFF 的缺失值标记记录在栅格元数据中。"));
        feature(background, "removeDuplicates", text("Remove duplicate presence records", "移除重复出现记录 (Remove Duplicates)"), true,
            text("Removes duplicates by grid cell for raster inputs and by coordinates for tabular inputs.",
                "栅格输入按像元去重，表格输入按坐标去重。"));
        feature(background, "allowpartialdata", text("Allow partially missing environmental data", "允许部分环境变量缺失 (Allow Partial Data)"), false,
            text("Includes samples with valid values for at least one environmental predictor.",
                "只要至少一个环境预测变量有有效值，即可纳入该样点。"));
        JCheckBox addPresence = feature(background, "addSamplesToBackground", text("Add presence points to background", "将出现样点加入背景 (Add Presence to Background)"), true,
            text("Adds training presence points whose combinations of environmental values are absent from the background.",
                "将背景中尚无相同环境变量组合的训练出现样点加入背景。"));
        JCheckBox addAll = feature(background, "addAllSamplesToBackground", text("Add all presence points", "加入所有出现样点 (Add All Presence)"), false,
            text("Also adds training presence points whose combinations of environmental values already occur in the background.",
                "也加入背景中已有相同环境变量组合的训练出现样点。"));
        addPresence.addItemListener(e -> addAll.setEnabled(addPresence.isSelected()));
        add(background, labeled(text("Bias raster (optional)", "采样偏差栅格（可选，Bias Raster）"), bias,
            text("Weights background sampling to account for survey effort or sampling bias when training with raster inputs.",
                "在使用栅格训练时为背景采样加权，以反映调查力度或采样偏差。")));

        JPanel replication = section(text("Replication and validation", "重复运行与验证 (Replication & Validation)"));
        JComboBox<String> strategy = new JComboBox<>(new String[]{
            text("Cross-validation", "交叉验证 (Cross-validation)"), text("Bootstrap", "有放回抽样 (Bootstrap)"), text("Subsample", "子抽样 (Subsample)")});
        strategy.setMaximumSize(new java.awt.Dimension(220, strategy.getPreferredSize().height));
        String[] names = {"Crossvalidate", "Bootstrap", "Subsample"};
        options.put("replicatetype", () -> names[strategy.getSelectedIndex()]);
        add(replication, labeled(text("Replicate method", "重复运行方式 (Replicate Method)"), strategy,
            text("Cross-validation holds out each fold in turn. Bootstrap samples with replacement. Subsample holds out a specified share of points in each run.",
                "交叉验证依次留出各折。有放回抽样允许重复抽取同一样点。子抽样每次留出指定比例的样点。")));
        option(replication, "replicates", integer(text("Replicates", "重复运行次数 (Replicates / Folds)"), "1", 1, 10000),
            text("Number of models trained per species. For cross-validation, this also sets the number of folds.",
                "每个物种训练的模型数。采用交叉验证时，此值也是折数。"));
        option(replication, "randomTestPoints", integer(text("Random test points (%)", "随机测试样点比例 (Random Test Points %)"), "0", 0, 99),
            text("Percentage of samples randomly held out for validation. Cross-validation uses folds, and repeated subsampling requires a positive percentage.",
                "从样点中随机留作验证的比例。交叉验证通过分折进行，重复子抽样要求此比例大于零。"));
        NumberField seedField = option(replication, "randomseedvalue",
            integer(text("Random seed", "固定随机种子 (Fixed Random Seed)"), "0", 0, Integer.MAX_VALUE),
            text("Fixed seed value used when variable random seed is disabled. Default is 0. Using a fixed seed guarantees reproducible partitions and background points.",
                "固定随机种子数值（默认 0）。使用固定种子可确保训练测试样点划分与背景抽样完全可复现。"));
        JCheckBox timeSeed = new JCheckBox(text("Use variable random seed", "使用变动随机种子 (Randomize Seed)"), false);
        options.put("randomseed", timeSeed::isSelected);
        add(replication, help(timeSeed, text("Variable random seed", "变动随机种子 (Variable Seed)"),
            text("Uses the system clock to generate a different seed each run. Disables the fixed seed above.",
                "使用系统时钟作为变动种子，每次运行产生不同的样点划分与背景抽样。勾选后将忽略上方固定的随机种子。")));
        timeSeed.addItemListener(e -> seedField.field.setEnabled(!timeSeed.isSelected()));
        add(replication, labeled(text("Test samples CSV (optional)", "测试样点 CSV（可选，Test Samples CSV）"), testSamples,
            text("Uses a separate presence CSV to compute evaluation metrics. This file takes precedence over the random test percentage.",
                "使用独立的出现样点 CSV 计算评价指标。提供文件时优先使用该文件。")));
        return columns(features, optimization, background, replication);
    }

    JComponent projectionPage() {
        JPanel prediction = section(text("Scenario projection", "情景投影"));
        add(prediction, help(extrapolate, text("Extrapolation", "外推"),
            text("Allows predictions outside the environmental ranges observed during training.", "允许在训练时观测到的环境变量范围之外做预测。")));
        add(prediction, help(clamp, text("Clamping", "钳制"),
            text("Limits predictor values outside their training ranges to the nearest observed boundary.", "将超出训练范围的预测变量值限制在最近的训练边界。")));
        add(prediction, help(fade, text("Fade by clamping", "按钳制差值衰减预测"),
            text("Reduces predictions by the difference between predictions with and without clamping.", "按启用和关闭钳制所得预测值的差异衰减预测。")));

        JPanel resources = section(text("Compute resources", "计算资源"));
        option(resources, "threads", integer(text("Training threads", "训练线程数"),
            String.valueOf(defaultParallelism()), 1, 10000),
            text("Number of threads available to parallel training operations such as variable importance analysis.",
                "变量重要性分析等训练操作可使用的并行线程数。"));
        add(resources, workerHeap.component(text("Maximum Java heap for the training worker, in MiB. Total memory also includes other process and engine overhead.",
            "训练工作进程的 Java 堆上限，以 MiB 计。总内存还包括其他进程及引擎开销。")));
        projectionResources.addControls(resources);
        feature(resources, "verbose", text("Verbose training log", "详细训练日志"), false,
            text("Writes additional training details to the job log.", "将更多训练细节写入作业日志。"));

        JPanel diagnostics = section(text("Training diagnostics and plots", "训练诊断与图表"));
        add(diagnostics, help(new JLabel(text("Archived reports, response curves, and jackknife", "归档报告、响应曲线与刀切法")),
            text("Training vs. GeoTIFF projection", "训练与空间出图解耦"),
            text("Training saves model archives (.lambdas, model.json, threshold tables) and optional diagnostics without writing legacy .mxe prediction rasters. All spatial prediction maps are exported as Deflate GeoTIFFs by the Matrix Projection engine.",
                "训练阶段仅导出模型归档（.lambdas、model.json 与阈值表）与可选诊断报告，不再生成旧版 .mxe 预测图。所有空间栅格图均由矩阵投影引擎统一输出为 Deflate 压缩 GeoTIFF。")));
        feature(diagnostics, "jackknife", text("Jackknife variable importance", "刀切法变量重要性 (Jackknife)"), true,
            text("Trains leave-one-out and single-variable sub-models to measure variable importance. Uncheck for fast modeling (cuts training time by ~80%-90% while keeping .lambdas, AUC, and thresholds 100% identical).",
                "训练留一法与单变量子模型以评估变量重要性。取消勾选可进入快速建模模式（训练耗时直降约 80%–90%，同时保持 .lambdas、AUC 与全部阈值 100% 逐字节一致）。"));
        feature(diagnostics, "responsecurves", text("Response curves", "响应曲线 (Response Curves)"), true,
            text("Generates marginal and single-variable response curves for each environmental predictor. Unchecking skips single-variable sub-models without affecting the main model.",
                "为每个环境变量生成边际与单变量响应曲线。取消勾选可跳过单变量子模型训练，不影响主模型权重与阈值。"));
        feature(diagnostics, "plots", text("ROC, omission, and jackknife PNG plots", "ROC、遗漏率与刀切法 PNG 图表 (Plots)"), true,
            text("Renders diagnostic PNG plots inside the archived diagnostics folder.",
                "在归档诊断目录中渲染 ROC、遗漏率与刀切法 PNG 图表。"));
        feature(diagnostics, "writeBackgroundPredictions", text("Export background predictions (CSV)", "导出背景点预测值（CSV）"), false,
            text("Stores predictions at individual background points for troubleshooting or further analysis.",
                "保存各背景点的预测值，用于排查问题或进一步分析。"));
        JPanel display = stack();
        feature(display, "logscale", text("Log colors for Raw and Cumulative images", "Raw 和 Cumulative 图像使用对数配色"), true,
            text("Uses a logarithmic color scale for output images. Raster predictions retain their selected output scale.",
                "输出图像使用对数配色，栅格预测值沿用所选输出尺度。"));
        feature(display, "responseCurvesExponent", text("Show exponent in response curves", "响应曲线显示指数项"), false,
            text("Plots the exponent in place of the logistic prediction value.", "使用指数项绘制响应曲线。"));
        option(display, "adjustsampleradius",
            integer(text("Sample marker radius adjustment (pixels)", "样点标记半径调整（像素）"), "0", -999, 999),
            text("Adds the specified number of pixels to the default sample marker radius in diagnostic images.",
                "将指定的像素数加到诊断图中的默认样点标记半径上。"));
        add(diagnostics, disclosure(text("Plot display options", "图表显示选项"), display));
        return columns(prediction, resources, diagnostics, null);
    }

    Map<String,Object> options() {
        Map<String,Object> result = new LinkedHashMap<>();
        options.forEach((key, supplier) -> {
            Object value = supplier.get();
            if (value != null) result.put(key, value);
        });
        Path biasFile = bias.value();
        if (biasFile != null) result.put("biasFile", biasFile.toString());
        Path testFile = testSamples.value();
        if (testFile != null) result.put("testSamplesFile", testFile.toString());
        if (Boolean.FALSE.equals(result.get("addSamplesToBackground"))) result.put("addAllSamplesToBackground", false);
        if ("Subsample".equals(result.get("replicatetype")) && (int) result.get("replicates") > 1
            && (int) result.get("randomTestPoints") == 0) {
            throw new IllegalArgumentException(text("Repeated subsampling requires a positive random test percentage.",
                "重复子抽样要求随机测试样点比例大于零。"));
        }
        result.putAll(predictionOptions());
        return result;
    }

    Map<String,Object> predictionOptions() {
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("extrapolate", extrapolate.isSelected());
        result.put("doclamp", clamp.isSelected());
        result.put("fadebyclamping", fade.isSelected());
        return result;
    }

    Map<String,Object> projectionResources() {
        return projectionResources.values();
    }

    Object workerHeap() { return workerHeap.value(); }

    private JCheckBox feature(JPanel panel, String key, String title, boolean selected, String explanation) {
        JCheckBox check = new JCheckBox(title, selected);
        options.put(key, check::isSelected);
        add(panel, help(check, title, explanation));
        return check;
    }

    private NumberField option(JPanel panel, String key, NumberField field, String explanation) {
        options.put(key, () -> field.field.isEnabled() ? field.value() : null);
        add(panel, field.component(explanation));
        return field;
    }

    private void beta(JPanel panel, String key, String title) {
        option(panel, key, decimal(title, "-1", n -> true),
            text("Sets the regularization coefficient for this feature class. A negative value lets MaxEnt estimate it automatically.",
                "设置此特征类型的正则化系数。负值表示由 MaxEnt 自动估计。"));
    }

    private static JPanel columns(JPanel first, JPanel second, JPanel third, JPanel fourth) {
        JPanel left = stack();
        add(left, first);
        if (third != null) add(left, third);
        JPanel right = stack();
        add(right, second);
        if (fourth != null) add(right, fourth);

        JPanel container = new JPanel(new GridLayout(1, 2, 12, 12));
        container.add(left);
        container.add(right);

        JPanel outer = DesktopForms.scrollable(720);
        outer.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));
        outer.add(container, BorderLayout.PAGE_START);
        return outer;
    }

    private static JPanel disclosure(String title, JPanel content) {
        JPanel result = new JPanel(new BorderLayout(0, 5));
        JToggleButton toggle = new JToggleButton(title);
        toggle.setHorizontalAlignment(JToggleButton.LEADING);
        content.setVisible(false);
        toggle.addActionListener(e -> {
            content.setVisible(toggle.isSelected());
            result.revalidate();
        });
        result.add(toggle, BorderLayout.PAGE_START);
        result.add(content, BorderLayout.CENTER);
        return result;
    }

    private static NumberField integer(String name, String initial, int min, int max) {
        return new NumberField(name, initial, text -> {
            int number = Integer.parseInt(text);
            if (number < min || number > max) throw new NumberFormatException();
            return number;
        });
    }

    private static NumberField decimal(String name, String initial, java.util.function.DoublePredicate range) {
        return new NumberField(name, initial, text -> {
            double number = Double.parseDouble(text);
            if (!Double.isFinite(number) || !range.test(number)) throw new NumberFormatException();
            return number;
        });
    }

    static final class ProjectionResources {
        private final NumberField parallelism = integer(text("Projection parallelism", "投影并行度"),
            String.valueOf(defaultParallelism()), 1, 128);
        private final NumberField budget = integer(text("Projection memory budget (MiB)", "投影内存预算（MiB）"),
            String.valueOf(defaultProjectionBudgetMiB()), 32, 65536);
        private final JCheckBox skipInputAudit = new JCheckBox(
            text("Skip source raster SHA-256 audit", "跳过环境栅格 SHA-256 完整性核验与审计"), false);

        void addControls(JPanel panel) {
            add(panel, parallelism.component(text("Controls concurrency in the matrix engine. Adjust for available CPU and memory.",
                "控制矩阵引擎的并行处理。可根据可用 CPU 和内存调整。")));
            add(panel, budget.component(text("Memory budget for matrix job read buffers, processing blocks, and working heap.",
                "矩阵作业用于读取缓冲区、计算块和工作堆的内存预算。")));
            add(panel, help(skipInputAudit,
                text("Skip source raster SHA-256 integrity audit", "跳过环境栅格 SHA-256 完整性核验与审计"),
                text("Skips full-file and per-block SHA-256 hashing of environmental rasters during training and projection (retains fast file size, timestamp, and grid checks) to speed up startup on large datasets.",
                    "启用后，在训练与投影开始前将跳过环境栅格源文件的全量 SHA-256 哈希核验与审计（仍保留文件大小、修改时间及空间网格对齐检查），可大幅缩短大栅格启动耗时。")));
        }

        Map<String,Object> values() {
            boolean skipAudit = skipInputAudit.isSelected();
            return DesktopJobs.map("parallelism", parallelism.value(), "memoryBudgetMiB", budget.value(),
                "inputVerification", skipAudit ? "none" : "blocks", "skipInputAudit", skipAudit);
        }
    }

    private static final class NumberField {
        private final String name;
        private final JTextField field;
        private final java.util.function.Function<String,Number> parse;

        NumberField(String name, String initial, java.util.function.Function<String,Number> parse) {
            this.name = name;
            this.parse = parse;
            field = new JTextField(initial, 12);
            field.setMaximumSize(new java.awt.Dimension(Integer.MAX_VALUE, field.getPreferredSize().height));
            field.getAccessibleContext().setAccessibleName(name);
        }

        JComponent component(String explanation) { return labeled(name, field, explanation); }

        Number value() {
            try { return parse.apply(field.getText().trim()); }
            catch (NumberFormatException invalid) { throw new IllegalArgumentException(name + text(" is outside the valid range.", "超出有效范围。")); }
        }
    }
}
