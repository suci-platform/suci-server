// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.bulk;

import com.ash.suci.graph.pg.bulk.QuadWorker.Key;
import com.ash.suci.graph.pg.write.TermCollector;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.ToLongFunction;
import java.util.zip.GZIPInputStream;
import javax.sql.DataSource;

/**
 * Loads an N-Quads file into the PostgreSQL graph at the speed of COPY (Sprint 8, section 3 of the contract).
 *
 * <p><b>The path.</b> The file is split on line boundaries; each range is parsed by RIOT on its own thread, every term is hashed with
 * {@link com.ash.suci.graph.model.TermIds} (so no id is asked of the database), and two binary COPYs per thread carry the statements and
 * the terms. Terms land in an UNLOGGED staging table, are made distinct and sorted by id in one statement, checked for collisions, and
 * inserted in id order with {@code ON CONFLICT DO NOTHING}. A term whose computed id is held by a different term (or that already has
 * an id from an earlier collision) takes the id the dictionary says; statements are then read a second time with that map, so the
 * common case, no collision, costs one pass.
 *
 * <p><b>Rebuild</b> ({@link LoadOptions#rebuild}): refused unless {@code rdf_quads} is empty. The quad indexes are dropped, the
 * statements are copied straight into the partitions, and the indexes are built again per partition in parallel (see {@link QuadIndexes}),
 * then ANALYZE. <b>Incremental</b>: statements go to an UNLOGGED staging table and into the live table with {@code ON CONFLICT DO NOTHING}.
 * Either way the staging tables are dropped, and a failed rebuild empties {@code rdf_quads} again and restores its indexes.
 */
public final class BulkLoader {

    private final DataSource ds;
    private final LoadOptions opt;

    /** @param ds connections whose search_path is the Sūci schema (as the server's pool is) */
    public BulkLoader(DataSource ds, LoadOptions opt) {
        this.ds = ds;
        this.opt = opt;
    }

