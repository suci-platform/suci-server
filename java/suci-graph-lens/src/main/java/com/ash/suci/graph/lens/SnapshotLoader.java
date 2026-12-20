// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.lens;

import com.ash.suci.graph.model.GraphTier;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.postgresql.PGConnection;
import org.postgresql.copy.PGCopyInputStream;

/**
 * Reads the object edges from PostgreSQL for a build (Sprint 10, §4): one REPEATABLE READ transaction exports its snapshot, and the
 * statements are copied in binary from the {@code rdf_quads} partitions by several connections that import it, so every connection reads
 * the same state. The caller has moved its outbox cursor past every committed row first: everything up to that position is in the copy,
 * and replaying from it is idempotent (a graph is reloaded whole).
 */
final class SnapshotLoader {

    /**
     * The counts a build is sized from, read before anything large is allocated: the IRIs exactly, and the object edges as the last build
     * and its overlay counted them (0 at the first build, when only the copy itself can tell).
     */
    record Sizes(long iris, long iriBytes, long edges) {
        /** The peak of a build: the copy (and the room it reserves for the snapshot), the dictionary and its lookup, the snapshot's IRIs. */
        long estimate() {
            return edges * (16 + Staging.SNAPSHOT_BYTES_PER_EDGE) + iris * 72 + iriBytes * 2;
        }
    }

    /** What a build read: the edges, the epoch it read them at, and the sizes it estimated. */
    record Loaded(Staging staging, long bulkEpoch, Sizes sizes) {
    }

    /** Thrown when the estimate is above the ceiling: nothing large was allocated. */
    static final class TooLarge extends Exception {
        final long estimate;

        TooLarge(long estimate) {
            super("the Lens would hold about " + estimate / (1024 * 1024) + " MB");
            this.estimate = estimate;
        }
    }

    private final DataSource ds;
    private final int threads;

    SnapshotLoader(DataSource ds, int threads) {
        this.ds = ds;
        this.threads = threads;
    }

    /**
     * Copies the object edges, every allocation charged to {@code budget}: an estimate above it refuses at once ({@link TooLarge}); a copy
     * that grows past it stops with {@link Mem.Exceeded}. {@code expectedEdges}: the object edges the Lens last held, or 0.
     */
    Loaded load(Mem.Budget budget, long expectedEdges) throws SQLException, IOException, TooLarge, InterruptedException {
        try (Connection main = ds.getConnection()) {
            boolean auto = main.getAutoCommit();
            main.setAutoCommit(false);
            Staging st = null;
            try {
                String snapshot;
                long epoch;
                Sizes sizes;
                List<String> partitions = new ArrayList<>();
                try (Statement s = main.createStatement()) {
                    s.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
                    snapshot = one(s, "SELECT pg_export_snapshot()");
                    epoch = Long.parseLong(one(s, "SELECT epoch FROM cache_epochs WHERE cache_name = 'graph-bulk'"));
                    try (ResultSet rs = s.executeQuery("SELECT count(*), COALESCE(sum(octet_length(lexical)), 0) FROM rdf_terms WHERE kind = 1")) {
                        rs.next();
                        sizes = new Sizes(rs.getLong(1), rs.getLong(2), expectedEdges);
                    }
                    try (ResultSet rs = s.executeQuery("SELECT c.relname FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid "
                            + "WHERE i.inhparent = 'rdf_quads'::regclass ORDER BY 1")) {
                        while (rs.next()) {
                            partitions.add(rs.getString(1));
                        }
                    }
                }
                if (sizes.estimate() > budget.max() - budget.used()) {
                    throw new TooLarge(sizes.estimate() + budget.used());
                }
                st = new Staging(budget);
                Map<Long, Integer> graphs = graphs(main, st);
                st.vertices(sizes.iris(), sizes.iriBytes());
                LongIntMap terms = new LongIntMap(st.mem, sizes.iris());
                List<byte[]> skipped = LensPlans.skipped().stream().map(x -> x.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toList();
                int[] skip = new int[skipped.size()];
                java.util.Arrays.fill(skip, -1);
                PGConnection pg = main.unwrap(PGConnection.class);
                try (DataInputStream in = copy(pg, "COPY (SELECT term_id, lexical FROM rdf_terms WHERE kind = 1 ORDER BY lexical COLLATE \"C\") TO STDOUT (FORMAT binary)")) {
                    for (byte[][] row = row(in); row != null; row = row(in)) {
                        int v = st.vertex(row[1]);
                        terms.put(longOf(row[0]), v);
                        for (int k = 0; k < skip.length; k++) {
                            if (java.util.Arrays.equals(skipped.get(k), row[1])) {
                                skip[k] = v;
                            }
                        }
                    }
                }
                copyQuads(snapshot, partitions, st, terms, graphs, skip);
                main.commit();
                Staging done = st;
                st = null;
                return new Loaded(done, epoch, sizes);
            } finally {
                if (st != null) {
                    st.close();
                }
                main.rollback();
                main.setAutoCommit(auto);
            }
        }
    }

    /** The live graphs, as the scope reads them; returns graph id to input index. */
    static Map<Long, Integer> graphs(Connection c, Staging st) throws SQLException {
        Map<Long, Integer> out = new HashMap<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(GRAPHS + " WHERE g.dropped_at IS NULL")) {
            while (rs.next()) {
                GraphInfo g = graph(rs);
                out.put(g.graphId(), st.graphs.size());
                st.graphs.add(g);
            }
        }
        return out;
    }

