package xplore;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Searches the in-memory tree; never touches the disk. */
final class NodeSearch {
    record Result(List<Node> nodes, boolean truncated) {}

    private NodeSearch() {}

    /** Inclusive range; an unset range (the default) accepts everything. */
    record Range(long min, long max) {
        static final Range ANY = new Range(Long.MIN_VALUE, Long.MAX_VALUE);

        boolean isSet() { return !this.equals(ANY); }

        /** Entries with an unknown value (Node.UNKNOWN) never pass a range that is set. */
        boolean accepts(long v) { return v != Node.UNKNOWN && v >= min && v <= max; }
    }

    static Predicate<Node> filters(Range size, Range modified, Range created, Range accessed) {
        Predicate<Node> p = n -> true;
        if (size.isSet()) p = p.and(n -> size.accepts(n.size()));
        if (modified.isSet()) p = p.and(n -> modified.accepts(n.modified));
        if (created.isSet()) p = p.and(n -> created.accepts(n.created));
        if (accessed.isSet()) p = p.and(n -> accessed.accepts(n.accessed));
        return p;
    }

    /** Finds matches below (not including) each scope node. Files include links and other non-directories. */
    static Result run(List<Node> scopes, Predicate<Node> match, boolean files, boolean dirs, int limit,
                      BooleanSupplier cancelled) {
        List<Node> out = new ArrayList<>();
        ArrayDeque<Node> stack = new ArrayDeque<>();
        for (Node s : scopes) for (Node c : s.children()) stack.push(c);
        boolean truncated = false;
        while (!stack.isEmpty() && !cancelled.getAsBoolean()) {
            Node n = stack.pop();
            if ((n.kind == Node.Kind.DIR ? dirs : files) && match.test(n)) {
                if (out.size() >= limit) {
                    truncated = true;
                    break;
                }
                out.add(n);
            }
            for (Node c : n.children()) stack.push(c);
        }
        out.sort(Comparator.comparingLong(Node::size).reversed());
        return new Result(out, truncated);
    }
}
