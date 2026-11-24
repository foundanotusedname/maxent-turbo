package density.desktop;

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import javax.swing.BorderFactory;
import javax.swing.DefaultCellEditor;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.table.AbstractTableModel;

import static density.DesktopText.text;

final class DesktopTables {
    private DesktopTables() {}

    static JScrollPane viewport(JTable table, int height) {
        JScrollPane result = new JScrollPane(table);
        result.setPreferredSize(new Dimension(250, height));
        result.setMinimumSize(new Dimension(80, 65));
        result.setBorder(BorderFactory.createEmptyBorder());
        result.setMaximumSize(new Dimension(Integer.MAX_VALUE, height));
        return result;
    }

    static void finishEditing(JTable table) {
        if (table.isEditing() && !table.getCellEditor().stopCellEditing()) {
            throw new IllegalArgumentException(text("Finish editing the current table cell.", "请完成当前表格单元格的编辑。"));
        }
    }

    static final class Selection<T> extends AbstractTableModel {
        private final List<T> items = new ArrayList<>();
        private final List<Boolean> checks = new ArrayList<>();
        private final Function<T,String> label;
        private final Function<T,String> detail;
        private final Predicate<T> canSelect;
        private final String heading;
        private final JTable table;

        Selection(String heading, Function<T,String> label, Function<T,String> detail, Predicate<T> canSelect) {
            this.heading = heading;
            this.label = label;
            this.detail = detail;
            this.canSelect = canSelect;
            table = new JTable(this);
            table.setRowHeight(26);
            table.getTableHeader().setReorderingAllowed(false);
            table.getColumnModel().getColumn(0).setMaxWidth(50);
            table.getColumnModel().getColumn(0).setPreferredWidth(48);
            table.getColumnModel().getColumn(1).setPreferredWidth(175);
            if (detail != null) table.getColumnModel().getColumn(2).setPreferredWidth(145);
            table.getAccessibleContext().setAccessibleName(heading);
        }

        JPanel view(int height) {
            JButton all = new JButton(text("Select all", "全选"));
            JButton none = new JButton(text("Select none", "全不选"));
            all.addActionListener(e -> chooseAll(true));
            none.addActionListener(e -> chooseAll(false));
            JPanel panel = new JPanel(new BorderLayout(0, 5));
            panel.add(DesktopForms.row(all, none), BorderLayout.PAGE_START);
            panel.add(viewport(table, height), BorderLayout.CENTER);
            panel.setMaximumSize(new Dimension(Integer.MAX_VALUE, height + all.getPreferredSize().height + 13));
            return panel;
        }

        void replace(Collection<T> rows) {
            items.clear();
            items.addAll(rows);
            checks.clear();
            for (T item : items) checks.add(canSelect.test(item));
            fireTableDataChanged();
        }

        List<T> selected() {
            finishEditing(table);
            List<T> result = new ArrayList<>();
            for (int i = 0; i < items.size(); i++) if (checks.get(i)) result.add(items.get(i));
            return result;
        }

        private void chooseAll(boolean selected) {
            finishEditing(table);
            for (int i = 0; i < items.size(); i++) checks.set(i, selected && canSelect.test(items.get(i)));
            fireTableDataChanged();
        }

        @Override public int getRowCount() { return items.size(); }
        @Override public int getColumnCount() { return detail == null ? 2 : 3; }
        @Override public String getColumnName(int col) { return col == 0 ? text("Use", "选用") : col == 1 ? heading : text("Status", "状态"); }
        @Override public Class<?> getColumnClass(int col) { return col == 0 ? Boolean.class : String.class; }
        @Override public boolean isCellEditable(int row, int col) { return col == 0 && canSelect.test(items.get(row)); }
        @Override public Object getValueAt(int row, int col) {
            return col == 0 ? checks.get(row) : col == 1 ? label.apply(items.get(row)) : detail.apply(items.get(row));
        }
        @Override public void setValueAt(Object value, int row, int col) {
            checks.set(row, Boolean.TRUE.equals(value) && canSelect.test(items.get(row)));
            fireTableCellUpdated(row, col);
        }
    }

    static final class Layers extends AbstractTableModel {
        private final List<Map<String,Object>> rows = new ArrayList<>();
        private final JTable table = new JTable(this);

        Layers() {
            table.setRowHeight(25);
            table.getTableHeader().setReorderingAllowed(false);
            JComboBox<String> editor = new JComboBox<>(new String[]{
                text("Continuous", "连续"), text("Categorical", "分类")
            });
            table.getColumnModel().getColumn(0).setPreferredWidth(130);
            table.getColumnModel().getColumn(1).setPreferredWidth(110);
            table.getColumnModel().getColumn(1).setCellEditor(new DefaultCellEditor(editor));
            table.getAccessibleContext().setAccessibleName(text("Training variables and layer types", "训练变量与图层类型"));
        }

