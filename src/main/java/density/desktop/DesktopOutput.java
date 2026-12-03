package density.desktop;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextField;

import static density.DesktopText.text;
import static density.desktop.DesktopForms.add;
import static density.desktop.DesktopForms.help;
import static density.desktop.DesktopForms.labeled;
import static density.desktop.DesktopForms.row;
import static density.desktop.DesktopForms.section;

final class DesktopOutput {
    private static final String[] GLOBAL_MODES = {
        DesktopTables.Scenarios.MODE_BOTH,
        DesktopTables.Scenarios.MODE_CONTINUOUS,
        DesktopTables.Scenarios.MODE_BINARY
    };

    private final boolean training;
    private final DesktopForms.PathField directory = new DesktopForms.PathField(text("Output folder", "输出目录"), JFileChooser.DIRECTORIES_ONLY, "");
    private final JComboBox<String> scale = new JComboBox<>(DesktopModels.SCALES.toArray(new String[0]));
    private final JComboBox<String> outputMode = new JComboBox<>(new String[]{
        DesktopTables.Scenarios.modeLabel(DesktopTables.Scenarios.MODE_BOTH),
        DesktopTables.Scenarios.modeLabel(DesktopTables.Scenarios.MODE_CONTINUOUS),
        DesktopTables.Scenarios.modeLabel(DesktopTables.Scenarios.MODE_BINARY)
    });
    private final JCheckBox exportMean = new JCheckBox(text("Mean raster (mean.tif)", "连续均值图 (mean.tif)"), true);
    private final JCheckBox exportStddev = new JCheckBox(text("StdDev raster (stddev.tif, multi-fold)", "标准差图 (stddev.tif，多折时输出)"), true);
    private final JCheckBox exportClamping = new JCheckBox(text("Clamping diff (clamping.tif)", "钳制差值图 (clamping.tif)"), false);
    private final Map<String,JCheckBox> rules = new LinkedHashMap<>();
    private final JCheckBox custom = new JCheckBox(text("Custom threshold", "自定义阈值"));
    private final JTextField value = new JTextField(7);
    private final JLabel availability = new JLabel(text("Select models to see available rules.", "请选择模型以查看可用规则。"));
    private final JButton clearUnavailable = new JButton(text("Clear unavailable rules", "清除不可用规则"));

    DesktopOutput(boolean training) {
        this.training = training;
        scale.setMaximumSize(new java.awt.Dimension(220, scale.getPreferredSize().height));
        scale.setPreferredSize(new java.awt.Dimension(220, scale.getPreferredSize().height));
        outputMode.setMaximumSize(new java.awt.Dimension(220, outputMode.getPreferredSize().height));
        outputMode.setPreferredSize(new java.awt.Dimension(220, outputMode.getPreferredSize().height));
        for (String alias : DesktopModels.RULES.keySet()) rules.put(alias, new JCheckBox(alias));
        custom.addActionListener(e -> value.setEnabled(custom.isSelected()));
        value.setEnabled(false);
        value.getAccessibleContext().setAccessibleName(text("Custom threshold value", "自定义阈值数值"));
        clearUnavailable.addActionListener(e -> {
            for (JCheckBox rule : rules.values()) if (!rule.isEnabled()) rule.setSelected(false);
            clearUnavailable.setVisible(false);
        });
        clearUnavailable.setVisible(false);
    }

