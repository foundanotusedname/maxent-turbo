package density.desktop;

import com.formdev.flatlaf.FlatDarkLaf;
import com.formdev.flatlaf.FlatLaf;
import com.formdev.flatlaf.FlatLightLaf;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.swing.JComponent;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;

import static density.DesktopText.text;

/** Runs the desktop application against the CLI JAR included in the same package. */
public final class DesktopMain {
    private static final String PRODUCT = "MaxEnt Turbo";
    private DesktopMain() {}

    static String title() {
        String version = DesktopMain.class.getPackage().getImplementationVersion();
        return PRODUCT + " " + (version == null ? "2.0" : version);
    }

    public static void main(String[] args) throws Exception {
        Locale locale = editionLocale();
        Locale.setDefault(locale);
        JComponent.setDefaultLocale(locale);
        Path app = Paths.get(DesktopMain.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path backend = app.resolveSibling("maxent-matrix.jar");
        if (!Files.isRegularFile(backend)) {
            final String message = text("The computation engine is missing from the application directory.",
                    "在应用目录中找不到计算引擎。") + "\n" + backend;
            SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(null, message,
                    title(), JOptionPane.ERROR_MESSAGE));
            return;
        }
        boolean dark = windowsDarkTheme();
        if (args.length == 1 && "--smoke-ui".equals(args[0])) {
            SwingUtilities.invokeAndWait(() -> {
                installTheme(dark);
                DesktopFrame frame = new DesktopFrame(new DesktopJobs(backend));
                frame.validate();
                frame.dispose();
            });
            System.out.println(text("MaxEnt desktop frame initialized", "MaxEnt 桌面窗口已初始化"));
            return;
        }
        SwingUtilities.invokeLater(() -> {
            installTheme(dark);
            DesktopFrame frame = new DesktopFrame(new DesktopJobs(backend));
            watchTheme(frame, dark);
            frame.setVisible(true);
        });
    }

    private static Locale editionLocale() throws IOException {
        try (InputStream stream = DesktopMain.class.getResourceAsStream("edition-language")) {
            if (stream == null) return Locale.US;
            String language = new BufferedReader(new InputStreamReader(stream, StandardCharsets.US_ASCII)).readLine();
            if ("zh-CN".equals(language)) return Locale.SIMPLIFIED_CHINESE;
            if ("en".equals(language)) return Locale.US;
            throw new IOException("Unsupported desktop edition: " + language);
        }
    }

    private static void installTheme(boolean dark) {
        if (dark) FlatDarkLaf.setup();
        else FlatLightLaf.setup();
    }

    private static boolean windows() {
        return System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");
    }

    private static boolean windowsDarkTheme() {
        if (!windows()) return false;
        Process process = null;
        try {
            String root = System.getenv("SystemRoot");
            String reg = root == null ? "reg.exe" : Paths.get(root, "System32", "reg.exe").toString();
            process = new ProcessBuilder(reg, "query",
                    "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
                    "/v", "AppsUseLightTheme").redirectErrorStream(true).start();
            if (!process.waitFor(2, TimeUnit.SECONDS) || process.exitValue() != 0) return false;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.trim().matches("(?i)AppsUseLightTheme\\s+REG_DWORD\\s+0x0")) return true;
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (java.io.IOException unavailable) {
            // A missing preference uses the standard light theme.
        } finally {
            if (process != null && process.isAlive()) process.destroy();
        }
        return false;
    }

    private static void watchTheme(DesktopFrame frame, boolean initialDark) {
        if (!windows()) return;
        ScheduledExecutorService watcher = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "maxent-desktop-theme");
            thread.setDaemon(true);
            return thread;
        });
        frame.addWindowListener(new WindowAdapter() {
            @Override public void windowClosed(WindowEvent event) {
                watcher.shutdownNow();
            }
        });
        watcher.scheduleWithFixedDelay(new Runnable() {
            private boolean dark = initialDark;

            @Override public void run() {
                boolean current = windowsDarkTheme();
                if (current == dark) return;
                dark = current;
                SwingUtilities.invokeLater(() -> {
                    if (!frame.isDisplayable()) return;
                    installTheme(current);
                    FlatLaf.updateUI();
                });
            }
        }, 3, 3, TimeUnit.SECONDS);
    }
}
