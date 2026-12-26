package xplore;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import xplore.Node.Kind;
import xplore.Node.Status;

/**
 * Scans directory trees into {@link Node}s using a shared thread pool. Every directory is
 * one task; listing it creates the child nodes at once and submits a task per subdirectory.
 * Symbolic links are never followed.
 */
final class DiskScanner {
    final class Job {
        final Node root;
        final boolean sameDevice;
        final Object rootDevice;
        final AtomicInteger pending = new AtomicInteger();
        volatile boolean cancelled;

        Job(Node root, boolean sameDevice) {
            this.root = root;
            this.sameDevice = sameDevice;
            this.rootDevice = sameDevice ? deviceOf(root.path) : null;
        }
    }

    private final ThreadPoolExecutor pool;
    private final List<Job> active = new CopyOnWriteArrayList<>();
    private final Queue<Node> changed = new ConcurrentLinkedQueue<>();
    private final Consumer<Job> onFinished;
    private volatile Set<Path> separateRoots = Set.of();

    final LongAdder dirsScanned = new LongAdder();
    final LongAdder filesScanned = new LongAdder();

    DiskScanner(int threads, Consumer<Job> onFinished) {
        this.onFinished = onFinished;
        pool = new ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "scan");
            t.setDaemon(true);
            return t;
        });
        pool.allowCoreThreadTimeOut(true);
    }

    void setThreads(int n) {
        if (n > pool.getMaximumPoolSize()) {
            pool.setMaximumPoolSize(n);
            pool.setCorePoolSize(n);
        } else {
            pool.setCorePoolSize(n);
            pool.setMaximumPoolSize(n);
        }
    }

    /** Paths that are scanned as roots of their own and therefore skipped when met inside another scan. */
    void setSeparateRoots(Set<Path> roots) { separateRoots = Set.copyOf(roots); }

    int activeJobs() { return active.size(); }

    boolean overlapsActive(Node n) {
        for (Job j : active) if (j.root.isAncestorOrSelf(n) || n.isAncestorOrSelf(j.root)) return true;
        return false;
    }

    void cancelAll() { for (Job j : active) j.cancelled = true; }

    /** Nodes whose children were (re)populated since the last call. */
    Set<Node> drainChanged() {
        Set<Node> s = new LinkedHashSet<>();
        for (Node n; (n = changed.poll()) != null; ) s.add(n);
        return s;
    }

    /** (Re)scans the subtree below {@code dir}; returns null if it overlaps a running scan. */
    synchronized Job start(Node dir, boolean sameDevice) {
        if (dir.path == null || dir.kind != Kind.DIR || overlapsActive(dir)) return null;
        if (active.isEmpty()) {
            dirsScanned.reset();
            filesScanned.reset();
        }
        dir.resetForScan();
        Job j = new Job(dir, sameDevice);
        active.add(j);
        dir.status = Status.SCANNING;
        submit(j, dir);
        return j;
    }

    private void submit(Job j, Node dir) {
        j.pending.incrementAndGet();
        pool.execute(() -> {
            try {
                scanDir(j, dir);
            } catch (Throwable t) {
                dir.status = Status.ERROR;
                dir.note = t.toString();
            } finally {
                if (j.pending.decrementAndGet() == 0) {
                    active.remove(j);
                    onFinished.accept(j);
                }
            }
        });
    }

    private void scanDir(Job j, Node dir) {
        if (j.cancelled) return; // stays PENDING
        if (dir != j.root) {
            if (separateRoots.contains(dir.path)) {
                skip(dir, "scanned separately");
                return;
            }
            Object dev;
            if (j.rootDevice != null && (dev = deviceOf(dir.path)) != null && !j.rootDevice.equals(dev)) {
                skip(dir, "other filesystem");
                return;
            }
        }
        dir.status = Status.SCANNING;
        dirsScanned.increment();

        List<Node> kids = new ArrayList<>();
        Status result = Status.SCANNED;
        String note = null;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir.path)) {
            for (Path p : ds) {
                if (j.cancelled) {
                    dir.status = Status.PENDING;
                    return;
                }
                kids.add(makeChild(dir, p));
            }
        } catch (AccessDeniedException e) {
            result = Status.DENIED;
            note = "access denied";
        } catch (DirectoryIteratorException e) {
            result = Status.ERROR;
            note = e.getCause().getMessage();
        } catch (IOException | SecurityException e) {
            result = Status.ERROR;
            note = e.getMessage();
        }

        long bytes = 0, nfiles = 0, probs = result == Status.SCANNED ? 0 : 1;
        for (Node k : kids) {
            if (k.kind == Kind.DIR) continue; // directories add their own totals when scanned
            bytes += k.size();
            nfiles += k.files();
            probs += k.problems();
        }
        Node[] arr = kids.toArray(new Node[0]);
        dir.setChildren(arr);
        dir.addUp(bytes, nfiles, probs);
        filesScanned.add(nfiles);
        dir.note = note;
        dir.status = result;
        changed.add(dir);
        for (Node k : arr) if (k.kind == Kind.DIR) submit(j, k);
    }

    private void skip(Node dir, String why) {
        dir.status = Status.SKIPPED;
        dir.note = why;
    }

    private static Node makeChild(Node dir, Path p) {
        Path fn = p.getFileName();
        String name = fn == null ? p.toString() : fn.toString();
        BasicFileAttributes a;
        try {
            a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (AccessDeniedException e) {
            return new Node(dir, p, name, Kind.FILE, 0, Status.DENIED, "access denied");
        } catch (IOException | SecurityException e) {
            return new Node(dir, p, name, Kind.FILE, 0, Status.ERROR, e.getMessage());
        }
        Node n;
        if (a.isSymbolicLink()) n = new Node(dir, p, name, Kind.LINK, 0, Status.SCANNED, null);
        else if (a.isDirectory()) n = new Node(dir, p, name, Kind.DIR, 0, Status.PENDING, null);
        else if (a.isRegularFile()) n = new Node(dir, p, name, Kind.FILE, a.size(), Status.SCANNED, null);
        else n = new Node(dir, p, name, Kind.OTHER, 0, Status.SCANNED, null);
        return n.withTimes(a.lastModifiedTime().toMillis(), a.creationTime().toMillis(), a.lastAccessTime().toMillis());
    }

    /** Device id of the filesystem holding p, or null where unsupported (non-unix). */
    static Object deviceOf(Path p) {
        try {
            return Files.getAttribute(p, "unix:dev", LinkOption.NOFOLLOW_LINKS);
        } catch (Exception e) {
            return null;
        }
    }
}