    public LoadReport load(Path file) throws SQLException, IOException {
        if (!Files.isReadable(file)) {
            throw new IOException("cannot read " + file);
        }
        long t0 = System.nanoTime();
        String run = Long.toHexString(System.nanoTime() & 0xFFFFFFFFFFL);
        String st = "loader_terms_" + run;
        String stu = "loader_distinct_" + run;
        String stm = "loader_remap_" + run;
        String sq = "loader_quads_" + run;
        long txMicros = Instant.now().getEpochSecond() * 1_000_000L + Instant.now().getNano() / 1000;
        boolean gz = file.getFileName().toString().endsWith(".gz");
        List<ChunkStream.Range> ranges = gz ? List.of(new ChunkStream.Range(0, Files.size(file))) : ChunkStream.split(file, opt.workers());
        List<QuadIndexes.Def> indexes = null;
        boolean dropped = false;
        boolean built = false;
        List<String[]> termConstraints = null;       // rebuild into an empty dictionary: its constraints are dropped for the insert and added after
        boolean termsDropped = false;
        CompletableFuture<Long> idx = null;
        Graphs graphs = new Graphs();
        Connection termLock = null;
        try (Connection m = ds.getConnection()) {
            m.setAutoCommit(true);
            try (Statement s = m.createStatement()) {
                s.execute("SET synchronous_commit = off");
                s.execute("SET work_mem = '" + opt.workMem() + "'");
                s.execute("SET maintenance_work_mem = '" + opt.maintenanceWorkMem() + "'");
                if (opt.rebuild()) {
                    try (ResultSet rs = s.executeQuery("SELECT EXISTS (SELECT 1 FROM rdf_quads)")) {
                        rs.next();
                        if (rs.getBoolean(1)) {
                            throw new IllegalStateException("a rebuild load needs an empty store; use the incremental load for one that has statements");
                        }
                    }
                }
                s.execute("CREATE UNLOGGED TABLE " + st + " (term_id bigint, kind smallint, lexical text, datatype_id bigint, dt_check bigint, lang text, term_hash bytea)");
                if (!opt.rebuild()) {
                    s.execute("CREATE UNLOGGED TABLE " + sq + " (g bigint, s bigint, p bigint, o bigint, tx_from timestamptz)");
                }
            }
            String quadTarget = opt.rebuild() ? "rdf_quads" : sq;
            String quadSql = "COPY " + quadTarget + " (g, s, p, o, tx_from) FROM STDIN (FORMAT BINARY)";
            String termSql = "COPY " + st + " (term_id, kind, lexical, datatype_id, dt_check, lang, term_hash) FROM STDIN (FORMAT BINARY)";
            if (opt.rebuild()) {
                indexes = QuadIndexes.capture(m);
                QuadIndexes.drop(m, indexes);
                dropped = true;
                try (Statement s = m.createStatement(); ResultSet rs = s.executeQuery("SELECT NOT EXISTS (SELECT 1 FROM rdf_terms)")) {
                    rs.next();
                    if (rs.getBoolean(1)) {
                        termConstraints = termConstraints(m);
                        dropTermConstraints(m, termConstraints);
                        termsDropped = true;
                    }
                }
            }

            long tp = System.nanoTime();
            String tag = fileTag(file);
            long read = runPass(file, gz, ranges, quadSql, termSql, null, txMicros, graphs, tag);
            Duration parse = Duration.ofNanos(System.nanoTime() - tp);

            long tt = System.nanoTime();
            // from the first read of the dictionary until this load's statements are in (several autocommit statements later), every term
            // it found there must stay: the collector waits for this lock (TermCollector)
            termLock = shareTerms();
            Map<Key, Long> remap = resolveCollisions(m, st, stu, stm);
            Duration terms = Duration.ofNanos(System.nanoTime() - tt);
            boolean second = !remap.isEmpty();
            Duration quadTime = Duration.ZERO;
            if (second) {
                long t2 = System.nanoTime();
                try (Statement s = m.createStatement()) {
                    s.execute("TRUNCATE " + quadTarget);            // rebuild: it was empty; incremental: this load's staging
                }
                runPass(file, gz, ranges, quadSql, null, remap, txMicros, graphs, tag);
                quadTime = Duration.ofNanos(System.nanoTime() - t2);
            }
            tt = System.nanoTime();
            long termsAdded;
            try (Statement s = m.createStatement()) {
                termsAdded = s.executeUpdate(termInsert(!remap.isEmpty(), stu, stm, termsDropped));
            }
            trace("term insert", tt);
            if (termsDropped) {
                tt = System.nanoTime();
                addTermConstraints(m, termConstraints);
                termsDropped = false;
                trace("term constraints", tt);
            }
            terms = terms.plus(Duration.ofNanos(System.nanoTime() - tt));

            long added;
            long tq = System.nanoTime();
            Duration indexTime = Duration.ZERO;
            if (opt.rebuild()) {
                // Measured: building them while the terms are settled gains nothing (both want the disk and the WAL), so one after the other
                long ti = System.nanoTime();
                idx = startIndexes(indexes);
                long dup = join(idx);
                idx = null;
                built = true;
                indexTime = Duration.ofNanos(System.nanoTime() - ti);
                added = read - dup;
                trace("quad indexes", ti);
            } else {
                added = insertQuads(m, sq);
            }
            quadTime = quadTime.plus(Duration.ofNanos(System.nanoTime() - tq)).minus(indexTime);
            release(termLock);
            termLock = null;
            if (opt.rebuild()) {
                bumpGraphBulk(m);
            }

            long ta = System.nanoTime();
            try (Statement s = m.createStatement()) {
                s.execute("ANALYZE rdf_terms");
                s.execute("ANALYZE rdf_graphs");
                s.execute("ANALYZE rdf_quads");
            }
            Duration analyze = Duration.ofNanos(System.nanoTime() - ta);
            return new LoadReport(opt.rebuild(), read, added, termsAdded, graphs.count(), remap.size(), second, parse, terms, quadTime, indexTime, analyze,
                    Duration.ofNanos(System.nanoTime() - t0));
        } catch (SQLException | IOException | RuntimeException e) {
            if (idx != null) {
                awaitQuietly(idx);
            }
            if (dropped && !built || termsDropped) {
                restore(indexes, dropped && !built, termConstraints, termsDropped);
            }
            // an incremental load may have committed statements before it failed: whatever was read from the store before may be stale
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(true);
                bumpGraphBulk(c);
            } catch (SQLException again) {
                e.addSuppressed(again);
            }
            throw e;
        } finally {
            release(termLock);
            graphs.close();
            drop(st, stu, stm, sq);
        }
    }

    /** The staged statements and the {@code graph-bulk} epoch in one transaction: no reader sees the statements under the epoch before them. */
    private static long insertQuads(Connection m, String staging) throws SQLException {
        m.setAutoCommit(false);
        try (Statement s = m.createStatement()) {
            long added = s.executeUpdate("INSERT INTO rdf_quads (g, s, p, o, tx_from) SELECT g, s, p, o, tx_from FROM " + staging + " ON CONFLICT DO NOTHING");
            bumpGraphBulk(m);
            m.commit();
            return added;
        } catch (SQLException | RuntimeException e) {
            m.rollback();
            throw e;
        } finally {
            m.setAutoCommit(true);
        }
    }

    /**
     * The store changed without the outbox: a load writes no outbox rows, so whatever reads the graph from the outbox (the Graph Lens)
     * learns of it only from the {@code graph-bulk} epoch, and rebuilds.
     */
    static void bumpGraphBulk(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("SELECT bump_epoch('graph-bulk')");
        }
    }

    /**
     * Holds the dictionary's shared lock ({@link TermCollector#LOCK}) on a connection of its own, from before this load reads the dictionary
     * until its statements are in, in both modes: the load runs as several autocommit statements, so a transaction lock would not last, and a
     * session lock on the working connection could be left behind in the pool if the load failed.
     */
    private Connection shareTerms() throws SQLException {
        Connection c = ds.getConnection();
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_lock_shared(?)")) {
            c.setAutoCommit(true);
            ps.setLong(1, TermCollector.LOCK);
            ps.execute();
            return c;
        } catch (SQLException | RuntimeException e) {
            c.close();
            throw e;
        }
    }

    private static void release(Connection c) {
        if (c == null) {
            return;
        }
        try (c; PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_unlock_shared(?)")) {
            ps.setLong(1, TermCollector.LOCK);
            ps.execute();
        } catch (SQLException e) {
            // closing the connection below is what matters: the pool's connection is ended if it cannot be used
        }
    }

    /**
     * The tag in front of this file's blank-node labels: the first 64 bits of the file's SHA-256. A blank node's label means something
     * only inside its document, so two files' {@code _:b0} must be two nodes; the same file loaded again names the same nodes, so the
     * incremental load of a file already loaded adds nothing.
     */
    public static String fileTag(Path file) throws IOException {
        java.security.MessageDigest sha;
        try {
            sha = java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from this Java runtime", e);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[1 << 20];
            for (int n; (n = in.read(buf)) > 0; ) {
                sha.update(buf, 0, n);
            }
        }
        return "f" + java.util.HexFormat.of().formatHex(sha.digest(), 0, 8) + "_";
    }

    private CompletableFuture<Long> startIndexes(List<QuadIndexes.Def> indexes) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return QuadIndexes.rebuild(ds, indexes, opt.indexWorkers(), opt.maintenanceWorkMem());
            } catch (SQLException e) {
                throw new CompletionException(e);
            }
        });
    }

    private static long join(CompletableFuture<Long> f) throws SQLException {
        try {
            return f.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof SQLException s) {
                throw s;
            }
            throw e;
        }
    }

    private static void awaitQuietly(CompletableFuture<Long> f) {
        try {
            f.join();
        } catch (RuntimeException ignored) {
            // the caller is already failing or throwing the work away
        }
    }

    /** After a failed rebuild: the store was empty when the load began, so empty it again and put its indexes back. */
    private void restore(List<QuadIndexes.Def> indexes, boolean quadIndexes, List<String[]> termConstraints, boolean termConstraintsDropped) {
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            if (quadIndexes) {
                s.execute("TRUNCATE rdf_quads");
                QuadIndexes.rebuild(ds, indexes, 2, opt.maintenanceWorkMem());
            }
            if (termConstraintsDropped) {
                s.execute("TRUNCATE rdf_terms");
                addTermConstraints(c, termConstraints);
            }
        } catch (SQLException ignored) {
            // the original failure is the one to report; a store without indexes is rebuilt by the next rebuild load
        }
    }

    private void drop(String... tables) {
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            for (String t : tables) {
                s.execute("DROP TABLE IF EXISTS " + t);
            }
        } catch (SQLException ignored) {
            // unlogged scratch tables named loader_*: a later load does not reuse them
        }
    }

    private long runPass(Path file, boolean gz, List<ChunkStream.Range> ranges, String quadSql, String termSql, Map<Key, Long> remap, long txMicros,
            Graphs graphs, String fileTag) throws SQLException, IOException {
        TermSeen seen = TermSeen.forFile(Files.size(file));
        ExecutorService pool = Executors.newFixedThreadPool(ranges.size());
        try {
            List<Future<QuadWorker.Result>> fs = new ArrayList<>();
            for (ChunkStream.Range r : ranges) {
                Connection q = ds.getConnection();
                Connection t = null;
                try {
                    t = termSql == null ? null : ds.getConnection();
                } catch (SQLException e) {
                    q.close();
                    throw e;
                }
                fs.add(pool.submit(new QuadWorker(q, quadSql, t, termSql, () -> {
                    try {
                        InputStream in = gz ? new GZIPInputStream(Files.newInputStream(file), 1 << 16) : ChunkStream.open(file, r);
                        return in;
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }, graphs, opt.defaultGraph(), remap, txMicros, seen, fileTag)));
            }
            long total = 0;
            Throwable failure = null;
            for (Future<QuadWorker.Result> f : fs) {
                try {
                    total += f.get().quads();
                } catch (ExecutionException e) {
                    if (failure == null) {
                        failure = e.getCause();
                        pool.shutdownNow();
                    }
                } catch (java.util.concurrent.CancellationException ignored) {
                    // cancelled after the first failure
                }
            }
            if (failure != null) {
                Throwable root = failure instanceof java.io.UncheckedIOException u ? u.getCause() : failure;
                if (root instanceof SQLException s) {
                    throw s;
                }
                if (root instanceof IOException i) {
                    throw new IOException("the N-Quads file has a problem: " + i.getMessage(), i);
                }
                if (root instanceof RuntimeException r) {
                    throw r;
                }
                throw new IOException(root.getMessage(), root);
            }
            return total;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("load interrupted", e);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * Makes the staged terms distinct (one sort, by id then hash), finds every term whose id is not simply its computed one, and gives
     * each its id. Returns the remap: empty when nothing collided, which is the case for all but astronomically unlucky data.
     */
    private Map<Key, Long> resolveCollisions(Connection m, String st, String stu, String stm) throws SQLException {
        long t = System.nanoTime();
        try (Statement s = m.createStatement()) {
            s.execute("CREATE UNLOGGED TABLE " + stu + " AS SELECT DISTINCT ON (term_id, term_hash) term_id, kind, lexical, datatype_id, dt_check, lang, term_hash"
                    + " FROM " + st + " ORDER BY term_id, term_hash");
            s.execute("DROP TABLE " + st);
        }
        trace("distinct terms", t);
        t = System.nanoTime();
        TreeMap<Long, List<byte[]>> groups = new TreeMap<>();
        try (Statement s = m.createStatement(); ResultSet rs = s.executeQuery(
                "SELECT term_id, term_hash FROM (SELECT term_id, term_hash, count(*) OVER (PARTITION BY term_id) n FROM " + stu + ") x WHERE n > 1"
                        + " UNION SELECT u.term_id, u.term_hash FROM " + stu + " u JOIN rdf_terms t ON t.term_id = u.term_id WHERE t.term_hash <> u.term_hash"
                        + " UNION SELECT u.term_id, u.term_hash FROM " + stu + " u JOIN rdf_terms t ON t.term_hash = u.term_hash WHERE t.term_id <> u.term_id"
                        + " ORDER BY 1, 2")) {
            while (rs.next()) {
                groups.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(rs.getBytes(2));
            }
        }
        trace("collision scan", t);
        Map<Key, Long> remap = new HashMap<>();
        if (groups.isEmpty()) {
            return remap;
        }
        try (Statement s = m.createStatement()) {
            s.execute("CREATE UNLOGGED TABLE " + stm + " (term_id bigint, term_hash bytea, chk bigint, assigned bigint)");
        }
        try (PreparedStatement holder = m.prepareStatement("SELECT term_hash FROM rdf_terms WHERE term_id = ?");
                PreparedStatement byHash = m.prepareStatement("SELECT term_id FROM rdf_terms WHERE term_hash = ?");
                PreparedStatement seq = m.prepareStatement("SELECT nextval('rdf_term_collision_seq')");
                PreparedStatement put = m.prepareStatement("INSERT INTO " + stm + " VALUES (?, ?, ?, ?)")) {
            for (Map.Entry<Long, List<byte[]>> g : groups.entrySet()) {
                long id = g.getKey();
                holder.setLong(1, id);
                byte[] held = null;
                try (ResultSet rs = holder.executeQuery()) {
                    if (rs.next()) {
                        held = rs.getBytes(1);
                    }
                }
                boolean free = held == null;               // the computed id goes to the first newcomer, in hash order, when nobody holds it
                for (byte[] h : g.getValue()) {
                    Long assigned = null;
                    byHash.setBytes(1, h);
                    try (ResultSet rs = byHash.executeQuery()) {
                        if (rs.next()) {
                            assigned = rs.getLong(1);       // already in the dictionary: it keeps the id it has
                        }
                    }
                    if (assigned == null && free) {
                        assigned = id;
                        free = false;
                    }
                    if (assigned == null) {
                        try (ResultSet rs = seq.executeQuery()) {
                            rs.next();
                            assigned = rs.getLong(1);
                        }
                    }
                    long chk = ByteBuffer.wrap(h, 8, 8).getLong();
                    put.setLong(1, id);
                    put.setBytes(2, h);
                    put.setLong(3, chk);
                    put.setLong(4, assigned);
                    put.addBatch();
                    remap.put(new Key(id, chk), assigned);
                }
            }
            put.executeBatch();
        }
        return remap;
    }

    private static void trace(String what, long since) {
        if (System.getenv("SUCI_LOADER_TRACE") != null) {
            System.err.printf("loader: %s %.1fs%n", what, (System.nanoTime() - since) / 1e9);
        }
    }

    /** The dictionary's primary key, unique hash and datatype foreign key as {name, definition}, in the order they must be added back. */
    private static List<String[]> termConstraints(Connection c) throws SQLException {
        List<String[]> out = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT conname, pg_get_constraintdef(oid) FROM pg_constraint "
                + "WHERE conrelid = 'rdf_terms'::regclass AND contype IN ('p', 'u', 'f') ORDER BY CASE contype WHEN 'p' THEN 1 WHEN 'u' THEN 2 ELSE 3 END")) {
            while (rs.next()) {
                out.add(new String[] {rs.getString(1), rs.getString(2)});
            }
        }
        return out;
    }

    private static void dropTermConstraints(Connection c, List<String[]> constraints) throws SQLException {
        try (Statement s = c.createStatement()) {
            for (String[] k : constraints.reversed()) {
                s.execute("ALTER TABLE rdf_terms DROP CONSTRAINT " + k[0]);
            }
        }
    }

    private static void addTermConstraints(Connection c, List<String[]> constraints) throws SQLException {
        try (Statement s = c.createStatement()) {
            for (String[] k : constraints) {
                s.execute("ALTER TABLE rdf_terms ADD CONSTRAINT " + k[0] + " " + k[1]);
            }
        }
    }

    private static String termInsert(boolean remapped, String stu, String stm, boolean fresh) {
        String cols = "INSERT INTO rdf_terms (term_id, kind, lexical, datatype_id, lang, term_hash) ";
        // an empty dictionary without its constraints: the staged terms are distinct and their ids unique, so no conflict is possible
        String tail = fresh ? "" : " ORDER BY 1 ON CONFLICT DO NOTHING";
        if (!remapped) {
            return cols + "SELECT term_id, kind, lexical, datatype_id, lang, term_hash FROM " + stu + (fresh ? "" : " ORDER BY term_id ON CONFLICT DO NOTHING");
        }
        return cols + "SELECT COALESCE(m.assigned, u.term_id), u.kind, u.lexical, CASE WHEN u.datatype_id IS NULL THEN NULL ELSE COALESCE("
                + "(SELECT d.assigned FROM " + stm + " d WHERE d.term_id = u.datatype_id AND d.chk = u.dt_check), u.datatype_id) END, u.lang, u.term_hash"
                + " FROM " + stu + " u LEFT JOIN " + stm + " m ON m.term_id = u.term_id AND m.term_hash = u.term_hash" + tail;
    }

    /** Graph IRI to graph_id, creating the rows as the workers meet them (each committed at once, so every worker's COPY can name them). */
    /** {@code urn:kg:<slug>/<card id>}: a graph the database places as that Edition's slice. */
    static final java.util.regex.Pattern EDITION_SLICE = java.util.regex.Pattern.compile(
            "urn:kg:[^/]+/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private final class Graphs implements ToLongFunction<String>, AutoCloseable {
        private final ConcurrentHashMap<String, Long> ids = new ConcurrentHashMap<>();
        private Connection conn;

        @Override
        public synchronized long applyAsLong(String iri) {
            Long known = ids.get(iri);
            if (known != null) {
                return known;
            }
            if (iri.startsWith(com.ash.suci.graph.pg.write.PgTransactionalWriter.RESERVED_PREFIX)) {
                throw new IllegalArgumentException("graph IRIs that start with " + com.ash.suci.graph.pg.write.PgTransactionalWriter.RESERVED_PREFIX
                        + " are reserved");
            }
            if (EDITION_SLICE.matcher(iri).matches()) {
                // the database would make it that Edition's slice; only the Dock writes an Edition's slices, from the Edition itself
                throw new IllegalArgumentException("the graph " + iri + " is an Edition's slice; the bulk loader writes reference data only");
            }
            try {
                if (conn == null) {
                    conn = ds.getConnection();
                    conn.setAutoCommit(true);
                }
                try (PreparedStatement ps = conn.prepareStatement("INSERT INTO rdf_graphs (iri, tier, ltree_path) VALUES (?, ?, ?::ltree) "
                        + "ON CONFLICT (iri) DO UPDATE SET iri = EXCLUDED.iri RETURNING graph_id, dropped_at IS NOT NULL, tier")) {
                    ps.setString(1, iri);
                    ps.setString(2, opt.tier());
                    ps.setString(3, opt.ltreePath());
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        if (rs.getBoolean(2)) {
                            throw new IllegalArgumentException("the graph " + iri + " was dropped; it cannot be loaded into");
                        }
                        if (!opt.tier().equals(rs.getString(3))) {          // an Edition graph above all: it is written once, by the Dock
                            throw new IllegalArgumentException("the graph " + iri + " is a " + rs.getString(3) + " graph; this load writes "
                                    + opt.tier() + " graphs");
                        }
                        ids.put(iri, rs.getLong(1));
                        return rs.getLong(1);
                    }
                }
            } catch (SQLException e) {
                throw new java.io.UncheckedIOException(new IOException(e.getMessage(), e));
            }
        }

        int count() {
            return ids.size();
        }

        @Override
        public synchronized void close() {
            if (conn != null) {
                try {
                    conn.close();
                } catch (SQLException ignored) {
                    // closing a connection that is finished with
                }
            }
        }
    }
}