        JScrollPane view() { return viewport(table, 142); }

        void replace(List<String> layers) {
            rows.clear();
            for (String name : layers) {
                Map<String,Object> row = new LinkedHashMap<>();
                row.put("name", name);
                row.put("categorical", false);
                rows.add(row);
            }
            fireTableDataChanged();
        }

        List<Map<String,Object>> values() {
            finishEditing(table);
            List<Map<String,Object>> result = new ArrayList<>();
            for (Map<String,Object> row : rows) result.add(new LinkedHashMap<>(row));
            return result;
        }

        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return 2; }
        @Override public String getColumnName(int col) {
            return col == 0 ? text("Variable", "变量") : text("Variable Type", "变量类型");
        }
        @Override public Class<?> getColumnClass(int col) { return String.class; }
        @Override public boolean isCellEditable(int row, int col) { return col == 1; }
        @Override public Object getValueAt(int row, int col) {
            if (col == 0) return rows.get(row).get("name");
            return Boolean.TRUE.equals(rows.get(row).get("categorical"))
                ? text("Categorical", "分类") : text("Continuous", "连续");
        }
        @Override public void setValueAt(Object value, int row, int col) {
            if (col == 1) {
                String str = String.valueOf(value);
                boolean isCat = text("Categorical", "分类").equals(str)
                    || "Categorical".equalsIgnoreCase(str) || "分类".equals(str);
                rows.get(row).put("categorical", isCat);
                fireTableCellUpdated(row, col);
            }
        }
    }

    static final class Scenarios extends AbstractTableModel {
        private static final Set<String> RESERVED_IDS = new HashSet<>(Arrays.asList(
            "con","prn","aux","nul","com1","com2","com3","com4","com5","com6","com7","com8","com9",
            "lpt1","lpt2","lpt3","lpt4","lpt5","lpt6","lpt7","lpt8","lpt9"));
        private final List<Scenario> rows = new ArrayList<>();
        private final JTable table = new JTable(this);

        Scenarios() {
            table.setRowHeight(25);
            table.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
            table.getTableHeader().setReorderingAllowed(false);
            table.getColumnModel().getColumn(0).setPreferredWidth(100);
            table.getColumnModel().getColumn(1).setPreferredWidth(160);
            table.getColumnModel().getColumn(2).setPreferredWidth(32);
            table.setToolTipText(text("Double-click a scenario name to edit it. Output paths use a filesystem-safe scenario ID.",
                "双击情景名称即可编辑。输出路径使用符合文件名规则的情景标识。"));
            table.getAccessibleContext().setAccessibleName(text("Projection scenarios", "预测情景"));
        }

        JPanel view() {
            JButton add = new JButton(text("Add folders", "添加目录"));
            JButton remove = new JButton(text("Remove", "移除"));
            JButton clear = new JButton(text("Clear", "清空"));
            JButton crs = new JButton(text("Set CRS", "设置 CRS"));
            add.addActionListener(e -> selectFolders());
            remove.addActionListener(e -> {
                finishEditing(table);
                int[] indices = table.getSelectedRows();
                for (int i = indices.length - 1; i >= 0; i--) rows.remove(indices[i]);
                fireTableDataChanged();
            });
            clear.addActionListener(e -> {
                if (table.isEditing()) table.getCellEditor().cancelCellEditing();
                rows.clear();
                fireTableDataChanged();
            });
            crs.addActionListener(e -> editCrs());
            JPanel result = new JPanel(new BorderLayout(0, 5));
            result.add(viewport(table, 118), BorderLayout.CENTER);
            result.add(DesktopForms.row(add, remove, clear, DesktopForms.help(crs, "CRS",
                text("Coordinate reference system. An EPSG code can be supplied for MXE layers without coordinate reference information.",
                    "坐标参考系。MXE 图层缺少坐标参考信息时可指定 EPSG 代码。"))), BorderLayout.PAGE_END);
            result.setMaximumSize(new Dimension(Integer.MAX_VALUE, 168));
            return result;
        }

        List<Map<String,Object>> values() {
            finishEditing(table);
            List<Map<String,Object>> result = new ArrayList<>();
            Set<String> used = new HashSet<>();
            for (Scenario scenario : rows) {
                String id = scenarioId(scenario.label, used);
                Map<String,Object> row = new LinkedHashMap<>();
                row.put("id", id);
                row.put("label", scenario.label);
                row.put("directory", scenario.directory.toString());
                if (scenario.epsg != null) {
                    row.put("epsg", scenario.epsg);
                    row.put("projectedCrs", scenario.projected);
                }
                result.add(row);
            }
            return result;
        }

        private void selectFolders() {
            JFileChooser chooser = DesktopForms.chooser(text("Add projection scenarios (GeoTIFF or MXE)", "添加预测情景（GeoTIFF 或 MXE）"),
                JFileChooser.DIRECTORIES_ONLY, "");
            chooser.setMultiSelectionEnabled(true);
            if (chooser.showOpenDialog(table) != JFileChooser.APPROVE_OPTION) return;
            File[] chosen = chooser.getSelectedFiles();
            if (chosen.length == 0 && chooser.getSelectedFile() != null) chosen = new File[]{chooser.getSelectedFile()};
            for (File file : chosen) {
                Path path = file.toPath().toAbsolutePath().normalize();
                if (rows.stream().noneMatch(item -> item.directory.equals(path))) rows.add(new Scenario(path));
            }
            fireTableDataChanged();
        }

        private void editCrs() {
            finishEditing(table);
            int index = table.getSelectedRow();
            if (index < 0 || table.getSelectedRowCount() != 1) {
                JOptionPane.showMessageDialog(table, text("Select exactly one scenario.", "请选择一个情景。"),
                    text("Coordinate reference system", "坐标参考系"), JOptionPane.INFORMATION_MESSAGE);
                return;
            }
            Scenario scenario = rows.get(index);
            JTextField epsg = new JTextField(scenario.epsg == null ? "" : scenario.epsg.toString(), 12);
            JCheckBox projected = new JCheckBox(text("EPSG code is for a projected CRS", "EPSG 代码对应投影坐标参考系"),
                scenario.projected);
            JPanel form = DesktopForms.stack();
            DesktopForms.add(form, DesktopForms.labeled(text("EPSG code (optional)", "EPSG 代码（可选）"), epsg,
                text("An EPSG code identifies a coordinate reference system. Enter one only when the source files lack coordinate reference information. For example, WGS 84 is EPSG:4326.",
                    "EPSG 代码是坐标参考系的标识。仅在源文件缺少坐标参考信息时填写。WGS 84 的代码为 EPSG:4326。")));
            DesktopForms.add(form, projected);
            if (JOptionPane.showConfirmDialog(table, form, text("Scenario coordinate reference system", "情景坐标参考系"), JOptionPane.OK_CANCEL_OPTION)
                != JOptionPane.OK_OPTION) return;
            String value = epsg.getText().trim();
            try {
                Integer code = value.isEmpty() ? null : Integer.valueOf(value);
                if (code != null && (code < 1024 || code > 32766)) throw new NumberFormatException();
                scenario.epsg = code;
                scenario.projected = code != null && projected.isSelected();
                fireTableRowsUpdated(index, index);
            } catch (NumberFormatException invalid) {
                JOptionPane.showMessageDialog(table, text("Enter an integer EPSG code from 1024 to 32766.", "请输入 1024 到 32766 之间的整数 EPSG 代码。"),
                    text("Coordinate reference system", "坐标参考系"), JOptionPane.WARNING_MESSAGE);
            }
        }

        private static String scenarioId(String label, Set<String> used) {
            String base = label.trim().replaceAll("[^A-Za-z0-9._-]+", "_").replaceAll("^[^A-Za-z0-9]+|[._-]+$", "");
            if (base.isEmpty()) base = "scenario";
            if (base.length() > 54) base = base.substring(0, 54);
            String firstSegment = base.split("\\.", 2)[0].toLowerCase(Locale.ROOT);
            if (RESERVED_IDS.contains(firstSegment)) base = "scenario_" + base;
            String candidate = base;
            for (int index = 2; !used.add(candidate.toLowerCase(Locale.ROOT)); index++) candidate = base + "_" + index;
            return candidate;
        }

        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return 3; }
        @Override public String getColumnName(int col) { return new String[]{text("Scenario name", "情景名称"), text("Folder", "目录"), "EPSG"}[col]; }
        @Override public boolean isCellEditable(int row, int col) { return col == 0; }
        @Override public Object getValueAt(int row, int col) {
            Scenario scenario = rows.get(row);
            return col == 0 ? scenario.label : col == 1 ? scenario.directory.toString()
                : scenario.epsg == null ? "" : scenario.epsg.toString();
        }
        @Override public void setValueAt(Object value, int row, int col) {
            String label = String.valueOf(value).trim();
            if (!label.isEmpty()) rows.get(row).label = label;
            fireTableCellUpdated(row, col);
        }

        private static final class Scenario {
            final Path directory;
            String label;
            Integer epsg;
            boolean projected;

            Scenario(Path directory) {
                this.directory = directory;
                Path name = directory.getFileName();
                label = name == null ? text("scenario", "情景") : name.toString();
            }
        }
    }
}
