// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * What every search lane needs of a reader's scope (S11 search speed §4), read from the reader's own rule and the documents in it only: never
 * from passages outside it, and never cached (a cache keyed on the tree would miss whenever anyone made a node, and a hidden change would then
 * show in the reader's timing).
 */
final class ScopeDocs {

    private ScopeDocs() {
    }

    /**
     * Passages in scope, summed from {@code chunk_index_documents.passages}; stops counting past {@code most}, and then returns
     * {@code most + 1}. Only the scope's own documents are read.
     */
    static long passages(Connection c, SubtreeScope scope, long most) throws SQLException {
        if (scope.allowed().isEmpty()) {
            return 0;
        }
        try {
            return passages(c, cover(c, scope), most);                // by key, nothing denied opened
        } catch (TooFine e) {
            throw new Uncovered();
        }
    }

    /**
     * {@code WITH docs AS MATERIALIZED (SELECT n.node_id FROM library_nodes n WHERE n.node_type = 'VOLUME' AND <scope>)}, with a trailing
     * space; its arguments are added to {@code args}. It reads the documents under a denial inside an allowed subtree too, so their number shows
     * in its time: a lane uses {@link #with(Cover, List)} where it can.
     */
    static String with(SubtreeScope scope, List<Object> args) {
        return "WITH docs AS MATERIALIZED (SELECT n.node_id FROM library_nodes n WHERE n.node_type = 'VOLUME' AND " + in(scope, args) + ") ";
    }

    /**
     * The node {@code n} is under an allowed subtree and under no denied one; its arguments are added to {@code args}. An empty scope admits
     * nothing.
     */
    static String in(SubtreeScope s, List<Object> args) {
        if (s.allowed().isEmpty()) {
            return "FALSE";
        }
        String one = "n.ltree_path <@ ?::ltree";
        s.allowed().forEach(a -> args.add(a.ltree()));
        String allowed = "(" + s.allowed().stream().map(a -> one).collect(Collectors.joining(" OR ")) + ")";
        if (s.denied().isEmpty()) {
            return allowed;
        }
        args.add(s.denied().stream().map(CallNumber::ltree).collect(Collectors.joining(",", "{", "}")));
        return allowed + " AND NOT n.ltree_path <@ ANY (?::ltree[])";
    }

    /** Whether the scope is whole Libraries with nothing denied, decided from the rule's shape alone: then the Library is the only filter. */
    static boolean wholeLibraries(SubtreeScope s) {
        return !s.allowed().isEmpty() && s.denied().isEmpty() && s.allowed().stream().allMatch(a -> a.depth() == 1);
    }

    /**
     * The Libraries the scope's allowed subtrees are in ({@code chunk_index.library_id}), so a statement plans and reads those partitions only.
     * From the rule's roots alone: what is under them is not read.
     */
    static List<UUID> libraries(Connection c, SubtreeScope s) throws SQLException {
        List<UUID> out = new ArrayList<>();
        if (s.allowed().isEmpty()) {
            return out;
        }
        String roots = s.allowed().stream().map(a -> a.ltree().split("\\.", 2)[0]).distinct().collect(Collectors.joining(",", "{", "}"));
        try (PreparedStatement ps = c.prepareStatement("SELECT l.node_id FROM library_nodes l WHERE l.ltree_path = ANY (?::ltree[]) ORDER BY l.node_id")) {
            ps.setString(1, roots);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getObject(1, UUID.class));
                }
            }
        }
        return out;
    }

    /** A cover holds at most this many keys; a finer Card is not searched (LIMITS): the reader is told to narrow it with under. */
    static final int MOST_KEYS = 20_000;

    /** The cap a search uses: {@link #MOST_KEYS}; a test lowers it to reach the refusal on a small tree. */
    static volatile int mostKeys = MOST_KEYS;

    /** The scope has more than {@link #MOST_KEYS} keys. */
    static final class TooFine extends Exception {
        TooFine(int keys, int most) {
            super("The scope needs " + keys + " keys, more than " + most + ".");
        }
    }

    /**
     * A search's scope has no cover (more than {@link #MOST_KEYS} keys): the search is refused. The old join that tested each row's place in the
     * tree took longer for what it denied, so it is not run. Decided by the reader's own rule and the visible nodes the cover reads.
     */
    static final class Uncovered extends RuntimeException {
        Uncovered() {
            super("The scope has more than " + MOST_KEYS + " keys.", null, false, false);
        }
    }

    /**
     * The scope as keys on the rows (S11 search speed §5): a row is in scope when its Library is one of {@code libraries}, its wing one of
     * {@code wings}, its shelf (parent) one of {@code shelves}, or its document one of {@code docs}. {@code whole}: whole Libraries, nothing
     * denied. {@code partitions}: every Library the scope is in, so a statement plans and reads those partitions only. {@code subtrees} and
     * {@code volumes} give the scope's documents for {@link #with(Cover, List)}: subtrees with nothing denied inside, and documents read
     * one by one.
     */
    record Cover(List<UUID> libraries, List<UUID> wings, List<UUID> shelves, List<UUID> docs, boolean whole, List<UUID> partitions, List<String> subtrees,
            List<UUID> volumes) {

        Cover {
            libraries = List.copyOf(libraries);
            wings = List.copyOf(wings);
            shelves = List.copyOf(shelves);
            docs = List.copyOf(docs);
            partitions = List.copyOf(partitions);
            subtrees = List.copyOf(subtrees);
            volumes = List.copyOf(volumes);
        }

        /** Nothing in scope. */
        boolean empty() {
            return libraries.isEmpty() && wings.isEmpty() && shelves.isEmpty() && docs.isEmpty();
        }

        int keys() {
            return libraries.size() + wings.size() + shelves.size() + docs.size();
        }
    }

    /** One node as the cover reads it. */
    private record Node(UUID id, String path, String type) {
        boolean volume() {
            return type.equals("VOLUME");
        }

        int depth() {
            return path.split("\\.").length;
        }
    }

    /**
     * The scope's cover, from the reader's rule and the nodes it reaches only. An allowed subtree with nothing denied inside is taken whole;
     * one with a denial inside is opened a level at a time (one statement a level): a denied child is skipped without being opened, a child
     * with a denial deeper inside is opened in turn, any other child is taken whole. What a denied subtree holds is never read, so its size
     * cannot show in the time this takes.
     *
     * @throws TooFine when the scope needs more than {@link #MOST_KEYS} keys
     */
    static Cover cover(Connection c, SubtreeScope scope) throws SQLException, TooFine {
        return cover(c, scope, mostKeys);
    }

    /** {@link #cover(Connection, SubtreeScope)} with at most {@code most} keys. */
    static Cover cover(Connection c, SubtreeScope scope, int most) throws SQLException, TooFine {
        Set<UUID> libraries = new LinkedHashSet<>(), wings = new LinkedHashSet<>(), shelves = new LinkedHashSet<>(), docs = new LinkedHashSet<>(),
                volumes = new LinkedHashSet<>();
        Set<String> denied = scope.denied().stream().map(CallNumber::ltree).collect(Collectors.toSet());
        List<String> roots = new ArrayList<>();
        for (CallNumber a : scope.allowed()) {
            if (scope.denied().stream().noneMatch(d -> d.contains(a))) {
                roots.add(a.ltree());
            }
        }
        List<Node> taken = new ArrayList<>(), level = new ArrayList<>();
        for (Node n : nodes(c, "n.ltree_path = ANY (?::ltree[])", array(roots, false))) {
            (opened(n, denied) ? level : taken).add(n);
        }
        while (!level.isEmpty()) {                                     // one statement a level of the tree
            Map<String, List<Node>> children = new LinkedHashMap<>();
            level.forEach(p -> children.put(p.path(), new ArrayList<>()));
            // children by their parent's path (btree, exact): a denied sibling's subtree is never visited, even as index pages
            for (Node n : nodes(c, "nlevel(n.ltree_path) > 1 AND subpath(n.ltree_path, 0, nlevel(n.ltree_path) - 1) = ANY (?::ltree[])",
                    array(level.stream().map(Node::path).toList(), false))) {
                children.get(n.path().substring(0, n.path().lastIndexOf('.'))).add(n);
            }
            List<Node> next = new ArrayList<>();
            for (Node parent : level) {
                List<Node> kids = children.get(parent.path());
                List<Node> vols = kids.stream().filter(Node::volume).toList(), seen = vols.stream().filter(n -> !denied.contains(n.path())).toList();
                if (seen.size() == vols.size()) {
                    if (!vols.isEmpty()) {
                        shelves.add(parent.id());                      // the node's own documents, by their parent
                    }
                } else {
                    seen.forEach(n -> docs.add(n.id()));
                }
                seen.forEach(n -> volumes.add(n.id()));
                for (Node n : kids) {
                    if (!n.volume() && !denied.contains(n.path())) {   // a denied child is not opened
                        (opened(n, denied) ? next : taken).add(n);
                    }
                }
            }
            check(libraries.size() + wings.size() + shelves.size() + docs.size() + volumes.size(), most);
            level = next;
        }
        List<String> subtrees = new ArrayList<>();
        List<Node> deep = new ArrayList<>();
        for (Node n : taken) {
            if (n.volume()) {
                docs.add(n.id());
                volumes.add(n.id());
                continue;
            }
            subtrees.add(n.path());
            switch (n.depth()) {
                case 1 -> libraries.add(n.id());
                case 2 -> wings.add(n.id());
                default -> deep.add(n);
            }
        }
        // a whole subtree below a wing: the shelves in it, itself too, a level at a time by the parent's path (btree, shelves only). One lquery[]
        // over the GiST index tests every entry against every pattern: 0.7 s for 680 subtrees at 1M.
        while (!deep.isEmpty()) {
            deep.forEach(n -> shelves.add(n.id()));
            check(libraries.size() + wings.size() + shelves.size() + docs.size() + volumes.size(), most);
            deep = nodes(c, "nlevel(n.ltree_path) > 1 AND subpath(n.ltree_path, 0, nlevel(n.ltree_path) - 1) = ANY (?::ltree[]) AND n.node_type <> 'VOLUME'",
                    array(deep.stream().map(Node::path).toList(), false));
        }
        check(libraries.size() + wings.size() + shelves.size() + docs.size() + volumes.size(), most);
        return new Cover(List.copyOf(libraries), List.copyOf(wings), List.copyOf(shelves), List.copyOf(docs), wholeLibraries(scope), libraries(c, scope),
                subtrees, List.copyOf(volumes));
    }

    /** Whether a denial lies inside the node, so it is opened rather than taken whole. */
    private static boolean opened(Node n, Set<String> denied) {
        return !n.volume() && denied.stream().anyMatch(d -> d.startsWith(n.path() + "."));
    }

    private static void check(int keys, int most) throws TooFine {
        if (keys > most) {
            throw new TooFine(keys, most);
        }
    }

    private static String array(List<String> items, boolean quoted) {
        return items.stream().map(i -> quoted ? '"' + i + '"' : i).collect(Collectors.joining(",", "{", "}"));
    }

    private static List<Node> nodes(Connection c, String where, String arg) throws SQLException {
        List<Node> out = new ArrayList<>();
        if (arg.equals("{}")) {
            return out;
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT n.node_id, n.ltree_path::text, n.node_type FROM library_nodes n WHERE " + where + " ORDER BY n.ltree_path")) {
            ps.setString(1, arg);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Node(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)));
                }
            }
        }
        return out;
    }

    /**
     * The cover as a test on the row {@code alias} of {@code chunk_index} (or {@code chunk_index_documents}): its partitions, and one of its keys,
     * each an {@code = ANY} of constants that PostgreSQL hashes. No join, nothing read from the tree.
     */
    static String rows(String alias, Cover cover, List<Object> args) {
        if (cover.empty()) {
            return "FALSE";
        }
        args.add(uuids(cover.partitions()));
        StringBuilder sql = new StringBuilder(alias + ".library_id = ANY (?::uuid[])");
        if (cover.whole()) {
            return sql.toString();
        }
        List<String> keys = new ArrayList<>();
        key(keys, args, alias + ".library_id", cover.libraries());
        key(keys, args, alias + ".wing_node_id", cover.wings());
        key(keys, args, alias + ".shelf_node_id", cover.shelves());
        key(keys, args, alias + ".volume_node_id", cover.docs());
        return sql.append(" AND (").append(String.join(" OR ", keys)).append(")").toString();
    }

    /**
     * The cover's keys as one list, for {@code chunk_index.scope_keys} (its Library, wing, shelf and document): whole Libraries by their ids,
     * else every key of the cover. Node ids are unique across kinds, so one overlap test is the four tests of {@link #rows}.
     */
    static List<UUID> keys(Cover cover) {
        if (cover.whole()) {
            return cover.partitions();
        }
        List<UUID> all = new ArrayList<>(cover.keys());
        all.addAll(cover.libraries());
        all.addAll(cover.wings());
        all.addAll(cover.shelves());
        all.addAll(cover.docs());
        return all;
    }

    private static void key(List<String> keys, List<Object> args, String column, List<UUID> ids) {
        if (!ids.isEmpty()) {
            keys.add(column + " = ANY (?::uuid[])");
            args.add(uuids(ids));
        }
    }

    /** The partition of {@code chunk_index} each Library's rows are in: fixed by the Library's id, so read once a Library. */
    private static final java.util.concurrent.ConcurrentHashMap<UUID, String> PARTITIONS = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The partitions of {@code chunk_index} that hold these Libraries' rows, each once, as qualified names. A route that reads a scope's
     * documents names them, so that no condition on the Library is left for the planner to read the partition by (its primary key is
     * {@code (chunk_id, library_id)}: a scan by the Library walks all of it, hidden rows included).
     */
    static List<String> partitions(Connection c, List<UUID> libraries) throws SQLException {
        Set<String> out = new LinkedHashSet<>();
        for (UUID library : libraries) {
            String p = PARTITIONS.get(library);
            if (p == null) {
                try (PreparedStatement ps = c.prepareStatement("SELECT format('%I.%I', n.nspname, k.relname) FROM pg_inherits h JOIN pg_class k ON k.oid = h.inhrelid "
                        + "JOIN pg_namespace n ON n.oid = k.relnamespace CROSS JOIN LATERAL regexp_match(pg_get_expr(k.relpartbound, k.oid), "
                        + "'modulus (\\d+), remainder (\\d+)', 'i') b WHERE h.inhparent = 'chunk_index'::regclass "
                        + "AND satisfies_hash_partition('chunk_index'::regclass, b[1]::int, b[2]::int, ?::uuid)")) {
                    ps.setObject(1, library);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            throw new IllegalStateException("no partition of chunk_index holds Library " + library);
                        }
                        p = rs.getString(1);
                    }
                }
                PARTITIONS.put(library, p);
            }
            out.add(p);
        }
        return List.copyOf(out);
    }

    static String uuids(List<UUID> ids) {
        return ids.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
    }

    /**
     * {@code WITH docs AS MATERIALIZED (...)} from the cover, with a trailing space: the documents of the subtrees taken whole, and those read
     * one by one. Nothing denied is walked.
     */
    static String with(Cover cover, List<Object> args) {
        List<String> parts = new ArrayList<>();
        if (!cover.subtrees().isEmpty()) {
            parts.add("SELECT n.node_id FROM library_nodes n WHERE n.ltree_path ?? ?::lquery[] AND n.node_type = 'VOLUME'");
            args.add(array(cover.subtrees().stream().map(p -> p + ".*").toList(), true));
        }
        if (!cover.volumes().isEmpty()) {
            parts.add("SELECT unnest(?::uuid[])");
            args.add(uuids(cover.volumes()));
        }
        return "WITH docs AS MATERIALIZED (" + (parts.isEmpty() ? "SELECT NULL::uuid AS node_id WHERE FALSE" : "SELECT DISTINCT node_id FROM ("
                + String.join(" UNION ALL ", parts) + ") d(node_id)") + ") ";
    }

    /**
     * {@code WITH docs AS MATERIALIZED (...)} for a search of now, with a trailing space: the cover's documents that have passages, read key by
     * key from {@code chunk_index_documents} (an index probe each), so nothing outside the scope is read and nothing of the tree is walked.
     */
    static String withKeyed(Cover cover, List<Object> args) {
        List<String> parts = new ArrayList<>();
        docs(parts, args, "library_id", cover.whole() ? cover.partitions() : cover.libraries());
        if (!cover.whole()) {
            docs(parts, args, "wing_node_id", cover.wings());
            docs(parts, args, "shelf_node_id", cover.shelves());
            docs(parts, args, "volume_node_id", cover.docs());
        }
        return "WITH docs AS MATERIALIZED (" + (parts.isEmpty() ? "SELECT NULL::uuid AS node_id WHERE FALSE" : String.join(" UNION ALL ", parts)) + ") ";
    }

    private static void docs(List<String> parts, List<Object> args, String column, List<UUID> ids) {
        if (!ids.isEmpty()) {
            parts.add("SELECT d.volume_node_id AS node_id FROM unnest(?::uuid[]) k(id) CROSS JOIN LATERAL (SELECT d.volume_node_id FROM chunk_index_documents d WHERE d."
                    + column + " = k.id AND d.passages > 0) d");
            args.add(uuids(ids));
        }
    }

    /**
     * Passages in the cover, summed from {@code chunk_index_documents.passages} by key; stops counting past {@code most}, and then returns
     * {@code most + 1}. Reads the scope's documents' rows by index, and no others; nothing from the tree. Compute it once a search and give
     * it to every lane's route.
     */
    static long passages(Connection c, Cover cover, long most) throws SQLException {
        if (cover.empty()) {
            return 0;
        }
        List<Object> args = new ArrayList<>();
        List<String> parts = new ArrayList<>();
        part(parts, args, "library_id", cover.whole() ? cover.partitions() : cover.libraries());
        if (!cover.whole()) {
            part(parts, args, "wing_node_id", cover.wings());
            part(parts, args, "shelf_node_id", cover.shelves());
            part(parts, args, "volume_node_id", cover.docs());
        }
        try (Statement st = c.createStatement()) {
            st.execute("SET LOCAL enable_seqscan = off; SET LOCAL max_parallel_workers_per_gather = 0");   // by index, streamed: a wide scope stops early
        }
        try (PreparedStatement ps = c.prepareStatement(String.join(" UNION ALL ", parts))) {
            bind(ps, 1, args);
            ps.setFetchSize(1_000);
            long sum = 0;
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    sum += rs.getInt(1);
                    if (sum > most) {
                        return most + 1;
                    }
                }
            }
            return sum;
        }
    }

    private static void part(List<String> parts, List<Object> args, String column, List<UUID> ids) {
        if (!ids.isEmpty()) {
            // key by key, each an index probe: with many keys an = ANY was planned as a walk of the Library's documents, hidden ones included
            // (90 Wings at 1M: 260 ms, and its time followed the denied documents)
            parts.add("SELECT d.passages FROM unnest(?::uuid[]) k(id) CROSS JOIN LATERAL (SELECT d.passages FROM chunk_index_documents d WHERE d." + column
                    + " = k.id AND d.passages > 0) d");
            args.add(uuids(ids));
        }
    }

    static void bind(PreparedStatement ps, int from, List<Object> args) throws SQLException {
        for (Object a : args) {
            ps.setObject(from++, a);
        }
    }
}
