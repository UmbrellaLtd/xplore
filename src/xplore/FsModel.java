package xplore;

import java.util.*;
import javax.swing.event.EventListenerList;
import javax.swing.event.TreeModelEvent;
import javax.swing.event.TreeModelListener;
import javax.swing.tree.TreeModel;
import javax.swing.tree.TreePath;

/** Swing view of the node tree; children are shown largest first. Accessed on the EDT only. */
final class FsModel implements TreeModel {
    final Node root = Node.virtualRoot();
    private final EventListenerList listeners = new EventListenerList();
    private final Map<Node, Node[]> sorted = new HashMap<>();

    private record Keyed(Node node, long size) {}

    private Node[] sortedChildren(Node n) {
        Node[] c = sorted.get(n);
        if (c == null) {
            Node[] raw = n.children();
            Keyed[] k = new Keyed[raw.length]; // sizes are snapshotted: they change while scanning
            for (int i = 0; i < k.length; i++) k[i] = new Keyed(raw[i], raw[i].size());
            Arrays.sort(k, Comparator.comparingLong(Keyed::size).reversed().thenComparing(x -> x.node().name));
            c = new Node[k.length];
            for (int i = 0; i < k.length; i++) c[i] = k[i].node();
            sorted.put(n, c);
        }
        return c;
    }

    void invalidate(Node n) { sorted.remove(n); }
    void invalidateAll() { sorted.clear(); }

    TreePath pathOf(Node n) {
        LinkedList<Node> l = new LinkedList<>();
        for (; n != null; n = n.parent) l.addFirst(n);
        return new TreePath(l.toArray());
    }

    void fireStructureChanged(Node n) {
        invalidate(n);
        TreeModelEvent e = new TreeModelEvent(this, pathOf(n));
        for (TreeModelListener l : listeners.getListeners(TreeModelListener.class)) l.treeStructureChanged(e);
    }

    @Override public Object getRoot() { return root; }
    @Override public Object getChild(Object parent, int index) { return sortedChildren((Node) parent)[index]; }
    @Override public int getChildCount(Object parent) { return ((Node) parent).children().length; }
    @Override public boolean isLeaf(Object node) { return ((Node) node).kind != Node.Kind.DIR; }
    @Override public void valueForPathChanged(TreePath path, Object newValue) {}
    @Override public int getIndexOfChild(Object parent, Object child) {
        Node[] c = sortedChildren((Node) parent);
        for (int i = 0; i < c.length; i++) if (c[i] == child) return i;
        return -1;
    }
    @Override public void addTreeModelListener(TreeModelListener l) { listeners.add(TreeModelListener.class, l); }
    @Override public void removeTreeModelListener(TreeModelListener l) { listeners.remove(TreeModelListener.class, l); }
}
