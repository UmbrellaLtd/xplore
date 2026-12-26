package xplore;

import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.swing.*;
import javax.swing.table.AbstractTableModel;

/** Lets the user pick which drives and folders to scan. Local disks only unless asked otherwise. */
final class DriveDialog extends JDialog {
    private static final class Row {
        final Path path;
        final String type, kind;
        final long total, free;
        boolean selected;

        Row(Path path, String type, String kind, long total, long free, boolean selected) {
            this.path = path;
            this.type = type;
            this.kind = kind;
            this.total = total;
            this.free = free;
            this.selected = selected;
        }
    }

    private final List<Row> rows = new ArrayList<>();
    private final List<Row> custom = new ArrayList<>();
    private final AbstractTableModel tableModel = new AbstractTableModel() {
        final String[] cols = {"Scan", "Path", "Type", "Kind", "Size", "Free"};

        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return cols.length; }
        @Override public String getColumnName(int c) { return cols[c]; }
        @Override public Class<?> getColumnClass(int c) { return c == 0 ? Boolean.class : String.class; }
        @Override public boolean isCellEditable(int r, int c) { return c == 0; }
        @Override public void setValueAt(Object v, int r, int c) { rows.get(r).selected = (Boolean) v; }
        @Override public Object getValueAt(int r, int c) {
            Row w = rows.get(r);
            return switch (c) {
                case 0 -> w.selected;
                case 1 -> w.path.toString();
                case 2 -> w.type;
                case 3 -> w.kind;
                case 4 -> w.total > 0 ? Fmt.size(w.total) : "";
                default -> w.total > 0 ? Fmt.size(w.free) : "";
            };
        }
    };
    private final JCheckBox network = new JCheckBox("Show network drives");
    private List<Path> result;

    private DriveDialog(JFrame owner) {
        super(owner, "Choose drives and folders to scan", true);
        JTable table = new JTable(tableModel);
        table.getColumnModel().getColumn(0).setMaxWidth(50);
        table.getColumnModel().getColumn(1).setPreferredWidth(300);
        add(new JScrollPane(table), BorderLayout.CENTER);

        JButton addFolder = new JButton("Add folder...");
        addFolder.addActionListener(e -> addFolder());
        JButton addPath = new JButton("Add path...");
        addPath.addActionListener(e -> addTypedPath());
        network.addActionListener(e -> reload());
        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT));
        top.add(network);
        top.add(addFolder);
        top.add(addPath);
        add(top, BorderLayout.NORTH);

        JButton ok = new JButton("Scan");
        ok.addActionListener(e -> {
            result = new ArrayList<>();
            for (Row r : rows) if (r.selected) result.add(r.path);
            dispose();
        });
        JButton cancel = new JButton("Cancel");
        cancel.addActionListener(e -> dispose());
        JPanel bottom = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        bottom.add(cancel);
        bottom.add(ok);
        add(bottom, BorderLayout.SOUTH);
        getRootPane().setDefaultButton(ok);

        reload();
        setSize(700, 400);
        setLocationRelativeTo(owner);
    }

    /** Returns the chosen paths, or null if cancelled. */
    static List<Path> choose(JFrame owner) {
        DriveDialog d = new DriveDialog(owner);
        d.setVisible(true);
        return d.result;
    }

    private void reload() {
        List<Path> checked = new ArrayList<>();
        for (Row r : rows) if (r.selected) checked.add(r.path);
        rows.clear();
        for (Drives.Drive d : Drives.detect(network.isSelected())) {
            // network drives are listed but never pre-selected
            rows.add(new Row(d.path(), d.type(), d.network() ? "Network" : "Local", d.total(), d.free(),
                    checked.isEmpty() ? !d.network() : checked.contains(d.path())));
        }
        rows.addAll(custom);
        tableModel.fireTableDataChanged();
    }

    private void addFolder() {
        JFileChooser fc = new JFileChooser();
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) addCustom(fc.getSelectedFile().toPath());
    }

    private void addTypedPath() {
        String s = JOptionPane.showInputDialog(this, "Path (e.g. /mnt/share or \\\\server\\share):");
        if (s == null || s.isBlank()) return;
        try {
            addCustom(Path.of(s.trim()));
        } catch (InvalidPathException e) {
            JOptionPane.showMessageDialog(this, "Invalid path: " + s);
        }
    }

    private void addCustom(Path p) {
        p = p.toAbsolutePath().normalize();
        for (Row r : rows) if (r.path.equals(p)) { r.selected = true; tableModel.fireTableDataChanged(); return; }
        Row r = new Row(p, "", "Folder", 0, 0, true);
        custom.add(r);
        rows.add(r);
        tableModel.fireTableDataChanged();
    }
}
