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
        });
        System.out.println("DesktopSettingsTest: validation, compact layout non-clipping, and bilingual diagnostics passed.");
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
