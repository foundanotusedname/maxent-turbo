package density.desktop;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Component;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GraphicsConfiguration;
import java.awt.GraphicsEnvironment;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.MouseInfo;
import java.awt.PointerInfo;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.swing.BorderFactory;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JToggleButton;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.Timer;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.text.BadLocationException;

import static density.DesktopText.text;
import static density.desktop.DesktopForms.help;
import static density.desktop.DesktopForms.labeled;
import static density.desktop.DesktopForms.row;
import static density.desktop.DesktopForms.scroll;
import static density.desktop.DesktopForms.section;
import static density.desktop.DesktopForms.stack;

/** Local desktop workspaces and the persistent background-job status panel. */
public final class DesktopFrame extends JFrame {
    private final DesktopJobs jobs;
    private final CardLayout workspaceLayout = new CardLayout();
    private final JPanel workspaces = new JPanel(workspaceLayout);
    private final CardLayout actionLayout = new CardLayout();
    private final JPanel actions = new JPanel(actionLayout);
    private final DesktopSettings settings = new DesktopSettings();
    private final DesktopSettings.ProjectionResources inferenceResources = new DesktopSettings.ProjectionResources();
    private final DesktopOutput trainOutput = new DesktopOutput(true);
    private final DesktopOutput inferOutput = new DesktopOutput(false);
    private final DesktopForms.PathField samples = new DesktopForms.PathField(text("Sample CSV", "样点 CSV"), JFileChooser.FILES_ONLY,
            text("CSV files", "CSV 文件"), "csv");
    private final DesktopForms.PathField environment = new DesktopForms.PathField(text("Training environment", "训练环境"),
            JFileChooser.FILES_AND_DIRECTORIES, text("Layer folder or background SWD CSV", "图层目录或背景 SWD CSV"), "csv");
    private final DesktopForms.PathField trainingStatic = new DesktopForms.PathField(text("Static layer folder", "静态层目录"),
            JFileChooser.DIRECTORIES_ONLY, "");
    private final DesktopForms.PathField modelPath = new DesktopForms.PathField(text("Model folder or weights", "模型目录或权重文件"),
            JFileChooser.FILES_AND_DIRECTORIES, text("Model folder or MaxEnt weights", "模型目录或 MaxEnt 权重文件"), "lambdas");
    private final DesktopForms.PathField inferenceStatic = new DesktopForms.PathField(text("Static layer folder", "静态层目录"),
            JFileChooser.DIRECTORIES_ONLY, "");
    private final DesktopTables.Selection<Map.Entry<String,Integer>> species = new DesktopTables.Selection<>(
            text("Species", "物种"), text("Points", "点位数量"),
            Map.Entry::getKey, entry -> String.valueOf(entry.getValue()), entry -> true);
    private final DesktopTables.Selection<Map<String,Object>> models = new DesktopTables.Selection<>(text("Species model", "物种模型"),
            model -> String.valueOf(model.get("label")), DesktopFrame::describeModel, model -> Boolean.TRUE.equals(model.get("ready")));
    private final DesktopTables.Layers layers = new DesktopTables.Layers();
    private final DesktopTables.Scenarios trainingScenes = new DesktopTables.Scenarios();
    private final DesktopTables.Scenarios inferenceScenes = new DesktopTables.Scenarios();
    private final JCheckBox inferExtrapolate = new JCheckBox(text("Extrapolate", "允许外推 (Extrapolate)"), true);
    private final JCheckBox inferClamp = new JCheckBox(text("Apply clamping", "启用钳制 (Clamping)"), true);
    private final JCheckBox inferFade = new JCheckBox(text("Fade by clamping", "按钳制差值衰减预测 (Fade by Clamping)"));
    private final JButton train = new JButton(text("Run training", "开始训练"));
    private final JButton infer = new JButton(text("Run inference", "开始推理"));
    private final JButton preflight = new JButton(text("Preflight", "预检"));
    private final JButton resume = new JButton(text("Resume job", "续跑作业"));
    private final JButton cancel = new JButton(text("Cancel job", "取消作业"));
    private final JButton openOutput = new JButton(text("Open output folder", "打开产物目录"));
    private final JLabel status = new JLabel(text("Ready", "就绪"));
    private final JLabel eta = new JLabel("—");
    private final JProgressBar progress = new JProgressBar(0, 1000);
    private final JTextArea log = new JTextArea(7, 64);
    private Path lastJob;
    private Path resultFolder;
    private boolean busy;
    private boolean closeWhenDone;
    private boolean cancelRequested;
    private boolean forceKillMode;
    private Timer cancelEscalationTimer;
    private final EtaTracker etaTracker = new EtaTracker();
    private final Timer etaCountdownTimer;