    JPanel view() {
        JPanel panel = section(text("Outputs and binary maps", "输出与二值图 (Outputs & Binary Maps)"));
        add(panel, labeled(text("Output folder", "输出目录 (Output Folder)"), directory, null));
        add(panel, labeled(text("Output scale", "输出尺度 (Output Scale)"), scale,
                text("Cloglog: inverse complementary log-log transformation, ranging from 0 to 1. Interpretation as probability of presence depends on assumptions about the data and sampling effort.\n"
                + "Logistic: transformation using the default prevalence, ranging from 0 to 1.\n"
                + "Cumulative: cumulative model probability mass at or below the cell's score, ranging from 0 to 100.\n"
                + "Raw: original model values normalized over the training background.\n"
                + "Binary thresholds must use the selected output scale.",
                "• Cloglog（互补对数－对数逆变换）：取值 0 到 1。能否解释为出现概率取决于数据与采样努力所满足的假设。\n"
                + "• Logistic (逻辑斯蒂变换)：使用默认出现概率 (Prevalence) 进行变换，取值 0 到 1。\n"
                + "• Cumulative (累积概率质量)：累加预测分数不高于该像元的模型质量，取值 0 到 100。\n"
                + "• Raw (原始相对指数)：以训练背景点归一化后的原始指数值。\n"
                + "（注：所有二值化阈值均自动匹配所选输出尺度）")));
        add(panel, labeled(text("Global output mode", "全局默认输出模式"), outputMode,
                text("Default GeoTIFF output mode for scenarios set to 'Follow global'. 'Binary only' allocates 1-byte UINT8 output channels and skips all Float32 continuous rasters. Individual scenarios can override this mode in the scenario table.",
                    "为情景表中选择「跟随全局」的情景指定默认 GeoTIFF 输出模式。「仅二值」仅分配 1 字节 UINT8 通道，不压缩也不写出任何 Float32 连续图。可在情景表中按情景单独覆写。")));
        add(panel, help(exportMean, text("Mean continuous GeoTIFF", "连续均值 GeoTIFF"),
                text("Writes Deflate-compressed Float32 mean suitability GeoTIFF (mean.tif) for continuous or continuous+binary scenarios.",
                    "为「仅连续」或「连续 + 二值」情景输出 Deflate 压缩的 Float32 连续均值 GeoTIFF（mean.tif）。")));
        add(panel, help(exportStddev, text("Standard deviation GeoTIFF", "标准差 GeoTIFF"),
                text("Writes Deflate-compressed Float32 standard deviation GeoTIFF (stddev.tif) when models have multiple replicates.",
                    "多折模型在「仅连续」或「连续 + 二值」情景下输出 Deflate 压缩的 Float32 标准差 GeoTIFF（stddev.tif）。")));
        add(panel, help(exportClamping, text("Clamping difference GeoTIFF", "钳制差值 GeoTIFF"),
                text("Exports clamping.tif showing the effect of clamping on continuous predictions (never written for binary-only scenarios).",
                    "为包含连续图的情景额外导出钳制差值 GeoTIFF（clamping.tif）；「仅二值」情景不会写出该图。")));
        add(panel, help(new JLabel(text("Binary thresholds", "二值化阈值 (Binary Thresholds)")), text("Binary thresholds", "二值化阈值"),
                text("Valid cells that meet or exceed the threshold are classified as suitable (1). Rule thresholds come from the model archive and must match the model members and output scale.",
                    "预测值达到或超过阈值的有效像元划为适生 (1)，否则为不适生 (0)。阈值规则来自模型训练评价表，自动匹配对应输出尺度。")));
        add(panel, help(rules.get("p10"), "p10",
                text("10th percentile training presence: Uses the 10th percentile of predictions at training presence points as the threshold.",
                    "训练出现点预测值的第 10 百分位（10th Percentile Training Presence / P10）作为二值化阈值。")));
        add(panel, help(rules.get("maxss"), "maxss",
                text("Maximum training sensitivity plus specificity: Maximizes the sum of sensitivity and specificity.",
                    "最大训练灵敏度与特异度之和阈值 (Maximum Training Sensitivity plus Specificity / MaxSS)：学术论文中最常用的综合客观阈值。")));
        add(panel, help(rules.get("mtp"), "mtp",
                text("Minimum training presence: Lowest predicted value at any training presence point.",
                    "最低训练出现样点阈值 (Minimum Training Presence / MTP)：保证 100% 样点都适生的最宽松阈值。")));
        add(panel, help(rules.get("eqss"), "eqss",
                text("Equal training sensitivity and specificity: The cutoff where sensitivity equals specificity.",
                    "等训练灵敏度与特异度阈值 (Equal Training Sensitivity and Specificity / EqSS)。")));
        add(panel, help(rules.get("balance"), "balance",
                text("Balances training omission, predicted area, and the threshold value.",
                    "平衡训练遗漏率、预测面积与阈值的规则 (Balance Training Omission, Area & Threshold)。")));
        add(panel, row(help(custom, text("Custom threshold", "自定义阈值 (Custom Threshold)"),
                text("Uses a nonnegative value on the selected output scale as the threshold.",
                    "在所选输出尺度上指定自定义非负浮点数值 (Custom Threshold) 进行二值化。")), value));
        if (!training) {
            availability.setMinimumSize(new java.awt.Dimension(120, availability.getPreferredSize().height));
            add(panel, availability);
            add(panel, clearUnavailable);
        }
        add(panel, help(new JLabel(text("Output directory structure preview", "产物目录结构预览")), text("Directory layout", "产物层级"),
                text("Previews the subfolder layout generated inside your selected output folder.", "预览所选输出目录内生成的子文件夹层级结构。")));
        if (training) add(panel, shrinkableLabel(text("<html>• <b>Model archive</b>: outputs/&lt;species&gt;/model/</html>",
                "<html>• <b>模型归档</b>：outputs/&lt;species&gt;/model/</html>")));
        add(panel, shrinkableLabel(text("<html>• <b>Projections</b>: outputs/&lt;species&gt;/projections/&lt;scenario&gt;/</html>",
                "<html>• <b>情景预测</b>：outputs/&lt;species&gt;/projections/&lt;scenario&gt;/</html>")));
        return panel;
    }

