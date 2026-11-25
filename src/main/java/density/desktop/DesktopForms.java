package density.desktop;

import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Insets;
import java.awt.Rectangle;
import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.function.Consumer;
import javax.swing.AbstractButton;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JLayer;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.JViewport;
import javax.swing.Scrollable;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.plaf.LayerUI;

import static density.DesktopText.text;

final class DesktopForms {
    private DesktopForms() {}

    static JPanel stack() {
        JPanel result = new JPanel();
        result.setLayout(new BoxLayout(result, BoxLayout.Y_AXIS));
        return result;
    }

    static JPanel section(String title) {
        JPanel result = stack();
        result.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createTitledBorder(title), BorderFactory.createEmptyBorder(7, 10, 9, 10)));
        return result;
    }

    static void add(JPanel column, JComponent child) {
        child.setAlignmentX(Component.LEFT_ALIGNMENT);
        column.add(child);
        column.add(Box.createVerticalStrut(7));
    }

    static JPanel row(Component... children) {
        JPanel result = new JPanel(new FlowLayout(FlowLayout.LEADING, 6, 2));
        for (Component child : children) result.add(child);
        return result;
    }

    static JScrollPane scroll(Component child) {
        JScrollPane result = new JScrollPane(child);
        result.setBorder(BorderFactory.createEmptyBorder());
        result.getVerticalScrollBar().setUnitIncrement(16);
        return result;
    }

    static JPanel scrollable(int minTrackWidth) {
        return new ViewportPanel(minTrackWidth);
    }

    static JComponent labeled(String term, JComponent control, String explanation) {
        JLabel label = new JLabel(term);
        label.setLabelFor(control);
        JPanel result = stack();
        add(result, help(label, term, explanation));
        add(result, control);
        return result;
    }

    static JComponent help(JComponent control, String term, String explanation) {
        return help(control, term, explanation, false);
    }

    static JComponent help(JComponent control, String term, String explanation, boolean fill) {
        if (explanation == null || explanation.isEmpty()) return control;
        String tooltip = "<html><div style='width:280px'>" + explanation
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br>") + "</div></html>";
        control.setToolTipText(tooltip);
        control.getAccessibleContext().setAccessibleDescription(explanation);
        if (control instanceof JLabel || control instanceof AbstractButton) return underlined(control, term, fill);
        JLabel caption = new JLabel(term);
        caption.setLabelFor(control);
        caption.setToolTipText(tooltip);
        caption.getAccessibleContext().setAccessibleDescription(explanation);
        JPanel result = new JPanel(new BorderLayout(0, 4)) {
            @Override public Dimension getMaximumSize() {
                Dimension size = getPreferredSize();
                return new Dimension(fill ? Integer.MAX_VALUE : size.width, size.height);
            }
        };
        result.add(underlined(caption, term, false), BorderLayout.PAGE_START);
        result.add(control, BorderLayout.CENTER);
        return result;
    }

    private static JLayer<JComponent> underlined(JComponent text, String term, boolean fill) {
        return new JLayer<>(text, new TermUnderline(term, fill));
    }

    private static final class TermUnderline extends LayerUI<JComponent> {
        private static final BasicStroke DASHES =
                new BasicStroke(1, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10, new float[]{3, 2}, 0);
        private final String term;
        private final boolean fill;

        TermUnderline(String term, boolean fill) {
            this.term = term.toLowerCase(Locale.ROOT);
            this.fill = fill;
        }

        @Override public Dimension getPreferredSize(JComponent layer) {
            Dimension size = super.getPreferredSize(layer);
            // Allow the stroke and font rounding without freezing dimensions at startup DPI.
            return new Dimension(size.width + 2, size.height + 2);
        }

        @Override public Dimension getMinimumSize(JComponent layer) {
            return ((JLayer<?>) layer).getView() instanceof AbstractButton
                    ? getPreferredSize(layer) : super.getMinimumSize(layer);
        }

        @Override public Dimension getMaximumSize(JComponent layer) {
            Dimension size = getPreferredSize(layer);
            return new Dimension(fill ? Integer.MAX_VALUE : size.width, size.height);
        }

        @Override public void paint(Graphics graphics, JComponent component) {
            super.paint(graphics, component);
            JComponent view = (JComponent) ((JLayer<?>) component).getView();
            int baseline = view.getBaseline(view.getWidth(), view.getHeight());
            if (baseline < 0 || view.getForeground() == null) return;
            Rectangle text = new Rectangle();
            Insets insets = view.getInsets();
            Rectangle bounds = new Rectangle(insets.left, insets.top,
                    Math.max(0, view.getWidth() - insets.left - insets.right),
                    Math.max(0, view.getHeight() - insets.top - insets.bottom));
            FontMetrics metrics = view.getFontMetrics(view.getFont());
            String visible;
            if (view instanceof JLabel) {
                JLabel label = (JLabel) view;
                visible = SwingUtilities.layoutCompoundLabel(view, metrics, label.getText(),
                        label.getIcon(), label.getVerticalAlignment(), label.getHorizontalAlignment(),
                        label.getVerticalTextPosition(), label.getHorizontalTextPosition(), bounds,
                        new Rectangle(), text, label.getIconTextGap());
            } else {
                AbstractButton button = (AbstractButton) view;
                Icon icon = button.getIcon();
                if (icon == null) icon = UIManager.getIcon(button.getUIClassID().replace("UI", "") + ".icon");
                visible = SwingUtilities.layoutCompoundLabel(view, metrics, button.getText(),
                        icon, button.getVerticalAlignment(), button.getHorizontalAlignment(),
                        button.getVerticalTextPosition(), button.getHorizontalTextPosition(), bounds,
                        new Rectangle(), text, button.getIconTextGap());
            }
            if (text.width <= 0) return;
            int offset = visible.toLowerCase(Locale.ROOT).indexOf(term);
            if (offset >= 0) {
                text.x += metrics.stringWidth(visible.substring(0, offset));
                text.width = metrics.stringWidth(visible.substring(offset, offset + term.length()));
            }
            int y = Math.min(view.getHeight() - 1, baseline + 3);
            Graphics2D line = (Graphics2D) graphics.create();
            try {
                line.translate(view.getX(), view.getY());
                line.setColor(view.getForeground());
                line.setStroke(DASHES);
                line.drawLine(text.x, y, text.x + text.width - 1, y);
            } finally {
                line.dispose();
            }
        }
    }

    static final class PathField extends JPanel {
        private final JTextField input = new JTextField(17);
        private final String title;
        private final int selectionMode;
        private final String filterLabel;
        private final String[] extensions;

        PathField(String title, int selectionMode, String filterLabel, String... extensions) {
            super(new BorderLayout(6, 0));
            this.title = title;
            this.selectionMode = selectionMode;
            this.filterLabel = filterLabel;
            this.extensions = extensions;
            input.getAccessibleContext().setAccessibleName(title);
            input.setMinimumSize(new Dimension(60, input.getPreferredSize().height));
            JButton browse = new JButton(text("Browse...", "浏览…"));
            browse.getAccessibleContext().setAccessibleName(text("Browse for " + title, "浏览" + title));
            browse.addActionListener(e -> choose());
            add(input, BorderLayout.CENTER);
            add(browse, BorderLayout.LINE_END);
            setMinimumSize(new Dimension(66 + browse.getPreferredSize().width, getPreferredSize().height));
            setMaximumSize(new Dimension(Integer.MAX_VALUE, getPreferredSize().height));
        }

        JTextField input() { return input; }

        Path value() {
            String path = input.getText().trim();
            return path.isEmpty() ? null : Paths.get(path).toAbsolutePath().normalize();
        }

        void onEnter(Consumer<Path> listener) {
            input.addActionListener(e -> {
                try { listener.accept(value()); }
                catch (IllegalArgumentException ex) {
                    JOptionPane.showMessageDialog(this, ex.getMessage(), title, JOptionPane.WARNING_MESSAGE);
                }
            });
        }

        private void choose() {
            JFileChooser chooser = chooser(title, selectionMode, filterLabel, extensions);
            try {
                Path existing = value();
                if (existing != null) chooser.setSelectedFile(existing.toFile());
            } catch (IllegalArgumentException ignored) {
                // A manually typed incomplete path should not prevent using Browse.
            }
            if (chooser.showDialog(this, text("Select", "选择")) != JFileChooser.APPROVE_OPTION) return;
            File file = chooser.getSelectedFile();
            if (file != null) {
                input.setText(file.getAbsolutePath());
                input.postActionEvent();
            }
        }
    }

    static JFileChooser chooser(String title, int selectionMode, String filterLabel, String... extensions) {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle(title);
        chooser.setFileSelectionMode(selectionMode);
        if (extensions.length > 0) {
            chooser.setAcceptAllFileFilterUsed(false);
            chooser.setFileFilter(new FileNameExtensionFilter(filterLabel, extensions));
        }
        return chooser;
    }

    private static final class ViewportPanel extends JPanel implements Scrollable {
        private final int minTrackWidth;

        ViewportPanel(int minTrackWidth) {
            super(new BorderLayout());
            this.minTrackWidth = minTrackWidth;
        }

        @Override public Dimension getPreferredScrollableViewportSize() {
            return getPreferredSize();
        }

        @Override public int getScrollableUnitIncrement(Rectangle visibleRect, int orientation, int direction) {
            return 16;
        }

        @Override public int getScrollableBlockIncrement(Rectangle visibleRect, int orientation, int direction) {
            return 64;
        }

        @Override public boolean getScrollableTracksViewportWidth() {
            return getParent() instanceof JViewport && getParent().getWidth() >= minTrackWidth;
        }

        @Override public boolean getScrollableTracksViewportHeight() {
            return false;
        }
    }
}
