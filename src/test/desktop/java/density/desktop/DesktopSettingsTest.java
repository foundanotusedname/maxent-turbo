package density.desktop;

import com.formdev.flatlaf.FlatLightLaf;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.awt.Point;
import java.awt.Rectangle;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;

public final class DesktopSettingsTest {
    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.US);
        SwingUtilities.invokeAndWait(() -> {
            FlatLightLaf.setup();
            variableSeedIgnoresFixedSeed();
            manualFeaturesIgnoreAutomaticThresholds();
            frameControlsRemainUnclipped(Locale.US);
            frameControlsRemainUnclipped(Locale.SIMPLIFIED_CHINESE);
            preflightDiagnosticsUseDesktopTerms();
            scenarioTableAndOutputModeValidation();
            tailLogHandlesSmallAndLargeBacklogs();
            etaTrackerAndDiagnosticOptions();
            desktopCancelHelpersAndPreflightCancel();
        });
        System.out.println("DesktopSettingsTest: validation, compact layout non-clipping, scenario overrides, log tailing, ETA smoothing, cancellation, and bilingual diagnostics passed.");
    }

    private static void frameControlsRemainUnclipped(Locale locale) {
        Locale previous = Locale.getDefault();
        Locale.setDefault(locale);
        DesktopFrame frame = new DesktopFrame(new DesktopJobs(Paths.get("maxent-matrix.jar")));
        try {
            for (int width : new int[]{1180, 960, 860}) {
                frame.getContentPane().setSize(new Dimension(width, 580));
                layoutTree(frame.getContentPane());
                int contentWidth = frame.getContentPane().getWidth();
                int contentHeight = frame.getContentPane().getHeight();
                List<JButton> buttons = new ArrayList<>();
                collectVisibleButtons(frame.getContentPane(), buttons);
                require(!buttons.isEmpty(), "Expected visible buttons in DesktopFrame");
                for (JButton button : buttons) {
                    Point origin = SwingUtilities.convertPoint(button.getParent(), button.getLocation(), frame.getContentPane());
                    Rectangle bounds = new Rectangle(origin.x, origin.y, button.getWidth(), button.getHeight());
                    require(bounds.width > 20 && bounds.height > 14,
                            "Collapsed button '" + button.getText() + "' at width " + width + ": " + bounds);
                    require(bounds.x >= 0 && bounds.x + bounds.width <= contentWidth,
                            "Horizontally clipped button '" + button.getText() + "' at width " + width
                                    + ": " + bounds + " vs contentWidth=" + contentWidth);
                }
                JButton runTraining = buttons.stream()
                        .filter(b -> "Run training".equals(b.getText()) || "开始训练".equals(b.getText()))
                        .findFirst().orElseThrow(() -> new AssertionError("Missing Run training button"));
                Point trainOrigin = SwingUtilities.convertPoint(runTraining.getParent(), runTraining.getLocation(), frame.getContentPane());
                require(trainOrigin.y >= 0 && trainOrigin.y + runTraining.getHeight() <= contentHeight,
                        "Vertically clipped Run training button at width " + width + ": y=" + trainOrigin.y);
            }
        } finally {
            frame.dispose();
            Locale.setDefault(previous);
        }
    }

    private static void layoutTree(Container container) {
        container.doLayout();
        for (Component child : container.getComponents()) {
            if (child instanceof Container) layoutTree((Container) child);
        }
    }

    private static void collectVisibleButtons(Container container, List<JButton> result) {
        if (!container.isVisible() || container instanceof javax.swing.JScrollBar) return;
        for (Component child : container.getComponents()) {
            if (!child.isVisible() || child instanceof javax.swing.JScrollBar) continue;
            if (child instanceof JButton) {
                JButton button = (JButton) child;
                if (button.getText() != null && !button.getText().isEmpty()) result.add(button);
            } else if (child instanceof Container) {
                collectVisibleButtons((Container) child, result);
            }
        }
    }

    private static void preflightDiagnosticsUseDesktopTerms() {
        Locale previous = Locale.getDefault();
        try {
            Map<String,Object> diag = DesktopJobs.map("code", "MISSING_VARIABLE", "scenario", "ssp245", "layer", "bio01",
                    "message", "Missing required variable bio01", "suggestion", "Add layers.bio01");
            Locale.setDefault(Locale.US);
            String en = DesktopJobs.formatDiagnostic(diag);
            require(en.contains("Static layer folder") && !en.contains("layers.bio01"), "English desktop diagnostic: " + en);
            Locale.setDefault(Locale.SIMPLIFIED_CHINESE);
            String zh = DesktopJobs.formatDiagnostic(diag);
            require(zh.contains("静态层目录") && !zh.contains("layers.bio01"), "Chinese desktop diagnostic: " + zh);
        } finally {
            Locale.setDefault(previous);
        }
    }

    private static void variableSeedIgnoresFixedSeed() {
        DesktopSettings settings = new DesktopSettings();
        Component page = settings.trainingPage();
        JTextField seed = find(page, JTextField.class, "Random seed");
        JCheckBox variableSeed = find(page, JCheckBox.class, "Use variable random seed");

        seed.setText("invalid");
        requireInvalid(settings, "Random seed");
        variableSeed.doClick(0);
        require(!seed.isEnabled(), "Variable mode disables the fixed seed field");
        Map<String,Object> options = settings.options();
        require(Boolean.TRUE.equals(options.get("randomseed")), "Variable mode is sent to training");
        require(!options.containsKey("randomseedvalue"), "Variable mode omits the fixed seed");

        variableSeed.doClick(0);
        require(seed.isEnabled(), "Fixed mode enables the fixed seed field");
        requireInvalid(settings, "Random seed");
        seed.setText("42");
        options = settings.options();
        require(Boolean.FALSE.equals(options.get("randomseed")), "Fixed mode is sent to training");
        require(Integer.valueOf(42).equals(options.get("randomseedvalue")), "Fixed mode sends the selected seed");
    }

    private static void manualFeaturesIgnoreAutomaticThresholds() {
        DesktopSettings settings = new DesktopSettings();
        Component page = settings.trainingPage();
        JCheckBox automatic = find(page, JCheckBox.class, "Auto features");
        String quadratic = "Minimum samples for quadratic features";
        find(page, JTextField.class, quadratic).setText("invalid");
        find(page, JTextField.class, "Minimum samples for hinge features").setText("invalid");
        find(page, JTextField.class, "Minimum samples for product and threshold features").setText("invalid");
        requireInvalid(settings, quadratic);

        automatic.doClick(0);
        Map<String,Object> options = settings.options();
        require(Boolean.FALSE.equals(options.get("autofeature")), "Manual mode is sent to training");
        require(!options.containsKey("l2lqThreshold") && !options.containsKey("hingeThreshold")
                && !options.containsKey("lq2lqptThreshold"), "Manual mode omits automatic sample thresholds");
        automatic.doClick(0);
        requireInvalid(settings, quadratic);
    }

    private static void scenarioTableAndOutputModeValidation() {
        try {
            java.nio.file.Path temp = java.nio.file.Files.createTempDirectory("desktop-scenario-test-");
            java.nio.file.Path trainDir = java.nio.file.Files.createDirectory(temp.resolve("env_current"));
            java.nio.file.Path futureDir = java.nio.file.Files.createDirectory(temp.resolve("env_future"));
            java.nio.file.Path swdFile = java.nio.file.Files.write(temp.resolve("bg.csv"),
                    "species,lon,lat,bio1\nbg,100,20,1\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.nio.file.Files.write(trainDir.resolve("bio1.asc"),
                    "ncols 2\nnrows 2\nxllcorner 100\nyllcorner 20\ncellsize 0.1\nNODATA_value -9999\n1 2\n3 4\n"
                            .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            java.nio.file.Files.write(futureDir.resolve("bio1.asc"),
                    "ncols 2\nnrows 2\nxllcorner 100\nyllcorner 20\ncellsize 0.1\nNODATA_value -9999\n2 3\n4 5\n"
                            .getBytes(java.nio.charset.StandardCharsets.US_ASCII));

            // 1. Auto-add training raster folder as enabled "current", switch to SWD CSV removes it.
            DesktopTables.Scenarios table = new DesktopTables.Scenarios();
            table.syncTrainingScenario(trainDir);
            require(table.getRowCount() == 1, "Raster training folder auto-added");
            List<Map<String,Object>> vals = table.values();
            require(vals.size() == 1 && "current".equals(vals.get(0).get("id"))
                    && DesktopTables.Scenarios.MODE_GLOBAL.equals(vals.get(0).get("outputMode")),
                    "Auto-added training scenario defaults to enabled current / global mode: " + vals);

            // Unchecking current leaves 0 enabled scenarios (pure training valid, inference rejected).
            table.setRowEnabled(0, false);
            require(table.values().isEmpty(), "Unchecking current yields 0 enabled scenarios");
            Map<String,Object> pureTrain = DesktopJobs.map("scenarios", table.values(), "outputMode", "both",
                    "thresholds", java.util.Collections.emptyList());
            DesktopJobs.validateOutputConfig(pureTrain, false, false);
            try {
                DesktopJobs.validateOutputConfig(pureTrain, true, false);
                throw new AssertionError("Standalone inference must reject 0 enabled scenarios");
            } catch (IllegalArgumentException expected) { /* ok */ }

            // Re-enable current + add future as binary-only; missing threshold must be rejected.
            table.setRowEnabled(0, true);
            table.addFolder(futureDir);
            table.setRowMode(1, DesktopTables.Scenarios.MODE_BINARY);
            List<Map<String,Object>> mixedScenes = table.values();
            require(mixedScenes.size() == 2 && DesktopTables.Scenarios.MODE_BINARY.equals(mixedScenes.get(1).get("outputMode")),
                    "Per-scenario binary-only override recorded");

            Map<String,Object> missingThreshold = DesktopJobs.map("scenarios", mixedScenes, "outputMode", "both",
                    "exportMean", true, "exportStddev", true, "clampingProduct", false,
                    "thresholds", java.util.Collections.emptyList());
            try {
                DesktopJobs.validateOutputConfig(missingThreshold, false, true);
                throw new AssertionError("Binary output without thresholds must be rejected");
            } catch (IllegalArgumentException expected) { /* ok */ }

            // Build heterogeneous projectionRequest and verify per-scenario productIds!
            Map<String,Object> fakePkg = DesktopJobs.map("id", "spA", "label", "spA", "ready", true,
                    "path", temp.resolve("spA_model").toString(), "memberCount", 3,
                    "variables", java.util.Collections.singletonList("bio1"),
                    "thresholds", DesktopJobs.map("cloglog", java.util.Collections.singletonList("maxss")));
            Map<String,Object> heteroConfig = DesktopJobs.map(
                    "outputDirectory", temp.resolve("out").toString(),
                    "outputScale", "cloglog",
                    "outputMode", "both",
                    "exportMean", true,
                    "exportStddev", true,
                    "clampingProduct", true,
                    "thresholds", java.util.Collections.singletonList("maxss"),
                    "scenarios", mixedScenes);
            Map<String,Object> req = DesktopJobs.projectionRequest(heteroConfig,
                    java.util.Collections.singletonList(fakePkg), temp.resolve("job"));
            List<?> topProducts = (List<?>) req.get("products");
            require(topProducts.size() == 4, "Mixed config produces 4 top-level products: " + topProducts);
            List<?> reqScenes = (List<?>) req.get("scenarios");
            Map<String,Object> curScene = density.backend.Json.object(reqScenes.get(0));
            Map<String,Object> futScene = density.backend.Json.object(reqScenes.get(1));
            require(!curScene.containsKey("productIds"), "current inherits all 4 products");
            require(java.util.Collections.singletonList("binary_maxss").equals(futScene.get("productIds")),
                    "future overrides productIds to binary_maxss only: " + futScene.get("productIds"));

            // All-binary job emits ZERO continuous products in top-level products!
            table.setRowMode(0, DesktopTables.Scenarios.MODE_BINARY);
            Map<String,Object> binaryOnlyConfig = DesktopJobs.map(
                    "outputDirectory", temp.resolve("out2").toString(),
                    "outputScale", "cloglog",
                    "outputMode", "binary",
                    "exportMean", true,
                    "exportStddev", true,
                    "clampingProduct", true,
                    "thresholds", java.util.Collections.singletonList("maxss"),
                    "scenarios", table.values());
            Map<String,Object> binReq = DesktopJobs.projectionRequest(binaryOnlyConfig,
                    java.util.Collections.singletonList(fakePkg), temp.resolve("job2"));
            List<?> binProducts = (List<?>) binReq.get("products");
            require(binProducts.size() == 1 && "binary_maxss".equals(density.backend.Json.object(binProducts.get(0)).get("id")),
                    "Binary-only job must not emit continuous or clamping products: " + binProducts);

            // Switching to SWD CSV removes auto-added training row while keeping manually added future row.
            table.syncTrainingScenario(swdFile);
            require(table.getRowCount() == 1 && futureDir.toString().equals(table.getValueAt(0, 3)),
                    "Switching to SWD CSV removes only the auto-added training row");
        } catch (Exception failure) {
            throw new AssertionError("Scenario/output validation test failed", failure);
        }
    }

    private static void tailLogHandlesSmallAndLargeBacklogs() {
        try {
            java.nio.file.Path temp = java.nio.file.Files.createTempDirectory("desktop-tail-test-");
            // A. Small backlog (>160 lines, <64 KiB): read all complete lines in a single call, keep incomplete tail.
            java.nio.file.Path smallLog = temp.resolve("small.log");
            StringBuilder small = new StringBuilder();
            for (int i = 0; i < 300; i++) small.append("entry-").append(i).append('\n');
            small.append("partial-tail-without-newline");
            java.nio.file.Files.write(smallLog, small.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Map<java.nio.file.Path, Long> positions = new java.util.LinkedHashMap<>();
            List<String> emitted = new ArrayList<>();
            DesktopJobs.tailLog(smallLog, positions, emitted::add);
            require(emitted.size() == 300 && "entry-0".equals(emitted.get(0)) && "entry-299".equals(emitted.get(299)),
                    "Single poll must deliver all 300 complete lines without 160-line throttle, got " + emitted.size());
            // Append newline to finish partial tail -> next poll delivers it.
            java.nio.file.Files.write(smallLog, "\n".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    java.nio.file.StandardOpenOption.APPEND);
            emitted.clear();
            DesktopJobs.tailLog(smallLog, positions, emitted::add);
            require(emitted.size() == 1 && "partial-tail-without-newline".equals(emitted.get(0)),
                    "Completed partial line must arrive on next poll: " + emitted);

            // B. Large backlog (>64 KiB): fast-forward skip to latest window with KiB skip notice and latest final line.
            java.nio.file.Path bigLog = temp.resolve("verbose.log");
            StringBuilder big = new StringBuilder();
            for (int i = 0; i < 3500; i++) {
                big.append("iter-").append(i).append(": alpha = 0.055186 lossBound = -0.000000 deltaLoss = -0.000012\n");
            }
            byte[] bigBytes = big.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            require(bigBytes.length > DesktopJobs.MAX_TAIL_WINDOW_BYTES * 3, "Fixture must far exceed 64 KiB");
            java.nio.file.Files.write(bigLog, bigBytes);
            List<String> bigLines = new ArrayList<>();
            DesktopJobs.tailLog(bigLog, positions, bigLines::add);
            require(!bigLines.isEmpty() && bigLines.get(0).contains("KiB"),
                    "Large backlog must emit skip notice with KiB: " + (bigLines.isEmpty() ? "<empty>" : bigLines.get(0)));
            require(bigLines.get(bigLines.size() - 1).startsWith("iter-3499:"),
                    "Large backlog must jump immediately to latest log tail, last line was: " + bigLines.get(bigLines.size() - 1));
            require(Long.valueOf((long) bigBytes.length).equals(positions.get(bigLog)),
                    "Position must catch up to EOF in a single poll: " + positions.get(bigLog) + " vs " + bigBytes.length);
        } catch (Exception failure) {
            throw new AssertionError("Log tailing test failed", failure);
        }
    }

    private static void etaTrackerAndDiagnosticOptions() {
        DesktopSettings settings = new DesktopSettings();
        settings.trainingPage();
        settings.projectionPage();
        Map<String,Object> defaults = settings.options();
        require(Boolean.TRUE.equals(defaults.get("jackknife")), "Jackknife enabled by default");
        require(Boolean.TRUE.equals(defaults.get("responsecurves")), "Response curves enabled by default");
        require(Boolean.TRUE.equals(defaults.get("plots")), "Diagnostic plots enabled by default");

        DesktopFrame.EtaTracker tracker = new DesktopFrame.EtaTracker();
        long t0 = 1_000_000_000L;
        require(tracker.update("stage:train", null, t0) == null, "Warmup null ETA stays null");
        long first = tracker.update("stage:train", 100.0, t0 + 1_000_000_000L);
        require(first == 100L, "First ETA initializes cleanly");
        long damped = tracker.update("stage:train", 200.0, t0 + 2_000_000_000L);
        require(damped > 100L && damped < 140L, "Sudden upward spike must be damped, got " + damped);
        long ticked = tracker.tick(t0 + 3_000_000_000L);
        require(ticked == damped - 1L, "Local 1-second tick decrements smoothly, got " + ticked);
        require(tracker.update("stage:archive", null, t0 + 4_000_000_000L) == null, "Stage switch resets stale ETA");
        require(tracker.update("projection", 0.0, t0 + 5_000_000_000L) == 0L, "Zero ETA snaps to 0");

        ptolemy.plot.MyPlot plotA = new ptolemy.plot.MyPlot();
        ptolemy.plot.MyPlot plotB = new ptolemy.plot.MyPlot();
        java.awt.Color[] origB = plotB.getColors();
        plotA.setColors(new java.awt.Color[]{ java.awt.Color.black });
        require(plotB.getColors() == origB && plotB.getColors().length > 1,
                "PlotBox setColors must be instance-scoped and not mutate concurrent plots");
    }

    private static void desktopCancelHelpersAndPreflightCancel() {
        require(DesktopJobs.parseWorkerPid("12345@HOST") == 12345L, "parseWorkerPid extracts PID before @");
        require(DesktopJobs.parseWorkerPid("bad") == -1L && DesktopJobs.parseWorkerPid(null) == -1L,
                "parseWorkerPid rejects invalid worker identifiers");
        String backendJarProp = System.getProperty("density.test.backendJar");
        if (backendJarProp == null || backendJarProp.trim().isEmpty()) return;
        try {
            java.nio.file.Path jar = Paths.get(backendJarProp).toAbsolutePath().normalize();
            java.nio.file.Path temp = java.nio.file.Files.createTempDirectory("desktop-preflight-cancel-");
            java.nio.file.Path modelDir = java.nio.file.Files.createDirectory(temp.resolve("model"));
            java.nio.file.Path raw = java.nio.file.Files.createDirectory(temp.resolve("raw"));
            java.nio.file.Files.write(raw.resolve("sp.lambdas"),
                    ("bio1, 0.5, 0, 1\nlinearPredictorNormalizer, 0\ndensityNormalizer, 2\nnumBackgroundPoints, 100\nentropy, 0\n")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.nio.file.Files.write(raw.resolve("maxentResults.csv"),
                    "Species,10 percentile training presence cloglog threshold\nsp,0.5\n"
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            density.backend.ModelArchive.importArchive(DesktopJobs.map("sourceDirectory", raw.toString(),
                    "outputDirectory", modelDir.resolve("sp").toString(), "speciesId", "sp", "includeDiagnostics", false));
            java.nio.file.Path sceneDir = java.nio.file.Files.createDirectory(temp.resolve("scene"));
            java.nio.file.Files.write(sceneDir.resolve("bio1.asc"),
                    "ncols 4\nnrows 4\nxllcorner 10\nyllcorner 20\ncellsize 0.1\nNODATA_value -9999\n1 2 3 4\n1 2 3 4\n1 2 3 4\n1 2 3 4\n"
                            .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            java.nio.file.Path outDir = java.nio.file.Files.createDirectory(temp.resolve("out"));

            DesktopJobs jobs = new DesktopJobs(jar);
            List<Map<String,Object>> discovered = jobs.discoverModels(modelDir);
            Map<String,Object> config = DesktopJobs.map(
                    "outputDirectory", outDir.toString(),
                    "outputScale", "cloglog",
                    "outputMode", "continuous",
                    "exportMean", true,
                    "exportStddev", false,
                    "clampingProduct", false,
                    "thresholds", java.util.Collections.emptyList(),
                    "models", discovered,
                    "scenarios", java.util.Collections.singletonList(DesktopJobs.map(
                            "id", "current", "directory", sceneDir.toString(), "outputMode", "global")));
            java.util.concurrent.atomic.AtomicReference<Throwable> thrown = new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
            Thread runner = new Thread(() -> {
                try {
                    jobs.preflight(config, event -> {
                        if ("stage".equals(event.get("event"))) entered.countDown();
                    });
                } catch (Throwable t) {
                    thrown.set(t);
                }
            }, "test-preflight-cancel");
            runner.start();
            require(entered.await(10, java.util.concurrent.TimeUnit.SECONDS), "Preflight should enter stage");
            long cancelStart = System.nanoTime();
            jobs.cancel();
            runner.join(10_000L);
            long cancelMs = (System.nanoTime() - cancelStart) / 1_000_000L;
            require(!runner.isAlive(), "Preflight thread must exit promptly after cancel()");
            require(thrown.get() instanceof java.util.concurrent.CancellationException,
                    "Preflight cancellation must throw CancellationException, got: " + thrown.get());
            require(cancelMs < 5000L, "Preflight cancellation should complete promptly, took " + cancelMs + " ms");
        } catch (Exception failure) {
            throw new AssertionError("Desktop preflight cancel test failed", failure);
        }
    }

    private static void requireInvalid(DesktopSettings settings, String name) {
        try {
            settings.options();
        } catch (IllegalArgumentException error) {
            require(error.getMessage().startsWith(name), "Expected validation for " + name + ": " + error.getMessage());
            return;
        }
        throw new AssertionError("Expected validation for " + name);
    }

    private static <T extends Component> T find(Component component, Class<T> type, String name) {
        if (type.isInstance(component) && name.equals(component.getAccessibleContext().getAccessibleName()))
            return type.cast(component);
        if (component instanceof Container) {
            for (Component child : ((Container) component).getComponents()) {
                T found = find(child, type, name);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void require(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}