    private static JLabel shrinkableLabel(String html) {
        JLabel label = new JLabel(html);
        label.setMinimumSize(new java.awt.Dimension(120, label.getPreferredSize().height));
        return label;
    }

    void onScaleChange(Runnable update) {
        scale.addActionListener(e -> update.run());
    }

    void updateRules(List<Map<String,Object>> models) {
        if (training) return;
        boolean blocked = false;
        boolean unavailable = false;
        String selectedScale = (String) scale.getSelectedItem();
        for (Map.Entry<String,JCheckBox> entry : rules.entrySet()) {
            boolean allowed = !models.isEmpty();
            for (Map<String,Object> model : models) {
                Object values = DesktopJobs.object(model.get("thresholds")).get(selectedScale);
                allowed &= DesktopJobs.items(values).contains(entry.getKey());
            }
            JCheckBox check = entry.getValue();
            check.setEnabled(allowed);
            blocked |= check.isSelected() && !allowed;
            unavailable |= !allowed;
        }
        clearUnavailable.setVisible(blocked);
        availability.setText(models.isEmpty() ? text("Select models to see available rules.", "请选择模型以查看可用规则。") : unavailable
                ? text("<html>Disabled rules lack a threshold for the selected models and scale.</html>",
                    "<html>已禁用的规则缺少与所选模型及输出尺度匹配的阈值。</html>")
                : text("The selected models support these rules.", "所选模型支持这些规则。"));
    }

    String globalOutputMode() {
        int idx = outputMode.getSelectedIndex();
        return idx >= 0 && idx < GLOBAL_MODES.length ? GLOBAL_MODES[idx] : DesktopTables.Scenarios.MODE_BOTH;
    }

    void setGlobalOutputMode(String mode) {
        for (int i = 0; i < GLOBAL_MODES.length; i++) {
            if (GLOBAL_MODES[i].equalsIgnoreCase(mode)) {
                outputMode.setSelectedIndex(i);
                return;
            }
        }
        outputMode.setSelectedIndex(0);
    }

    void populate(Map<String,Object> config) {
        Path output = directory.value();
        if (output == null) throw new IllegalArgumentException(text("Select an output folder.", "请选择输出目录。"));
        config.put("outputDirectory", output);
        config.put("outputScale", scale.getSelectedItem());
        config.put("outputMode", globalOutputMode());
        config.put("exportMean", exportMean.isSelected());
        config.put("exportStddev", exportStddev.isSelected());
        config.put("clampingProduct", exportClamping.isSelected());
        List<String> selected = new ArrayList<>();
        for (Map.Entry<String,JCheckBox> entry : rules.entrySet()) {
            JCheckBox check = entry.getValue();
            if (!check.isSelected()) continue;
            if (!check.isEnabled()) throw new IllegalArgumentException(
                text("Clear the unavailable rule ", "请清除不可用规则 ") + entry.getKey() + text(".", "。"));
            selected.add(entry.getKey());
        }
        config.put("thresholds", selected);
        if (custom.isSelected()) {
            try {
                double number = Double.parseDouble(value.getText().trim());
                if (!Double.isFinite(number) || number < 0) throw new NumberFormatException();
                config.put("customThreshold", number);
            } catch (NumberFormatException invalid) {
                throw new IllegalArgumentException(text("Enter a finite, nonnegative custom threshold.", "请输入有限的非负自定义阈值。"));
            }
        }
    }
}