    static final String GRAPHS = "SELECT g.graph_id, g.iri, g.tier, cc.card_no, k.iri, g.ltree_path::text, g.dropped_at IS NOT NULL FROM rdf_graphs g "
            + "LEFT JOIN catalog_cards cc ON cc.card_id = g.card_id LEFT JOIN domain_kgs k ON k.kg_id = g.kg_id";

    static GraphInfo graph(ResultSet rs) throws SQLException {
        long cardNo = rs.getLong(4);
        boolean noCard = rs.wasNull();
        if (!noCard && (cardNo <= 0 || cardNo > Integer.MAX_VALUE)) {
            throw new IllegalStateException("card number " + cardNo + " is outside what the Lens holds");
        }
        return new GraphInfo(rs.getLong(1), rs.getString(2), GraphTier.valueOf(rs.getString(3)), noCard ? -1 : (int) cardNo, rs.getString(5),
                GraphInfo.labels(rs.getString(6)));
    }

    private void copyQuads(String snapshot, List<String> partitions, Staging st, LongIntMap terms, Map<Long, Integer> graphs, int[] skip)
            throws SQLException, IOException, InterruptedException {
        int n = Math.max(1, Math.min(threads, partitions.size()));
        ExecutorService pool = Executors.newFixedThreadPool(n, Thread.ofPlatform().daemon().name("suci-graph-lens-copy-", 0).factory());
        try {
            List<Future<Void>> work = new ArrayList<>();
            for (int w = 0; w < n; w++) {
                List<String> mine = new ArrayList<>();
                for (int k = w; k < partitions.size(); k += n) {
                    mine.add(partitions.get(k));
                }
                work.add(pool.submit(() -> {
                    copyPartitions(snapshot, mine, st.newEdges(), terms, graphs, skip);
                    return null;
                }));
            }
            for (Future<Void> f : work) {
                try {
                    f.get();
                } catch (java.util.concurrent.ExecutionException e) {
                    if (e.getCause() instanceof SQLException q) {
                        throw q;
                    }
                    if (e.getCause() instanceof IOException q) {
                        throw q;
                    }
                    if (e.getCause() instanceof Mem.Exceeded q) {
                        throw q;
                    }
                    throw new IllegalStateException(e.getCause());
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private void copyPartitions(String snapshot, List<String> partitions, Staging.Edges out, LongIntMap terms, Map<Long, Integer> graphs, int[] skip)
            throws SQLException, IOException {
        try (Connection c = ds.getConnection()) {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                try (Statement s = c.createStatement()) {
                    s.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
                    s.execute("SET TRANSACTION SNAPSHOT '" + snapshot.replace("'", "") + "'");
                }
                PGConnection pg = c.unwrap(PGConnection.class);
                for (String part : partitions) {
                    if (!part.matches("[a-z0-9_]+")) {
                        throw new IllegalStateException("unexpected partition name " + part);
                    }
                    try (DataInputStream in = copy(pg, "COPY (SELECT g, s, p, o FROM " + part + " WHERE tx_to IS NULL) TO STDOUT (FORMAT binary)")) {
                        for (byte[][] row = row(in); row != null; row = row(in)) {
                            Integer g = graphs.get(longOf(row[0]));
                            int s = terms.get(longOf(row[1])), p = terms.get(longOf(row[2])), o = terms.get(longOf(row[3]));
                            // a literal or blank node at either end is not an object edge; a dropped graph has no statements; rdf:type and
                            // the labels are never drawn, so the Lens does not hold them
                            if (g != null && s >= 0 && p >= 0 && o >= 0 && !skipped(skip, p)) {
                                out.add(g, s, p, o);
                            }
                        }
                    }
                }
                c.commit();
            } finally {
                c.rollback();
                c.setAutoCommit(auto);
            }
        }
    }

    static boolean skipped(int[] skip, int p) {
        for (int k : skip) {
            if (k == p) {
                return true;
            }
        }
        return false;
    }

    // ----------------------------------------------------------------------------------------------------------------- binary COPY

    private static DataInputStream copy(PGConnection pg, String sql) throws SQLException, IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(new PGCopyInputStream(pg, sql), 1 << 16));
        byte[] sig = new byte[11];
        in.readFully(sig);
        if (!new String(sig, 0, 5, java.nio.charset.StandardCharsets.US_ASCII).equals("PGCOP")) {
            throw new IOException("not a binary COPY stream");
        }
        in.readInt();                                    // flags
        in.skipNBytes(in.readInt());                     // header extension
        return in;
    }

    /** The next row's fields (null for SQL NULL), or null at the end. */
    private static byte[][] row(DataInputStream in) throws IOException {
        short n;
        try {
            n = in.readShort();
        } catch (EOFException e) {
            return null;
        }
        if (n < 0) {
            return null;
        }
        byte[][] out = new byte[n][];
        for (int k = 0; k < n; k++) {
            int len = in.readInt();
            if (len >= 0) {
                out[k] = new byte[len];
                in.readFully(out[k]);
            }
        }
        return out;
    }

    private static long longOf(byte[] b) {
        long v = 0;
        for (int k = 0; k < 8; k++) {
            v = (v << 8) | (b[k] & 0xff);
        }
        return v;
    }

    private static String one(Statement s, String sql) throws SQLException {
        try (ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    /** term id to input index, off-heap, open addressing; read by the copy threads after it is filled. */
    static final class LongIntMap {
        private final MemorySegment keys, values;
        private final long mask;

        LongIntMap(Mem mem, long expected) {
            long cap = Long.highestOneBit(Math.max(4, expected * 2 - 1)) << 1;
            keys = mem.longs(cap);
            values = mem.ints(cap);
            values.fill((byte) 0);
            mask = cap - 1;
        }

        void put(long key, int value) {
            for (long slot = Mem.mix(key) & mask; ; slot = (slot + 1) & mask) {
                int v = Mem.i(values, slot);
                if (v == 0 || Mem.l(keys, slot) == key) {
                    Mem.l(keys, slot, key);
                    Mem.i(values, slot, value + 1);
                    return;
                }
            }
        }

        int get(long key) {
            for (long slot = Mem.mix(key) & mask; ; slot = (slot + 1) & mask) {
                int v = Mem.i(values, slot);
                if (v == 0) {
                    return -1;
                }
                if (Mem.l(keys, slot) == key) {
                    return v - 1;
                }
            }
        }
    }
}