    public DesktopFrame(DesktopJobs jobs) {
        super(DesktopMain.title(), startupDisplay());
        this.jobs = jobs;
        this.etaCountdownTimer = new Timer(1000, event -> {
            if (!busy) return;
            Long remaining = etaTracker.tick(System.nanoTime());
            if (remaining != null) eta.setText(formatDuration(remaining));
        });
        this.etaCountdownTimer.setRepeats(true);
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        fitToDisplay();
        species.setDetailWidth(85, 115, SwingConstants.TRAILING);
        Dimension etaSize = new JLabel("00:00:00").getPreferredSize();
        eta.setMinimumSize(etaSize);
        eta.setPreferredSize(new Dimension(Math.max(etaSize.width + 6, 72), etaSize.height));
        eta.setHorizontalAlignment(SwingConstants.TRAILING);
        getContentPane().add(header(), BorderLayout.NORTH);
        workspaces.add(training(), "train");
        workspaces.add(inference(), "infer");
        getContentPane().add(workspaces, BorderLayout.CENTER);
        getContentPane().add(footer(), BorderLayout.SOUTH);
        models.addTableModelListener(e -> SwingUtilities.invokeLater(this::updateRules));
        inferOutput.onScaleChange(this::updateRules);
        updateRules();
        addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent event) {
                if (!busy) {
                    dispose();
                } else if (cancelRequested) {
                    if (JOptionPane.showConfirmDialog(DesktopFrame.this,
                            text("The job is still stopping. Force terminate the background process tree and close now?",
                                    "作业仍在停止中。是否强制终止后台进程树并立即关闭？"),
                            text("Force Close MaxEnt Turbo", "强制关闭 MaxEnt Turbo"), JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION) {
                        closeWhenDone = true;
                        forceCancelJob();
                    }
                } else if (JOptionPane.showConfirmDialog(DesktopFrame.this,
                        text("Cancel the current job and close the application?", "取消当前作业并关闭应用程序？"),
                        text("Close MaxEnt Turbo", "关闭 MaxEnt Turbo"), JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION) {
                    closeWhenDone = true;
                    cancelJob();
                }
            }
        });
    }

    private static GraphicsConfiguration startupDisplay() {
        PointerInfo pointer = MouseInfo.getPointerInfo();
        return pointer == null ? GraphicsEnvironment.getLocalGraphicsEnvironment()
                .getDefaultScreenDevice().getDefaultConfiguration() : pointer.getDevice().getDefaultConfiguration();
    }

    private void fitToDisplay() {
        GraphicsConfiguration display = getGraphicsConfiguration();
        Rectangle screen = display.getBounds();
        Insets reserved = Toolkit.getDefaultToolkit().getScreenInsets(display);
        int width = Math.max(1, screen.width - reserved.left - reserved.right);
        int height = Math.max(1, screen.height - reserved.top - reserved.bottom);
        setMinimumSize(new Dimension(Math.min(860, width), Math.min(580, height)));

        int windowWidth = Math.min(1180, width);
        int windowHeight = Math.min(820, height);
        int x = screen.x + reserved.left + (width - windowWidth) / 2;
        int y = screen.y + reserved.top + (height - windowHeight) / 2;
        setBounds(x, y, windowWidth, windowHeight);
    }

    private JComponent header() {
        JPanel panel = new JPanel(new BorderLayout());
        panel.setBorder(BorderFactory.createEmptyBorder(9, 12, 3, 12));
        JLabel brand = new JLabel(DesktopMain.title());
        brand.setFont(brand.getFont().deriveFont(Font.BOLD, 19f));
        panel.add(row(brand), BorderLayout.PAGE_START);
        JPanel navigation = tabRow(new String[]{text("Model Training", "模型训练"), text("Model Inference", "独立模型推理")},
                new String[]{"train", "infer"}, id -> {
            workspaceLayout.show(workspaces, id);
            actionLayout.show(actions, id);
        });
        panel.add(navigation, BorderLayout.PAGE_END);
        return panel;
    }

    private JComponent training() {
        CardLayout layout = new CardLayout();
        JPanel screens = new JPanel(layout);
        screens.add(scroll(trainingHome()), "home");
        screens.add(scroll(settings.trainingPage()), "params");
        screens.add(scroll(settings.projectionPage()), "projection");
        JPanel wrapper = new JPanel(new BorderLayout());
        wrapper.add(tabRow(new String[]{text("Training Home", "训练首页"), text("Training Parameters", "训练参数"),
                        text("Projection and Runtime", "投影与运行参数")},
                new String[]{"home", "params", "projection"}, id -> layout.show(screens, id)), BorderLayout.PAGE_START);
        wrapper.add(screens, BorderLayout.CENTER);
        return wrapper;
    }

    private JComponent trainingHome() {
        JPanel presence = section(text("Samples and Species", "样点与物种"));
        DesktopForms.add(presence, labeled(text("Sample file", "样点文件"), samples,
                text("SWD (Samples With Data) is a CSV with environmental values after the coordinate columns. "
                        + "When the background uses SWD, presence samples need the matching variable columns.",
                        "SWD（Samples With Data）是坐标列后带有环境变量值的样点 CSV。背景使用 SWD 时，出现样点也需要对应变量列。")));
        JLabel speciesStatus = new JLabel(text("Select a sample CSV.", "请选择样点 CSV。"));
        DesktopForms.add(presence, speciesStatus);
        DesktopForms.add(presence, species.view(420));
        bindDiscovery(samples, jobs::readSpeciesCounts, species::replace, speciesStatus);

        JPanel environmental = section(text("Environmental Layers and Scenarios", "环境图层与预测情景"));
        DesktopForms.add(environmental, labeled(text("Training environment", "训练环境"), environment,
                text("Choose a folder containing ASC, MXE, GRD, or BIL rasters, or a background SWD CSV. "
                        + "MXE is the MaxEnt binary raster format.",
                        "选择含 ASC、MXE、GRD 或 BIL 栅格的目录，也可选择背景 SWD CSV。MXE 是 MaxEnt 的二进制栅格格式。")));
        JLabel layerStatus = new JLabel(text("Select a layer folder or background SWD CSV.", "请选择图层目录或背景 SWD CSV。"));
        DesktopForms.add(environmental, layerStatus);
        DesktopForms.add(environmental, help(layers.view(), text("Layer variables", "图层变量"),
                text("Categorical variables are modeled by their classes. Variables are continuous by default.",
                        "分类变量按类别建模，默认按连续变量处理。双击类型单元格可切换。"), true));
        DesktopForms.add(environmental, labeled(text("Static layer folder (optional)", "静态层目录（可选）"), trainingStatic,
                text("Put shared rasters (GeoTIFF, ASC, GRD, BIL, or MXE, such as elevation or soil) in this folder. All projection scenarios will automatically reuse them.",
                        "存放多个情景共用的栅格（GeoTIFF、ASC、GRD、BIL 或 MXE，如高程、土壤等）。所有预测情景将自动复用该目录下的同名图层。")));
        DesktopForms.add(environmental, new JLabel(text("Projection scenarios (GeoTIFF, ASC, GRD, BIL, MXE)", "预测/推理情景（GeoTIFF、ASC、GRD、BIL、MXE）")));
        DesktopForms.add(environmental, trainingScenes.view());
        bindDiscovery(environment, jobs::readTrainingLayers, layers::replace, layerStatus,
                path -> trainingScenes.syncTrainingScenario(path != null && java.nio.file.Files.isDirectory(path) ? path : null));
        return wideColumns(new double[]{0.9, 1.28, 0.94}, presence, environmental, trainOutput.view());
    }

    private JComponent inference() {
        JPanel inventory = section(text("Trained Models", "已训练模型"));
        DesktopForms.add(inventory, labeled(text("Model folder or .lambdas file", "模型目录或 .lambdas 文件"), modelPath,
                text("Accepts a model archive with model.json, a legacy MaxEnt output folder, or a weights file. "
                        + "Weights alone support continuous predictions and binary maps with a custom numeric threshold.",
                        "支持含 model.json 的模型归档、旧版 MaxEnt 产物目录和权重文件。仅有权重时仍可生成连续预测图，也可用自定义数值阈值生成二值图。")));
        JLabel modelStatus = new JLabel(text("Select a model folder or weights file.", "请选择模型目录或权重文件。"));
        DesktopForms.add(inventory, modelStatus);
        DesktopForms.add(inventory, models.view(155));
        bindDiscovery(modelPath, jobs::discoverModels, models::replace, modelStatus);

        JPanel scenarios = section(text("Projection Layers", "预测环境图层"));
        DesktopForms.add(scenarios, labeled(text("Static layer folder (optional)", "静态层目录（可选）"), inferenceStatic,
                text("Put shared rasters (GeoTIFF, ASC, GRD, BIL, or MXE, such as elevation or soil) in this folder. All projection scenarios will automatically reuse them.",
                        "存放多个情景共用的栅格（GeoTIFF、ASC、GRD、BIL 或 MXE，如高程、土壤等）。所有预测情景将自动复用该目录下的同名图层。")));
        DesktopForms.add(scenarios, new JLabel(text("Projection scenarios (GeoTIFF, ASC, GRD, BIL, MXE)", "预测/推理情景（GeoTIFF、ASC、GRD、BIL、MXE）")));
        DesktopForms.add(scenarios, inferenceScenes.view());
        DesktopForms.add(scenarios, row(help(inferExtrapolate, text("Extrapolation", "允许外推 (Extrapolate)"),
                        text("Allows predictions outside the range of environmental values observed during training.",
                                "允许在训练时观测到的环境变量范围之外进行预测。")),
                help(inferClamp, text("Clamping", "启用钳制 (Clamping)"), text("Caps out-of-range predictor values at the nearest boundary from training.",
                        "将超出训练范围的预测变量值限制在最近的训练边界。"))));
        DesktopForms.add(scenarios, row(help(inferFade, text("Fade by clamping", "按钳制差值衰减预测 (Fade by Clamping)"),
                        text("Reduces predictions by the difference between predictions with and without clamping.",
                                "按启用和关闭钳制所得预测值的差异衰减预测。"))));
        JPanel resources = section(text("Compute resources", "计算资源"));
        inferenceResources.addControls(resources);
        JPanel page = stack();
        DesktopForms.add(page, wideColumns(new double[]{1, 1}, inventory, scenarios));
        DesktopForms.add(page, wideColumns(new double[]{1}, resources));
        JPanel output = inferOutput.view();
        output.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createEmptyBorder(0, 12, 12, 12), output.getBorder()));
        DesktopForms.add(page, output);
        JPanel outer = DesktopForms.scrollable(720);
        outer.add(page, BorderLayout.PAGE_START);
        return scroll(outer);
    }

    private JComponent footer() {
        JPanel panel = stack();
        panel.setBorder(BorderFactory.createEmptyBorder(6, 14, 8, 14));
        log.setEditable(false);
        log.setLineWrap(false);
        JScrollPane logPane = scroll(log);
        logPane.setVisible(false);
        DesktopForms.add(panel, logPane);
        JButton toggleLog = new JButton(text("Show log", "显示日志"));
        toggleLog.addActionListener(e -> {
            boolean show = !logPane.isVisible();
            logPane.setVisible(show);
            toggleLog.setText(show ? text("Hide log", "隐藏日志") : text("Show log", "显示日志"));
            panel.revalidate();
        });
        JPanel line = new JPanel(new BorderLayout(9, 0));
        line.add(status, BorderLayout.LINE_START);
        line.add(help(progress, text("Progress", "进度"),
                text("Training reports progress for the current stage. Matrix projection measures overall progress across committed output blocks.",
                        "训练时显示当前阶段的进度。矩阵投影的总体进度根据已保存的输出数据块计算。"), true), BorderLayout.CENTER);
        line.add(row(help(new JLabel(text("ETA", "预计剩余时间")), text("ETA", "预计剩余时间"),
                text("Estimated time remaining, calculated from projection throughput.", "根据投影处理速度估算的剩余时间。")), eta), BorderLayout.LINE_END);
        DesktopForms.add(panel, line);

        train.addActionListener(e -> configured(JobAction.TRAINING, this::trainingConfig, jobs::train));
        infer.addActionListener(e -> configured(JobAction.INFERENCE, this::inferenceConfig, jobs::infer));
        preflight.addActionListener(e -> configured(JobAction.PREFLIGHT, this::inferenceConfig, jobs::preflight));
        resume.addActionListener(e -> chooseResume());
        cancel.addActionListener(e -> cancelJob());
        openOutput.addActionListener(e -> openOutput());
        actions.add(row(train), "train");
        actions.add(row(preflight, infer), "infer");
        JPanel toolbar = new JPanel(new BorderLayout());
        toolbar.add(row(toggleLog, openOutput, resume, cancel), BorderLayout.LINE_START);
        toolbar.add(actions, BorderLayout.LINE_END);
        DesktopForms.add(panel, toolbar);
        cancel.setEnabled(false);
        openOutput.setEnabled(false);
        progress.setStringPainted(true);
        progress.setString("—");
        progress.getAccessibleContext().setAccessibleName(text("Live job progress", "实时作业进度"));
        return panel;
    }

    private Map<String,Object> trainingConfig() {
        List<String> selectedSpecies = new ArrayList<>();
        for (Map.Entry<String,Integer> entry : species.selected()) selectedSpecies.add(entry.getKey());
        Map<String,Object> options = settings.options();
        Map<String,Object> config = DesktopJobs.map("samples", samples.value(), "environment", environment.value(),
                "species", selectedSpecies, "layers", layers.values(), "scenarios", trainingScenes.values(),
                "options", options, "workerHeapMiB", settings.workerHeap(),
                "predictionOptions", settings.predictionOptions());
        config.putAll(settings.projectionResources());
        if (trainingStatic.value() != null) config.put("staticDirectory", trainingStatic.value());
        trainOutput.populate(config);
        int reps = options.get("replicates") instanceof Number ? ((Number) options.get("replicates")).intValue() : 1;
        DesktopJobs.validateOutputConfig(config, false, reps > 1);
        return config;
    }

    private Map<String,Object> inferenceConfig() {
        List<Map<String,Object>> selected = models.selected();
        inferOutput.updateRules(selected);
        boolean replicated = selected.stream().anyMatch(m -> ((Number) m.get("memberCount")).intValue() > 1);
        Map<String,Object> config = DesktopJobs.map("models", selected, "scenarios", inferenceScenes.values(),
                "predictionOptions", DesktopJobs.map("extrapolate", inferExtrapolate.isSelected(),
                        "doclamp", inferClamp.isSelected(), "fadebyclamping", inferFade.isSelected()));
        config.putAll(inferenceResources.values());
        if (inferenceStatic.value() != null) config.put("staticDirectory", inferenceStatic.value());
        inferOutput.populate(config);
        DesktopJobs.validateOutputConfig(config, true, replicated);
        return config;
    }

    private void updateRules() {
        inferOutput.updateRules(models.selected());
    }

    private static String describeModel(Map<String,Object> model) {
        if (!Boolean.TRUE.equals(model.get("ready"))) return text("Unavailable: ", "不可用：") + model.get("error");
        String kind = (String) model.get("sourceKind");
        String label = "archive".equals(kind) ? text("Archive", "模型归档")
                : "legacy".equals(kind) ? text("Legacy output", "旧版产物") : text("Weights only", "仅权重");
        int members = ((Number) model.get("memberCount")).intValue();
        return label + " · " + members + text(members == 1 ? " member" : " members", " 个成员");
    }

    private void configured(JobAction action, Supplier<Map<String,Object>> input, ConfiguredWork task) {
        try {
            Map<String,Object> config = input.get();
            Path folder = DesktopJobs.path(config, "outputDirectory");
            execute(action, folder, events -> task.run(config, events));
        } catch (RuntimeException error) {
            message(error.getMessage(), text("Check Inputs", "检查输入"), JOptionPane.WARNING_MESSAGE);
        }
    }

    private void chooseResume() {
        JFileChooser chooser = DesktopForms.chooser(text("Select a job folder containing request.json", "选择含 request.json 的作业目录"),
                JFileChooser.DIRECTORIES_ONLY, "");
        if (lastJob != null) chooser.setSelectedFile(lastJob.toFile());
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        File selected = chooser.getSelectedFile();
        if (selected != null) execute(JobAction.RESUME, resultFolder, events -> jobs.resume(selected.toPath(), events));
    }

    private void execute(JobAction action, Path folder, Work work) {
        if (busy) return;
        setBusy(true);
        String title = action.title();
        status.setText(text("Preparing ", "正在准备") + title.toLowerCase(Locale.ROOT));
        resetEta();
        setProgress(null, false, null, null);
        appendLog(title + text(" started.", "已开始。"));
        new SwingWorker<Map<String,Object>,Map<String,Object>>() {
            @Override protected Map<String,Object> doInBackground() throws Exception {
                return work.run(event -> publish(event));
            }
            @Override protected void process(List<Map<String,Object>> events) {
                for (Map<String,Object> event : events) show(event);
            }
            @Override protected void done() {
                try {
                    Map<String,Object> result = get();
                    showResult(action, folder, result);
                } catch (ExecutionException error) {
                    Throwable cause = error.getCause();
                    if (cause instanceof CancellationException) {
                        status.setText(text("Job canceled", "作业已取消"));
                        appendLog(text("Job canceled. Resume from the job folder.", "作业已取消。可以从作业目录续跑。"));
                    } else {
                        status.setText(title + text(" failed", "失败"));
                        appendLog(details(cause));
                        if (!closeWhenDone) message(details(cause), title + text(" Failed", "失败"), JOptionPane.ERROR_MESSAGE);
                    }
                    stopProgress();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    stopProgress();
                } finally {
                    setBusy(false);
                    if (closeWhenDone) dispose();
                }
            }
        }.execute();
    }

    private void show(Map<String,Object> event) {
        switch (String.valueOf(event.get("event"))) {
            case "job":
                lastJob = Paths.get((String) event.get("jobDirectory"));
                appendLog(text("Job folder: ", "作业目录：") + lastJob);
                break;
            case "stage":
                status.setText(String.valueOf(event.get("message")));
                resetEta();
                setProgress(null, false, null, null);
                break;
            case "task_start":
                status.setText(text("Starting projection pipeline...", "正在启动投影流水线..."));
                resetEta();
                setProgress(0, false, null, "projection");
                break;
            case "progress":
                boolean stage = "stage".equals(event.get("scope"));
                String label;
                String etaKey;
                if ("audit".equals(event.get("phase")) && event.get("completed") != null && event.get("total") != null) {
                    label = text("Auditing source rasters: [", "正在审计环境栅格：[") + event.get("scenario") + "] ("
                            + event.get("completed") + "/" + event.get("total") + ")";
                    etaKey = "audit:" + event.get("scenario");
                } else if (stage) {
                    String rawMsg = String.valueOf(event.get("message"));
                    label = localizeStageMessage(rawMsg);
                    etaKey = stageEtaKey(rawMsg);
                } else {
                    label = text("Writing scenario rasters: [", "正在写入情景栅格：[") + event.get("scenario") + "]";
                    etaKey = "projection";
                }
                status.setText(label.length() > 58 ? label.substring(0, 56) + "…" : label);
                status.setToolTipText(label);
                setProgress((Number) event.get("percent"), stage, (Number) event.get("eta_seconds"), etaKey);
                break;
            case "scenario_complete":
                String sceneId = String.valueOf(event.get("scenario"));
                status.setText(text("Scenario completed: [", "情景已完成写入：[") + sceneId + "]");
                appendLog(text("Scenario complete: ", "情景已完成：") + sceneId);
                break;
            case "log":
            case "error":
                appendLog(String.valueOf(event.get("message")));
                break;
            default: break;
        }
    }

    private void showResult(JobAction action, Path folder, Map<String,Object> result) {
        if (action == JobAction.PREFLIGHT) {
            boolean pass = Boolean.TRUE.equals(result.get("ok"));
            status.setText(pass ? text("Preflight passed", "预检通过") : text("Preflight failed", "预检未通过"));
            StringBuilder report = new StringBuilder(status.getText());
            appendMiB(report, result, "estimatedOutputBytes", text("Estimated maximum output size", "预计产物大小上限"));
            appendMiB(report, result, "estimatedRequiredFreeBytes", text("Estimated disk space required", "预计所需磁盘空间"));
            appendMiB(report, result, "usableSpaceBytes", text("Available space on output drive", "输出磁盘可用空间"));
            appendMiB(report, result, "peakPlannedBytes", text("Estimated peak working memory", "预计工作内存峰值"));
            for (Object issue : DesktopJobs.items(result.get("diagnostics"))) {
                report.append("\n").append(DesktopJobs.formatDiagnostic(DesktopJobs.object(issue)));
            }
            appendLog(report.toString());
            stopProgress();
            message(report.toString(), action.title(), pass ? JOptionPane.INFORMATION_MESSAGE : JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (result.get("productDirectory") instanceof String) folder = Paths.get((String) result.get("productDirectory"));
        else if (folder == null && result.get("outputDirectory") instanceof String) folder = Paths.get((String) result.get("outputDirectory"));
        resultFolder = folder;
        openOutput.setEnabled(folder != null);
        String completed = action.title() + text(" complete", "已完成");
        status.setText(completed);
        setProgress(100, false, null, null);
        resetEta();
        appendLog(completed + (folder == null ? text(".", "。") : text(": ", "：") + folder));
        for (Object artifact : DesktopJobs.items(result.get("artifacts"))) {
            Object path = DesktopJobs.object(artifact).get("path");
            if (path != null) appendLog(path.toString());
        }
    }

    private void resetEta() {
        etaCountdownTimer.stop();
        etaTracker.reset();
        eta.setText("—");
    }

    private static String stageEtaKey(String raw) {
        if (raw == null) return "stage";
        if (raw.startsWith("Auditing training inputs")) return "stage:audit-training";
        if (raw.startsWith("Archiving models")) return "stage:archive";
        if (raw.startsWith("Verifying core model files")) return "stage:verify";
        return "stage:train";
    }

    private static String formatDuration(long seconds) {
        long clamped = Math.max(0L, seconds);
        return String.format(Locale.ROOT, "%02d:%02d:%02d", clamped / 3600, clamped / 60 % 60, clamped % 60);
    }

    private void setProgress(Number percent, boolean stage, Number etaSeconds, String etaKey) {
        if (percent == null) {
            resetEta();
            progress.setIndeterminate(true);
            progress.setString(text("In progress", "进行中"));
            return;
        }
        Long displayEta = etaTracker.update(etaKey, etaSeconds == null ? null : etaSeconds.doubleValue(), System.nanoTime());
        if (displayEta != null) {
            eta.setText(formatDuration(displayEta));
            if (busy && displayEta > 0L) {
                if (!etaCountdownTimer.isRunning()) etaCountdownTimer.start();
            } else {
                etaCountdownTimer.stop();
            }
        } else {
            etaCountdownTimer.stop();
            eta.setText("—");
        }
        progress.setIndeterminate(false);
        progress.setValue((int) Math.round(percent.doubleValue() * 10));
        progress.setString(String.format(Locale.ROOT, "%s%.1f%%", stage ? text("Stage ", "当前阶段 ") : "", percent.doubleValue()));
    }

    static final class EtaTracker {
        private static final double ALPHA = 0.30;
        private static final long STALE_COUNTDOWN_NANOS = 15_000_000_000L;
        private String stageKey;
        private Double smoothedSeconds;
        private long lastBackendNanos;
        private long lastTickNanos;

        void reset() {
            stageKey = null;
            smoothedSeconds = null;
            lastBackendNanos = 0L;
            lastTickNanos = 0L;
        }

        Long update(String key, Double rawSeconds, long nowNanos) {
            if (key != null && !key.equals(stageKey)) {
                reset();
                stageKey = key;
            }
            if (rawSeconds == null || !Double.isFinite(rawSeconds)) {
                return smoothedSeconds == null ? null : Math.max(0L, (long) Math.ceil(smoothedSeconds));
            }
            double clamped = Math.max(0.0, rawSeconds);
            if (clamped <= 0.0) {
                smoothedSeconds = 0.0;
                lastBackendNanos = nowNanos;
                lastTickNanos = nowNanos;
                return 0L;
            }
            if (smoothedSeconds == null) {
                smoothedSeconds = clamped;
            } else {
                double elapsed = lastTickNanos > 0L ? Math.max(0.0, (nowNanos - lastTickNanos) / 1e9) : 0.0;
                double projected = Math.max(0.0, smoothedSeconds - elapsed);
                smoothedSeconds = projected + ALPHA * (clamped - projected);
            }
            lastBackendNanos = nowNanos;
            lastTickNanos = nowNanos;
            return Math.max(1L, (long) Math.ceil(smoothedSeconds));
        }

        Long tick(long nowNanos) {
            if (smoothedSeconds == null || smoothedSeconds <= 0.0) return null;
            if (lastBackendNanos > 0L && nowNanos - lastBackendNanos > STALE_COUNTDOWN_NANOS) {
                lastTickNanos = nowNanos;
                return Math.max(1L, (long) Math.ceil(smoothedSeconds));
            }
            double dt = lastTickNanos > 0L ? Math.max(0.0, (nowNanos - lastTickNanos) / 1e9) : 1.0;
            lastTickNanos = nowNanos;
            smoothedSeconds = Math.max(1.0, smoothedSeconds - dt);
            return (long) Math.ceil(smoothedSeconds);
        }
    }

    private static void appendMiB(StringBuilder report, Map<String,Object> result, String key, String label) {
        Object value = result.get(key);
        if (value instanceof Number)
            report.append("\n").append(label).append("  ")
                    .append(String.format(Locale.ROOT, "%.1f MiB", ((Number) value).doubleValue() / 1048576.0));
    }

    private void stopProgress() {
        progress.setIndeterminate(false);
        progress.setValue(0);
        progress.setString("—");
        resetEta();
    }

    private void setBusy(boolean running) {
        busy = running;
        train.setEnabled(!running);
        infer.setEnabled(!running);
        preflight.setEnabled(!running);
        resume.setEnabled(!running);
        cancel.setEnabled(running);
        if (!running) {
            etaCountdownTimer.stop();
            stopCancelEscalation();
            cancelRequested = false;
            forceKillMode = false;
            cancel.setText(text("Cancel job", "取消作业"));
        }
    }

    private void stopCancelEscalation() {
        if (cancelEscalationTimer != null) {
            cancelEscalationTimer.stop();
            cancelEscalationTimer = null;
        }
    }

    private void cancelJob() {
        if (!busy || !cancel.isEnabled()) return;
        if (forceKillMode) {
            forceCancelJob();
            return;
        }
        cancelRequested = true;
        cancel.setEnabled(false);
        status.setText(text("Requesting cancellation", "正在请求取消"));
        stopCancelEscalation();
        cancelEscalationTimer = new Timer(10_000, event -> {
            if (!busy || !cancelRequested) return;
            forceKillMode = true;
            cancel.setText(text("Force terminate", "强制终止"));
            cancel.setEnabled(true);
            status.setText(text("Stopping slowly — click 'Force terminate' to kill now",
                    "正在等待安全停止 — 若仍未退出可点击「强制终止」"));
            appendLog(text("Cancellation is taking longer than 10s. You can click 'Force terminate' to stop the background process tree.",
                    "安全取消已等待超过 10 秒，可点击「强制终止」清理后台进程树（检查点将保留）。"));
        });
        cancelEscalationTimer.setRepeats(false);
        cancelEscalationTimer.start();
        new SwingWorker<Void,Void>() {
            @Override protected Void doInBackground() throws Exception { jobs.cancel(); return null; }
            @Override protected void done() {
                try { get(); }
                catch (ExecutionException error) {
                    if (busy) {
                        stopCancelEscalation();
                        cancelRequested = false;
                        forceKillMode = false;
                        cancel.setText(text("Cancel job", "取消作业"));
                        cancel.setEnabled(true);
                    }
                    closeWhenDone = false;
                    appendLog(text("Cancellation request failed: ", "取消请求失败：") + details(error.getCause()));
                } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
        }.execute();
    }

    private void forceCancelJob() {
        if (!busy) return;
        stopCancelEscalation();
        cancel.setEnabled(false);
        status.setText(text("Force terminating job...", "正在强制终止作业..."));
        appendLog(text("Force terminating active job process tree...", "正在强制终止当前作业进程树..."));
        new SwingWorker<Void,Void>() {
            @Override protected Void doInBackground() throws Exception { jobs.forceCancel(); return null; }
            @Override protected void done() {
                try { get(); }
                catch (ExecutionException error) {
                    if (busy) cancel.setEnabled(true);
                    closeWhenDone = false;
                    appendLog(text("Force termination failed: ", "强制终止失败：") + details(error.getCause()));
                } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
        }.execute();
    }

    private void openOutput() {
        if (resultFolder == null) return;
        try {
            Desktop.getDesktop().open(resultFolder.toFile());
        } catch (Exception error) {
            message(text("Output folder: ", "产物目录：") + resultFolder + "\n" + details(error),
                    text("Open Output Folder", "打开产物目录"), JOptionPane.WARNING_MESSAGE);
        }
    }

    private void message(String text, String title, int icon) {
        JTextArea body = new JTextArea(text, Math.min(10, Math.max(2, text.split("\n").length)), 54);
        body.setEditable(false);
        body.setLineWrap(true);
        body.setWrapStyleWord(true);
        JOptionPane.showMessageDialog(this, scroll(body), title, icon);
    }

    private void appendLog(String message) {
        log.append(message + "\n");
        int overflow = log.getDocument().getLength() - 160_000;
        if (overflow > 0) {
            try { log.getDocument().remove(0, overflow); }
            catch (BadLocationException impossible) { throw new IllegalStateException(impossible); }
        }
        log.setCaretPosition(log.getDocument().getLength());
    }

    private static String localizeStageMessage(String raw) {
        if (raw == null) return "";
        if (raw.startsWith("Auditing training inputs"))
            return text("Auditing training inputs", "正在审计训练输入") + raw.substring("Auditing training inputs".length());
        if (raw.startsWith("Starting MaxEnt training"))
            return text("Starting MaxEnt training", "正在启动 MaxEnt 训练") + raw.substring("Starting MaxEnt training".length());
        if (raw.startsWith("Archiving models"))
            return text("Archiving models", "正在归档模型") + raw.substring("Archiving models".length());
        if (raw.startsWith("Verifying core model files"))
            return text("Verifying core model files", "正在校验模型核心文件") + raw.substring("Verifying core model files".length());
        return raw;
    }

    private static String details(Throwable error) {
        if (error instanceof ExecutionException && error.getCause() != null) return details(error.getCause());
        return error.getMessage() == null ? error.toString() : error.getMessage();
    }

    private static JPanel tabRow(String[] labels, String[] ids, Consumer<String> select) {
        ButtonGroup group = new ButtonGroup();
        JPanel panel = row();
        for (int i = 0; i < labels.length; i++) {
            String target = ids[i];
            JToggleButton tab = new JToggleButton(labels[i], i == 0);
            group.add(tab);
            tab.addActionListener(e -> select.accept(target));
            panel.add(tab);
        }
        return panel;
    }

    private static JPanel wideColumns(double[] widths, Component... columns) {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(BorderFactory.createEmptyBorder(8, 12, 8, 12));
        GridBagConstraints constraints = new GridBagConstraints();
        constraints.anchor = GridBagConstraints.NORTHWEST;
        constraints.fill = GridBagConstraints.BOTH;
        constraints.weighty = 1;
        constraints.insets = new Insets(0, 3, 0, 3);
        for (int i = 0; i < columns.length; i++) {
            constraints.gridx = i;
            constraints.weightx = widths[i];
            panel.add(columns[i], constraints);
        }
        JPanel outer = DesktopForms.scrollable(760);
        outer.add(panel, BorderLayout.PAGE_START);
        return outer;
    }

    private static <T> void bindDiscovery(DesktopForms.PathField source, Read<T> scanner,
            Consumer<List<T>> display, JLabel status) {
        bindDiscovery(source, scanner, display, status, null);
    }

    private static <T> void bindDiscovery(DesktopForms.PathField source, Read<T> scanner,
            Consumer<List<T>> display, JLabel status, Consumer<Path> onResolved) {
        final int[] generation = {0};
        Runnable inspect = () -> {
            final int serial = ++generation[0];
            final Path path;
            try { path = source.value(); }
            catch (IllegalArgumentException invalid) {
                status.setText(text("Invalid path.", "路径无效。"));
                if (onResolved != null) onResolved.accept(null);
                return;
            }
            if (path == null) {
                status.setText(text("Select an input.", "请选择输入。"));
                if (onResolved != null) onResolved.accept(null);
                return;
            }
            status.setText(text("Reading…", "正在读取…"));
            new SwingWorker<List<T>,Void>() {
                @Override protected List<T> doInBackground() throws Exception { return scanner.read(path); }
                @Override protected void done() {
                    if (serial != generation[0]) return;
                    try {
                        List<T> result = get();
                        display.accept(result);
                        if (onResolved != null) onResolved.accept(path);
                        status.setText(text(result.size() + (result.size() == 1 ? " item found" : " items found"),
                                "找到 " + result.size() + " 项"));
                        status.setToolTipText(null);
                    } catch (ExecutionException error) {
                        if (onResolved != null) onResolved.accept(null);
                        String text = details(error.getCause());
                        status.setText(text.length() > 35 ? text.substring(0, 34) + "…" : text);
                        status.setToolTipText(text);
                    } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                }
            }.execute();
        };
        Timer debounce = new Timer(350, e -> inspect.run());
        debounce.setRepeats(false);
        source.input().getDocument().addDocumentListener(new DocumentListener() {
            void changed() {
                generation[0]++;
                display.accept(Collections.emptyList());
                if (onResolved != null) onResolved.accept(null);
                debounce.restart();
            }
            @Override public void insertUpdate(DocumentEvent event) { changed(); }
            @Override public void removeUpdate(DocumentEvent event) { changed(); }
            @Override public void changedUpdate(DocumentEvent event) { changed(); }
        });
        source.onEnter(path -> { debounce.stop(); inspect.run(); });
    }

    private interface Read<T> { List<T> read(Path path) throws Exception; }
    private interface Work { Map<String,Object> run(Consumer<Map<String,Object>> events) throws Exception; }
    private interface ConfiguredWork {
        Map<String,Object> run(Map<String,Object> config, Consumer<Map<String,Object>> events) throws Exception;
    }

    private enum JobAction {
        TRAINING("Training", "训练"),
        INFERENCE("Inference", "推理"),
        PREFLIGHT("Preflight", "预检"),
        RESUME("Resume", "续跑");

        private final String english;
        private final String chinese;

        JobAction(String english, String chinese) {
            this.english = english;
            this.chinese = chinese;
        }

        String title() {
            return text(english, chinese);
        }
    }
}
