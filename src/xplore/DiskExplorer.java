package xplore;

import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import javax.swing.tree.DefaultTreeCellRenderer;
import javax.swing.tree.TreePath;
import xplore.Node.Kind;
import xplore.Node.Status;

/** Swing disk usage explorer: scan drives/folders into memory, then rescan subtrees and clean up. */
public final class DiskExplorer extends JFrame {
    private final FsModel model = new FsModel();
    private final JTree tree = new JTree(model);
    private final DiskScanner scanner;
    private final JCheckBox sameFs = new JCheckBox("Stay on one filesystem", true);
    private final JLabel status = new JLabel(" ");
    private boolean deleting;

    private static final int SEARCH_LIMIT = 20_000;
    private final JTextField searchField = new JTextField(24);
    private final JComboBox<String> modeBox = new JComboBox<>(new String[]{"Contains", "Wildcards (* ?)", "Regex"});
    private final JCheckBox caseBox = new JCheckBox("Match case");
    private final JCheckBox pathBox = new JCheckBox("Full path");
    private final JCheckBox filesBox = new JCheckBox("Files", true);
    private final JCheckBox dirsBox = new JCheckBox("Directories", true);
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final String[] UNITS = {"B", "KB", "MB", "GB", "TB"};
    private final JTextField minSize = new JTextField(6), maxSize = new JTextField(6);
    private final JComboBox<String> minUnit = new JComboBox<>(UNITS), maxUnit = new JComboBox<>(UNITS);
    private final JTextField[] modifiedRange = {new JTextField(11), new JTextField(11)};
    private final JTextField[] createdRange = {new JTextField(11), new JTextField(11)};
    private final JTextField[] accessedRange = {new JTextField(11), new JTextField(11)};
    private final JLabel searchInfo = new JLabel(" ");
    private final List<Node> results = new ArrayList<>();
    private final JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT);
    private final JPanel resultsPanel = new JPanel(new BorderLayout());
    private SwingWorker<NodeSearch.Result, Void> searchWorker;
    private final AbstractTableModel resultsModel = new AbstractTableModel() {
        @Override public int getRowCount() { return results.size(); }
        @Override public int getColumnCount() { return 4; }
        @Override public String getColumnName(int c) { return new String[]{"Path", "Size", "Type", "Modified"}[c]; }
        @Override public Object getValueAt(int r, int c) {
            Node n = results.get(r);
            return switch (c) {
                case 0 -> n.path.toString();
                case 1 -> Fmt.size(n.size());
                case 2 -> n.kind == Kind.DIR ? "Directory" : "File";
                default -> n.modified == Node.UNKNOWN ? ""
                        : DATE_TIME.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(n.modified), ZoneId.systemDefault()));
            };
        }
    };

    private final Action addAction = action("Add drives/paths...", null, e -> addTargets());
    private final Action rescanAction = action("Rescan", KeyStroke.getKeyStroke(KeyEvent.VK_F5, 0), e -> rescanSelected());
    private final Action deleteAction = action("Delete...", KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0), e -> deleteSelected());
    private final Action cancelAction = action("Cancel scan", null, e -> cancelScans());
    private final Action removeAction = action("Remove from list", null, e -> removeTargets());
    private final Action openAction = action("Open in file manager", null, e -> openSelected());
    private final Action copyAction = action("Copy path", null, e -> copyPath());

    public DiskExplorer() {
        super("Xplore - disk explorer");
        int maxThreads = Math.max(1, Runtime.getRuntime().availableProcessors() - 1); // always leave one CPU free
        int threadCount = Math.min(16, maxThreads);
        scanner = new DiskScanner(threadCount,
                job -> SwingUtilities.invokeLater(() -> jobFinished(job)));

        tree.setLargeModel(true);
        tree.setRowHeight(20);
        tree.setCellRenderer(new Renderer());
        tree.setScrollsOnExpand(false);
        ToolTipManager.sharedInstance().registerComponent(tree);
        for (Action a : List.of(rescanAction, deleteAction)) {
            KeyStroke ks = (KeyStroke) a.getValue(Action.ACCELERATOR_KEY);
            tree.getInputMap(JComponent.WHEN_FOCUSED).put(ks, a.getValue(Action.NAME));
            tree.getActionMap().put(a.getValue(Action.NAME), a);
        }
        tree.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) { popup(e); }
            @Override public void mouseReleased(MouseEvent e) { popup(e); }
        });

        JSpinner threads = new JSpinner(new SpinnerNumberModel(threadCount, 1, maxThreads, 1));
        threads.addChangeListener(e -> scanner.setThreads((Integer) threads.getValue()));

        JToolBar bar = new JToolBar();
        bar.setFloatable(false);
        for (Action a : List.of(addAction, rescanAction, deleteAction, cancelAction, removeAction)) bar.add(a);
        bar.addSeparator();
        bar.add(sameFs);
        bar.addSeparator();
        bar.add(new JLabel("Threads: "));
        bar.add(threads);

        JPanel north = new JPanel(new BorderLayout());
        north.add(bar, BorderLayout.NORTH);
        north.add(buildSearchBar(), BorderLayout.SOUTH);
        add(north, BorderLayout.NORTH);
        JScrollPane treeScroll = new JScrollPane(tree);
        treeScroll.setMinimumSize(new Dimension(100, 60));
        split.setTopComponent(treeScroll);
        split.setBottomComponent(buildResultsPanel());
        split.setResizeWeight(1.0); // window resizing goes to the tree, the divider decides the rest
        split.setContinuousLayout(true);
        split.setDividerSize(0);
        add(split, BorderLayout.CENTER);
        status.setBorder(BorderFactory.createEmptyBorder(3, 6, 3, 6));
        add(status, BorderLayout.SOUTH);
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        setSize(1000, 700);
        setLocationRelativeTo(null);

        new javax.swing.Timer(400, e -> tick()).start();
        tree.expandPath(model.pathOf(model.root));
        SwingUtilities.invokeLater(this::addTargets);
    }

    // ---- scanning -------------------------------------------------------------------------

    private void addTargets() {
        List<Path> chosen = DriveDialog.choose(this);
        if (chosen == null) return;
        chosen.sort(Comparator.comparingInt((Path p) -> p.getNameCount()).reversed()); // inner paths first
        List<String> rejected = new ArrayList<>();
        for (Path p : chosen) {
            p = p.toAbsolutePath().normalize();
            if (findTarget(p) != null) continue;
            Node covering = coveringScan(p);
            if (covering != null) {
                rejected.add(p + " (already scanned as part of " + covering.path + "; rescan it instead)");
                continue;
            }
            Node n = new Node(model.root, p, p.toString(), Kind.DIR, 0, Status.PENDING, null);
            synchronized (model.root) {
                Node[] old = model.root.children();
                Node[] c = Arrays.copyOf(old, old.length + 1);
                c[old.length] = n;
                model.root.setChildren(c);
            }
            scanner.setSeparateRoots(targetPaths());
        }
        refresh(model.root);
        for (Node n : model.root.children()) if (n.status == Status.PENDING) startScan(n);
        if (!rejected.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Not added:\n" + String.join("\n", rejected));
        }
    }

    private Node findTarget(Path p) {
        for (Node n : model.root.children()) if (n.path.equals(p)) return n;
        return null;
    }

    /** An existing target whose scan has already descended into p (so p would be counted twice). */
    private Node coveringScan(Path p) {
        for (Node t : model.root.children()) {
            if (!p.startsWith(t.path)) continue;
            Node cur = t;
            for (Path part : t.path.relativize(p)) {
                Node next = null;
                for (Node c : cur.children()) if (c.name.equals(part.toString())) { next = c; break; }
                if (next == null) { cur = null; break; }
                cur = next;
            }
            if (cur != null && cur.status != Status.SKIPPED && cur.status != Status.PENDING) return t;
        }
        return null;
    }

    private Set<Path> targetPaths() {
        Set<Path> s = new HashSet<>();
        for (Node n : model.root.children()) s.add(n.path);
        return s;
    }

    private boolean startScan(Node n) {
        if (scanner.start(n, sameFs.isSelected()) == null) return false;
        refresh(n);
        return true;
    }

    private void rescanSelected() {
        if (deleting) return;
        List<Node> targets = new ArrayList<>();
        for (Node n : selectedNodes()) {
            if (n == model.root) { targets.addAll(Arrays.asList(model.root.children())); continue; }
            targets.add(n.kind == Kind.DIR ? n : n.parent); // a file is rescanned via its directory
        }
        if (targets.isEmpty()) targets.addAll(Arrays.asList(model.root.children()));
        int busy = 0;
        for (Node n : topLevel(targets)) {
            if (n.path == null) continue;
            if (Files.notExists(n.path, LinkOption.NOFOLLOW_LINKS)) {
                removeNode(n);
            } else if (!startScan(n)) {
                busy++;
            }
        }
        if (busy > 0) JOptionPane.showMessageDialog(this, busy + " item(s) overlap a running scan and were not started.");
    }

    private void jobFinished(DiskScanner.Job job) {
        model.invalidateAll();
        if (job.root.isAttached()) refresh(job.root);
        tick();
    }

    private void tick() {
        for (Node n : scanner.drainChanged()) {
            model.invalidate(n);
            TreePath p = model.pathOf(n);
            if (tree.isExpanded(p)) {
                model.fireStructureChanged(n);
                tree.expandPath(p);
            }
        }
        int jobs = scanner.activeJobs();
        cancelAction.setEnabled(jobs > 0);
        deleteAction.setEnabled(!deleting);
        Node r = model.root;
        String s = String.format("%s in %,d files", Fmt.size(r.size()), r.files());
        if (r.problems() > 0) s += String.format(" - %,d inaccessible entries", r.problems());
        if (jobs > 0) s = String.format("Scanning (%d running, %,d dirs done)... ", jobs, scanner.dirsScanned.sum()) + s;
        if (deleting) s = "Deleting... " + s;
        status.setText(s);
        tree.treeDidChange();
    }

    /** Rebuilds the subtree view below n while keeping already expanded folders open. */
    private void refresh(Node n) {
        TreePath p = model.pathOf(n);
        boolean wasExpanded = tree.isExpanded(p);
        Enumeration<TreePath> ex = tree.getExpandedDescendants(p);
        List<TreePath> saved = ex == null ? List.of() : Collections.list(ex);
        model.fireStructureChanged(n);
        if (wasExpanded || n == model.root) tree.expandPath(p);
        for (TreePath sp : saved) if (((Node) sp.getLastPathComponent()).isAttached()) tree.expandPath(sp);
    }

    // ---- selection / cleanup --------------------------------------------------------------

    private List<Node> selectedNodes() {
        TreePath[] ps = tree.getSelectionPaths();
        List<Node> l = new ArrayList<>();
        if (ps != null) for (TreePath p : ps) l.add((Node) p.getLastPathComponent());
        return l;
    }

    /** Drops nodes that lie below another node of the list. */
    private static List<Node> topLevel(List<Node> in) {
        Set<Node> set = new LinkedHashSet<>(in);
        List<Node> out = new ArrayList<>();
        outer:
        for (Node n : set) {
            for (Node p = n.parent; p != null; p = p.parent) if (set.contains(p)) continue outer;
            out.add(n);
        }
        return out;
    }

    private void removeNode(Node n) {
        Node parent = n.parent;
        n.detach();
        model.invalidateAll();
        if (parent == model.root) scanner.setSeparateRoots(targetPaths());
        refresh(parent);
    }

    private void removeTargets() {
        for (Node n : topLevel(selectedNodes())) {
            if (n.parent != model.root) continue;
            if (scanner.overlapsActive(n)) {
                JOptionPane.showMessageDialog(this, "Cancel the running scan of " + n.name + " first.");
                continue;
            }
            removeNode(n);
        }
    }

    private void deleteSelected() {
        if (deleting) return;
        List<Node> sel = topLevel(selectedNodes());
        if (sel.isEmpty()) return;
        for (Node n : sel) {
            if (n.parent == null || n.parent == model.root) {
                msg("A scan root can't be deleted here. Use 'Remove from list' to forget it.");
                return;
            }
            if (scanner.overlapsActive(n)) {
                msg("A scan overlaps " + n.name + ". Wait for it or cancel it first.");
                return;
            }
        }
        long bytes = 0, files = 0;
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < sel.size(); i++) {
            bytes += sel.get(i).size();
            files += sel.get(i).files();
            if (i < 10) names.append("\n  ").append(sel.get(i).path);
        }
        if (sel.size() > 10) names.append("\n  ... and ").append(sel.size() - 10).append(" more");
        boolean trash = Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH);
        String[] options = trash ? new String[]{"Move to Trash", "Delete permanently", "Cancel"}
                : new String[]{"Delete permanently", "Cancel"};
        int c = JOptionPane.showOptionDialog(this,
                String.format("Delete %d item(s), %s, %,d files?%s", sel.size(), Fmt.size(bytes), files, names),
                "Confirm delete", JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, options,
                options[options.length - 1]);
        if (c < 0 || options[c].equals("Cancel")) return;
        boolean toTrash = options[c].equals("Move to Trash");

        deleting = true;
        tick();
        new SwingWorker<List<String>, Void>() {
            @Override protected List<String> doInBackground() {
                List<String> failures = new ArrayList<>();
                for (Node n : sel) {
                    if (toTrash) moveToTrash(n.path, failures);
                    else deleteTree(n.path, failures);
                }
                return failures;
            }

            @Override protected void done() {
                deleting = false;
                for (Node n : sel) {
                    if (Files.notExists(n.path, LinkOption.NOFOLLOW_LINKS)) removeNode(n);
                    else if (n.kind == Kind.DIR) startScan(n); // partially deleted: re-read what is left
                }
                tick();
                try {
                    List<String> f = get();
                    if (!f.isEmpty()) {
                        String t = String.join("\n", f.subList(0, Math.min(f.size(), 20)));
                        msg(f.size() + " problem(s) while deleting:\n" + t + (f.size() > 20 ? "\n..." : ""));
                    }
                } catch (Exception e) {
                    msg("Delete failed: " + e);
                }
            }
        }.execute();
    }

    private static void moveToTrash(Path p, List<String> failures) {
        try {
            if (!Desktop.getDesktop().moveToTrash(p.toFile())) failures.add(p + ": could not move to trash");
        } catch (RuntimeException e) {
            failures.add(p + ": " + e.getMessage());
        }
    }

    private static void deleteTree(Path root, List<String> failures) {
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                    try { Files.delete(f); } catch (IOException e) { fail(f, e); }
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFileFailed(Path f, IOException e) {
                    fail(f, e);
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult postVisitDirectory(Path d, IOException e) {
                    if (e != null) fail(d, e);
                    try {
                        Files.delete(d);
                    } catch (DirectoryNotEmptyException ignored) { // already reported through its content
                    } catch (IOException ex) {
                        fail(d, ex);
                    }
                    return FileVisitResult.CONTINUE;
                }

                private void fail(Path p, IOException e) {
                    if (failures.size() < 500) failures.add(p + ": " + e.getClass().getSimpleName());
                }
            });
        } catch (IOException e) {
            failures.add(root + ": " + e);
        }
    }

    // ---- search ---------------------------------------------------------------------------

    private JComponent buildSearchBar() {
        JPanel rows = new JPanel(new GridLayout(0, 1));
        JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        JButton go = new JButton("Find");
        go.addActionListener(e -> search());
        searchField.addActionListener(e -> search());
        searchField.setToolTipText("Searches the scanned tree in memory, below the selected folder (or everywhere)");
        modeBox.setToolTipText("<html>Contains: names containing the text<br>"
                + "Wildcards: * = any characters, ? = one character; the whole name must match (e.g. *.log)<br>"
                + "Regex: Java regular expression, matched anywhere (use ^ and $ to anchor)</html>");
        for (Component c : new Component[]{new JLabel("Find:"), searchField, modeBox, caseBox, pathBox,
                new JSeparator(SwingConstants.VERTICAL), filesBox, dirsBox, go}) p.add(c);
        p.getComponent(5).setPreferredSize(new Dimension(2, 20));
        rows.add(p);

        String dateTip = "yyyy-MM-dd or yyyy-MM-dd HH:mm; empty = unlimited. A date alone covers the whole day.";
        JPanel r2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        for (Component c : new Component[]{new JLabel("Size min:"), minSize, minUnit, new JLabel("max:"), maxSize,
                maxUnit, new JLabel("   Modified from:"), modifiedRange[0], new JLabel("to:"), modifiedRange[1]}) r2.add(c);
        JPanel r3 = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        for (Component c : new Component[]{new JLabel("Created from:"), createdRange[0], new JLabel("to:"),
                createdRange[1], new JLabel("   Accessed from:"), accessedRange[0], new JLabel("to:"),
                accessedRange[1]}) r3.add(c);
        for (JTextField[] f : List.of(modifiedRange, createdRange, accessedRange)) {
            f[0].setToolTipText(dateTip);
            f[1].setToolTipText(dateTip);
        }
        minSize.setToolTipText("Directories are compared by their total size");
        for (JTextField f : createdRange) {
            f.setToolTipText(dateTip + " Only meaningful if the filesystem records creation time.");
        }
        for (JTextField f : accessedRange) {
            f.setToolTipText(dateTip + " Unreliable on filesystems mounted with noatime/relatime.");
        }
        rows.add(r2);
        rows.add(r3);
        return rows;
    }

    private JComponent buildResultsPanel() {
        JTable table = new JTable(resultsModel);
        table.setAutoCreateRowSorter(false);
        table.getColumnModel().getColumn(0).setPreferredWidth(700);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        Runnable reveal = () -> {
            int r = table.getSelectedRow();
            if (r >= 0) reveal(results.get(r));
        };
        table.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) { if (e.getClickCount() == 2) reveal.run(); }
        });
        MouseAdapter popup = new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) { resultsPopup(table, e); }
            @Override public void mouseReleased(MouseEvent e) { resultsPopup(table, e); }
        };
        table.addMouseListener(popup);
        table.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "reveal");
        table.getActionMap().put("reveal", action("reveal", null, e -> reveal.run()));

        JButton close = new JButton("Close");
        close.addActionListener(e -> showResults(false));
        JPanel head = new JPanel(new BorderLayout());
        head.setBorder(BorderFactory.createEmptyBorder(2, 6, 2, 6));
        head.add(searchInfo, BorderLayout.CENTER);
        JButton copyAll = new JButton("Copy all paths");
        copyAll.addActionListener(e -> copyResultPaths());
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        buttons.add(copyAll);
        buttons.add(close);
        head.add(buttons, BorderLayout.EAST);
        JScrollPane sp = new JScrollPane(table);
        resultsPanel.add(head, BorderLayout.NORTH);
        resultsPanel.add(sp, BorderLayout.CENTER);
        resultsPanel.setMinimumSize(new Dimension(100, 60));
        resultsPanel.setVisible(false);
        return resultsPanel;
    }

    private void search() {
        String q = searchField.getText();
        boolean files = filesBox.isSelected(), dirs = dirsBox.isSelected();
        if (!files && !dirs) {
            msg("Select files, directories or both.");
            return;
        }
        Pattern pattern;
        try {
            int flags = caseBox.isSelected() ? 0 : Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
            String regex = switch (modeBox.getSelectedIndex()) {
                case 1 -> globToRegex(q);
                case 2 -> q;
                default -> Pattern.quote(q);
            };
            pattern = Pattern.compile(regex, flags);
        } catch (PatternSyntaxException e) {
            msg("Invalid regex: " + e.getDescription());
            return;
        }
        boolean fullPath = pathBox.isSelected();
        Predicate<Node> match = n -> pattern.matcher(fullPath ? n.path.toString() : n.name).find();
        try {
            NodeSearch.Range size = sizeRange(), mod = dateRange(modifiedRange), cre = dateRange(createdRange),
                    acc = dateRange(accessedRange);
            if (q.isEmpty() && !size.isSet() && !mod.isSet() && !cre.isSet() && !acc.isSet()) return;
            match = match.and(NodeSearch.filters(size, mod, cre, acc));
        } catch (IllegalArgumentException e) {
            msg(e.getMessage());
            return;
        }

        List<Node> scopes = new ArrayList<>();
        for (Node n : topLevel(selectedNodes())) scopes.add(n.kind == Kind.DIR ? n : n.parent);
        if (scopes.isEmpty()) scopes.add(model.root);
        scopes = topLevel(scopes);

        if (searchWorker != null) searchWorker.cancel(true);
        searchInfo.setText("Searching...");
        showResults(true);
        List<Node> scopeList = scopes;
        Predicate<Node> matcher = match;
        SwingWorker<NodeSearch.Result, Void> w = new SwingWorker<>() {
            @Override protected NodeSearch.Result doInBackground() {
                return NodeSearch.run(scopeList, matcher, files, dirs, SEARCH_LIMIT, this::isCancelled);
            }

            @Override protected void done() {
                if (isCancelled()) return;
                try {
                    NodeSearch.Result r = get();
                    results.clear();
                    results.addAll(r.nodes());
                    resultsModel.fireTableDataChanged();
                    String where = scopeList.contains(model.root) ? "everywhere" : "in selection";
                    searchInfo.setText(String.format("%,d match(es) %s%s - double-click to show in tree", results.size(),
                            where, r.truncated() ? String.format(" (stopped at %,d)", SEARCH_LIMIT) : ""));
                } catch (InterruptedException | ExecutionException e) {
                    searchInfo.setText("Search failed: " + e);
                }
            }
        };
        searchWorker = w;
        w.execute();
    }

    /** Wildcard pattern (* and ?) that must match the whole text. */
    private static String globToRegex(String glob) {
        StringBuilder sb = new StringBuilder("^");
        StringBuilder literal = new StringBuilder();
        for (char c : glob.toCharArray()) {
            if (c != '*' && c != '?') {
                literal.append(c);
                continue;
            }
            if (!literal.isEmpty()) sb.append(Pattern.quote(literal.toString()));
            literal.setLength(0);
            sb.append(c == '*' ? ".*" : ".");
        }
        if (!literal.isEmpty()) sb.append(Pattern.quote(literal.toString()));
        return sb.append('$').toString();
    }

    private NodeSearch.Range sizeRange() {
        long min = parseSize(minSize, minUnit, Long.MIN_VALUE), max = parseSize(maxSize, maxUnit, Long.MAX_VALUE);
        if (min > max) throw new IllegalArgumentException("Minimum size is larger than maximum size.");
        return new NodeSearch.Range(min, max);
    }

    private static long parseSize(JTextField f, JComboBox<String> unit, long ifEmpty) {
        String t = f.getText().trim().replace(',', '.');
        if (t.isEmpty()) return ifEmpty;
        try {
            double v = Double.parseDouble(t) * Math.pow(1024, unit.getSelectedIndex());
            if (v < 0) throw new NumberFormatException();
            return (long) v;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid size: " + f.getText());
        }
    }

    private static NodeSearch.Range dateRange(JTextField[] f) {
        long from = parseDate(f[0], false, Long.MIN_VALUE), to = parseDate(f[1], true, Long.MAX_VALUE);
        if (from > to) throw new IllegalArgumentException("Date range start is after its end.");
        return new NodeSearch.Range(from, to);
    }

    /** A date alone means the whole day; as an end value it is inclusive. */
    private static long parseDate(JTextField f, boolean end, long ifEmpty) {
        String t = f.getText().trim();
        if (t.isEmpty()) return ifEmpty;
        ZoneId z = ZoneId.systemDefault();
        try {
            LocalDateTime dt;
            if (t.length() > 10) {
                dt = LocalDateTime.parse(t.replace('T', ' '), DATE_TIME);
                return dt.atZone(z).toInstant().toEpochMilli() + (end ? 60_000 - 1 : 0);
            }
            LocalDate d = LocalDate.parse(t);
            return (end ? d.plusDays(1) : d).atStartOfDay(z).toInstant().toEpochMilli() - (end ? 1 : 0);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Invalid date '" + t + "'. Use yyyy-MM-dd or yyyy-MM-dd HH:mm.");
        }
    }

    /** The results sit below the tree in a split pane; the divider only exists while they are shown. */
    private void showResults(boolean show) {
        if (resultsPanel.isVisible() == show) return;
        resultsPanel.setVisible(show);
        split.setDividerSize(show ? 8 : 0);
        if (show) SwingUtilities.invokeLater(() -> split.setDividerLocation(0.6));
        else split.revalidate();
    }

    private void copyResultPaths() {
        if (results.isEmpty()) return;
        StringBuilder sb = new StringBuilder();
        for (Node n : results) sb.append(n.path).append('\n');
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(sb.toString()), null);
        searchInfo.setText(String.format("Copied %,d path(s) to the clipboard", results.size()));
    }

    private void resultsPopup(JTable table, MouseEvent e) {
        if (!e.isPopupTrigger()) return;
        int r = table.rowAtPoint(e.getPoint());
        if (r < 0) return;
        table.setRowSelectionInterval(r, r);
        Node n = results.get(r);
        JPopupMenu m = new JPopupMenu();
        m.add(action(n.kind == Kind.DIR ? "Open folder" : "Open with default app", null, a -> openWithDefaultApp(n)));
        m.add(action("Open containing folder", null, a -> openContainingFolder(n)));
        m.add(action("Show in tree", null, a -> reveal(n)));
        m.add(action("Copy path", null, a ->
                Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(n.path.toString()), null)));
        m.add(action("Copy all result paths", null, a -> copyResultPaths()));
        m.show(table, e.getX(), e.getY());
    }

    private void openWithDefaultApp(Node n) {
        if (Files.notExists(n.path, LinkOption.NOFOLLOW_LINKS)) {
            msg("No longer on disk: " + n.path);
            return;
        }
        // opening an executable runs it, so ask first
        if (n.kind != Kind.DIR && Files.isExecutable(n.path)
                && JOptionPane.showConfirmDialog(this, n.name + " is executable and may run when opened.\nOpen it anyway?",
                "Open executable", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.YES_OPTION) {
            return;
        }
        desktopOpen(n.path.toFile());
    }

    /** Opens the file manager with the entry preselected, falling back to just opening the parent folder. */
    private void openContainingFolder(Node n) {
        File f = n.path.toFile();
        Desktop d = Desktop.isDesktopSupported() ? Desktop.getDesktop() : null;
        if (d != null && d.isSupported(Desktop.Action.BROWSE_FILE_DIR)) {
            try {
                d.browseFileDirectory(f);
                return;
            } catch (RuntimeException ignored) { // fall through
            }
        }
        File parent = f.getParentFile();
        new Thread(() -> {
            if (!selectViaDbus(f) && parent != null) SwingUtilities.invokeLater(() -> desktopOpen(parent));
        }, "show-in-folder").start();
    }

    /** Linux: ask whatever file manager is running (Nautilus, Dolphin, Nemo, Thunar...) to select the entry. */
    private static boolean selectViaDbus(File f) {
        if (!System.getProperty("os.name", "").toLowerCase().contains("linux")) return false;
        try {
            Process p = new ProcessBuilder("dbus-send", "--session", "--print-reply", "--type=method_call",
                    "--dest=org.freedesktop.FileManager1", "/org/freedesktop/FileManager1",
                    "org.freedesktop.FileManager1.ShowItems", "array:string:" + f.toURI(), "string:")
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroy();
                return false;
            }
            return p.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    private void desktopOpen(File f) {
        try {
            if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                msg("Opening files is not supported on this desktop.");
                return;
            }
            Desktop.getDesktop().open(f);
        } catch (IOException | RuntimeException e) {
            msg("Can't open " + f + ": " + e.getMessage());
        }
    }

    private void reveal(Node n) {
        if (!n.isAttached()) {
            msg("That entry is no longer in the tree.");
            return;
        }
        TreePath p = model.pathOf(n);
        tree.setSelectionPath(p);
        tree.scrollPathToVisible(p);
        tree.requestFocusInWindow();
    }

    // ---- misc ui --------------------------------------------------------------------------

    private void openSelected() {
        List<Node> sel = selectedNodes();
        if (sel.isEmpty() || sel.get(0).path == null) return;
        File f = sel.get(0).path.toFile();
        if (sel.get(0).kind != Kind.DIR) f = f.getParentFile();
        desktopOpen(f);
    }

    private void copyPath() {
        StringBuilder sb = new StringBuilder();
        for (Node n : selectedNodes()) if (n.path != null) sb.append(n.path).append('\n');
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(sb.toString().trim()), null);
    }

    private void popup(MouseEvent e) {
        if (!e.isPopupTrigger()) return;
        TreePath p = tree.getPathForLocation(e.getX(), e.getY());
        if (p == null) return;
        if (!tree.isPathSelected(p)) tree.setSelectionPath(p);
        JPopupMenu m = new JPopupMenu();
        for (Action a : List.of(rescanAction, deleteAction, openAction, copyAction, removeAction)) m.add(a);
        m.show(tree, e.getX(), e.getY());
    }

    private void cancelScans() { scanner.cancelAll(); }

    private void msg(String s) { JOptionPane.showMessageDialog(this, s); }

    private static Action action(String name, KeyStroke key, java.awt.event.ActionListener l) {
        AbstractAction a = new AbstractAction(name) {
            @Override public void actionPerformed(java.awt.event.ActionEvent e) { l.actionPerformed(e); }
        };
        if (key != null) a.putValue(Action.ACCELERATOR_KEY, key);
        return a;
    }

    private static final class Renderer extends DefaultTreeCellRenderer {
        private static final Color DENIED = new Color(0xC62828), WARN = new Color(0xE65100), DIM = Color.GRAY;

        @Override
        public Component getTreeCellRendererComponent(JTree t, Object v, boolean sel, boolean exp, boolean leaf,
                                                      int row, boolean focus) {
            super.getTreeCellRendererComponent(t, v, sel, exp, leaf, row, focus);
            Node n = (Node) v;
            StringBuilder sb = new StringBuilder(n.name);
            Color c = null;
            sb.append("   ").append(Fmt.size(n.size()));
            if (n.parent != null && n.parent.size() > 0) {
                sb.append(String.format(" (%.1f%%)", 100.0 * n.size() / n.parent.size()));
            }
            if (n.kind == Kind.DIR && n.files() > 0) sb.append(String.format("  - %,d files", n.files()));
            switch (n.status) {
                case DENIED -> { sb.append("  [ACCESS DENIED]"); c = DENIED; }
                case ERROR -> { sb.append("  [error: ").append(n.note).append(']'); c = DENIED; }
                case SKIPPED -> { sb.append("  [skipped: ").append(n.note).append(']'); c = DIM; }
                case SCANNING -> sb.append("  [scanning...]");
                case PENDING -> { if (n.kind == Kind.DIR) { sb.append("  [not scanned]"); c = DIM; } }
                case SCANNED -> {
                    if (n.problems() > 0) {
                        sb.append(String.format("  [%,d inaccessible]", n.problems()));
                        c = WARN;
                    }
                }
            }
            setText(sb.toString());
            setToolTipText(n.path == null ? null : n.path.toString());
            if (c != null && !sel) setForeground(c);
            return this;
        }
    }
}
