package xplore;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-memory representation of one path (disk, directory, file...).
 * Totals (size, files, problems) of a directory cover its whole subtree and are
 * maintained incrementally, so scans, rescans and deletes only touch the ancestors.
 */
final class Node {
    enum Kind { DIR, FILE, LINK, OTHER }

    /** PENDING = not (yet) scanned, DENIED/ERROR = could not be read, SKIPPED = deliberately not entered. */
    enum Status { PENDING, SCANNING, SCANNED, DENIED, ERROR, SKIPPED }

    static final Node[] NONE = new Node[0];
    static final long UNKNOWN = Long.MIN_VALUE;

    final String name;
    final Path path;       // null for the virtual root
    final Node parent;
    final Kind kind;
    volatile Status status;
    volatile String note;

    // epoch millis of the entry itself (not of its content); set before the node is published
    long modified = UNKNOWN, created = UNKNOWN, accessed = UNKNOWN;

    private volatile Node[] children = NONE;
    private final AtomicLong size = new AtomicLong();
    private final AtomicLong files = new AtomicLong();
    private final AtomicLong problems = new AtomicLong(); // inaccessible entries in subtree

    Node(Node parent, Path path, String name, Kind kind, long size, Status status, String note) {
        this.parent = parent;
        this.path = path;
        this.name = name;
        this.kind = kind;
        this.status = status;
        this.note = note;
        this.size.set(size);
        this.files.set(kind == Kind.FILE && status == Status.SCANNED ? 1 : 0);
        this.problems.set(status == Status.DENIED || status == Status.ERROR ? 1 : 0);
    }

    Node withTimes(long modified, long created, long accessed) {
        this.modified = modified;
        this.created = created;
        this.accessed = accessed;
        return this;
    }

    static Node virtualRoot() {
        return new Node(null, null, "This computer", Kind.DIR, 0, Status.SCANNED, null);
    }

    Node[] children() { return children; }
    void setChildren(Node[] c) { children = c; }
    long size() { return size.get(); }
    long files() { return files.get(); }
    long problems() { return problems.get(); }

    /** Adds the deltas to this node and all its ancestors. */
    void addUp(long bytes, long fileCount, long problemCount) {
        for (Node n = this; n != null; n = n.parent) {
            n.size.addAndGet(bytes);
            n.files.addAndGet(fileCount);
            n.problems.addAndGet(problemCount);
        }
    }

    private void subtractFromAncestors() {
        if (parent != null) parent.addUp(-size(), -files(), -problems());
    }

    /** Forget everything below this directory so it can be scanned again. */
    void resetForScan() {
        subtractFromAncestors();
        size.set(0);
        files.set(0);
        problems.set(0);
        children = NONE;
        status = Status.PENDING;
        note = null;
    }

    /** Removes this node from the tree and from the totals of its ancestors. */
    void detach() {
        subtractFromAncestors();
        if (parent == null) return;
        synchronized (parent) {
            Node[] c = parent.children;
            Node[] r = new Node[c.length];
            int i = 0;
            for (Node n : c) if (n != this) r[i++] = n;
            parent.children = i == c.length ? c : Arrays.copyOf(r, i);
        }
    }

    boolean isAncestorOrSelf(Node other) {
        for (Node n = other; n != null; n = n.parent) if (n == this) return true;
        return false;
    }

    boolean isAttached() {
        for (Node n = this; n.parent != null; n = n.parent) {
            boolean found = false;
            for (Node c : n.parent.children) if (c == n) { found = true; break; }
            if (!found) return false;
        }
        return true;
    }

    @Override public String toString() { return name; }
}
