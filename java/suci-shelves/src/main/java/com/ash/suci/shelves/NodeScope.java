// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import com.ash.suci.core.CallNumber;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Allowed and denied subtrees: a reader's reach with one permission, already met for an agent with every person behind it (the API builds it
 * from {@code Authority.scopeNow}). {@link #ALL} is the development stand-in, who sees everything. Shelves never widen it: every member answer
 * is this scope intersected with the Shelf's membership.
 */
public record NodeScope(boolean all, List<CallNumber> allowed, List<CallNumber> denied) {

    /** Everything (the development stand-in only). */
    public static final NodeScope ALL = new NodeScope(true, List.of(), List.of());

    /** Nothing at all (an agent holding nothing). */
    public static final NodeScope NONE = new NodeScope(false, List.of(), List.of());

    public NodeScope {
        allowed = List.copyOf(allowed);
        denied = List.copyOf(denied);
    }

    public static NodeScope of(List<CallNumber> allowed, List<CallNumber> denied) {
        return new NodeScope(false, allowed, denied);
    }

    /** True when the node is under an allowed subtree and under no denied one. */
    public boolean covers(CallNumber node) {
        return all || (allowed.stream().anyMatch(a -> a.contains(node)) && denied.stream().noneMatch(d -> d.contains(node)));
    }

    public boolean empty() {
        return !all && live().isEmpty();
    }

    /** The allowed subtrees no denial swallows, outermost only, in path order. */
    List<CallNumber> live() {
        List<CallNumber> out = new ArrayList<>();
        for (CallNumber a : allowed) {
            if (denied.stream().noneMatch(d -> d.contains(a)) && allowed.stream().noneMatch(b -> !b.equals(a) && b.contains(a))
                    && out.stream().noneMatch(a::equals)) {
                out.add(a);
            }
        }
        out.sort(Comparator.comparing(CallNumber::ltree, NodeScope::ltreeOrder));
        return out;
    }

    /**
     * The scope as an SQL condition on an ltree column, in two parts that agree: index ranges over the column's btree order (each allowed
     * subtree minus the denied subtrees inside it, so a read that starts from the reader's side never walks a hidden subtree), and the plain
     * {@code <@} test beside them. Every literal is a path built by {@link CallNumber#ltree()}, whose labels are ltree characters only.
     */
    public String sql(String column) {
        if (all) {
            return "TRUE";
        }
        List<CallNumber> live = live();
        if (live.isEmpty()) {
            return "FALSE";
        }
        List<String> ranges = ranges(column);
        List<String> tests = new ArrayList<>();
        for (CallNumber a : live) {
            tests.add(lit(a.ltree()));
        }
        StringBuilder sb = new StringBuilder("((").append(String.join(" OR ", ranges)).append(") AND ").append(column).append(" <@ ARRAY[")
                .append(String.join(", ", tests)).append("]::ltree[]");
        List<String> outer = new ArrayList<>();
        for (CallNumber d : denied) {
            if (live.stream().anyMatch(a -> a.contains(d)) && denied.stream().noneMatch(e -> !e.equals(d) && e.contains(d))) {
                outer.add(lit(d.ltree()));
            }
        }
        if (!outer.isEmpty()) {
            sb.append(" AND NOT ").append(column).append(" <@ ARRAY[").append(String.join(", ", outer)).append("]::ltree[]");
        }
        return sb.append(")").toString();
    }

    /**
     * The scope's index ranges over an ltree column's btree order, one condition each, in path order: each allowed subtree minus the denied
     * subtrees inside it. {@link #sql} joins them with OR; a read that must start from the reader's side in every plan reads one range at a
     * time (one index range scan each). Empty when the scope is everything or nothing.
     */
    public List<String> ranges(String column) {
        List<String> ranges = new ArrayList<>();
        if (all) {
            return ranges;
        }
        for (CallNumber a : live()) {
            List<CallNumber> cuts = new ArrayList<>();
            for (CallNumber d : denied) {
                if (a.contains(d) && !a.equals(d) && denied.stream().noneMatch(e -> !e.equals(d) && e.contains(d)) && !cuts.contains(d)) {
                    cuts.add(d);
                }
            }
            cuts.sort(Comparator.comparing(CallNumber::ltree, NodeScope::ltreeOrder));
            String low = lit(a.ltree());
            for (CallNumber d : cuts) {
                String hi = lit(d.ltree());
                ranges.add(range(column, low, hi));
                String after = after(d.ltree());
                if (after == null) {
                    ranges.add("(" + column + " > " + hi + " AND NOT " + column + " <@ " + hi + ")");
                    low = null;
                    break;
                }
                low = lit(after);
            }
            if (low != null) {
                String end = after(a.ltree());
                ranges.add(end == null ? "(" + column + " >= " + low + " AND " + column + " <@ " + lit(a.ltree()) + ")" : range(column, low, lit(end)));
            }
        }
        return ranges;
    }

    /**
     * Whether a node on an ltree column can have anything of this scope at or below it: it is inside the scope ({@link #sql}), or it is above
     * one of the allowed subtrees. A node under a denial, or in no allowed subtree, cannot: a read that joins what lies below a node skips such
     * a node with this test alone, so what a hidden subtree holds is never walked.
     */
    public String reaches(String column) {
        if (all) {
            return "TRUE";
        }
        List<CallNumber> live = live();
        if (live.isEmpty()) {
            return "FALSE";
        }
        return "(" + sql(column) + " OR " + column + " @> ARRAY[" + String.join(", ", live.stream().map(a -> lit(a.ltree())).toList()) + "]::ltree[])";
    }

    private static String range(String column, String low, String high) {
        return "(" + column + " >= " + low + " AND " + column + " < " + high + ")";
    }

    /**
     * The least path after a subtree in ltree's btree order: the last label with '-' (the lowest label character) appended. ltree compares
     * labels by their bytes and then by length, so every path inside the subtree sorts below it and nothing outside falls between
     * (CallNumber labels never hold '-', so the bound itself is never a node). Null when
     * the label is already as long as ltree allows.
     */
    static String after(String path) {
        int dot = path.lastIndexOf('.');
        String last = path.substring(dot + 1);
        return last.length() >= 1000 ? null : path + "-";
    }

    /** ltree's order: label by label, bytes then length; then fewer labels first. */
    static int ltreeOrder(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int k = 0; k < Math.min(x.length, y.length); k++) {
            byte[] p = x[k].getBytes(java.nio.charset.StandardCharsets.UTF_8), q = y[k].getBytes(java.nio.charset.StandardCharsets.UTF_8);
            int c = java.util.Arrays.compareUnsigned(p, 0, Math.min(p.length, q.length), q, 0, Math.min(p.length, q.length));
            if (c != 0) {
                return c;
            }
            if (p.length != q.length) {
                return Integer.compare(p.length, q.length);
            }
        }
        return Integer.compare(x.length, y.length);
    }

    static String lit(String path) {
        if (!path.matches("[A-Za-z0-9_\\-]+(\\.[A-Za-z0-9_\\-]+)*")) {
            throw new IllegalArgumentException("not an ltree path");
        }
        return "'" + path + "'::ltree";
    }
}
