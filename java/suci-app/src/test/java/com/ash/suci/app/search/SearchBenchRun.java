// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.eval.bench.Guard;
import com.ash.suci.eval.bench.Stats;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgChunks;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgVectors;
import com.ash.suci.persistence.SchemaFile;
import com.ash.suci.query.Fuser;
import com.ash.suci.query.lexical.Analyzer;
import com.ash.suci.query.lexical.Bm25;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zaxxer.hikari.HikariDataSource;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.postgresql.copy.CopyManager;

/**
 * suci-eval bench, search at scale (Sprint 11, contract section 9). It lives here, beside {@link KeywordSearch}, because suci-app depends on
 * suci-eval and the search code is package-private: every timed query runs the real {@link LexStats#of}, {@link KeywordSearch#rank},
 * {@link KeywordSearch#nearest}, {@link Fuser#fuse} and {@link KeywordSearch#confirm} over JDBC, as {@link LibrarySearch} does (the Card
 * lookup, the concept lane and the audit line are left out). Its name keeps it out of surefire's patterns; {@code bin/bench.sh --search} runs it.
 *
 * <p>Corpus: 100k Editions (80k documents, 20% superseded) in 100 Wings x 10 Stacks, written by SQL as the S10 bench does; then passages by
 * COPY into catalog_chunks, chunk_index and chunk_vectors, staged (1M, 3M, 10M passages in catalog_chunks). Text is seeded Zipfian
 * pseudo-words of EN, FR and DE shape, analysed by the real {@link Analyzer}; 2,000 topic clusters correlated with Wing; vectors are synthetic
 * unit vectors around the clusters' centroids, perturbed and mixed. One Edition in ten has its passages sealed (AES-GCM, {@link Envelope}).
 */
class SearchBenchRun {

    static final int EDITIONS = 100_000, VOLUMES = 80_000, WINGS = 100, STACKS = 10, CLUSTERS = 2_000, PER_WING = CLUSTERS / WINGS, DIM = 384;
    static final int VOCAB = 20_000, TOPIC = 40, LIMIT = 10, PER_EDITION = 3;
    static final String MODEL = "multilingual-e5-small", KEY_ID = "bench-key";
    static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    static final List<String> CLASSES = List.of("0.1%", "10%", "90%", "whole", "deny-heavy", "agent");
    static final List<String> MODES = List.of("words", "meaning", "fused");

    private Map<String, String> a = Map.of();
    private final String dbName = "suci_search_bench";
    private String url;
    private HikariDataSource ds;
    private final Map<String, Object> res = new LinkedHashMap<>();
    private final long started = System.nanoTime();
    private final byte[] key = new byte[Envelope.KEY_BYTES];
    private final String[][] vocab = new String[3][];
    private final int[][] topic = new int[CLUSTERS][TOPIC];
    private final float[][] centroid = new float[CLUSTERS][DIM];
    private double[] zipf;
    private UUID[] cardId;
    private long[] cardNo;
    private UUID[] volumeNode;
    private UUID library;
    private final Map<String, Map<String, LongAdder>> df = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> passages = new ConcurrentHashMap<>(), lengths = new ConcurrentHashMap<>();
    private Instant asOf;
    private PgVectors.Model model;

    @Test
    void run() throws Exception {
        String args = System.getProperty("suci.bench.args");
        assumeTrue(args != null && args.contains("--search"), "not asked for: pass -Dsuci.bench.args=\"--search ...\"");
        Map<String, String> m = new HashMap<>();
        String[] v = args.trim().split("\\s+");
        for (int i = 0; i < v.length; i++) {
            if (v[i].equals("--search")) {
                continue;
            }
            m.put(v[i].substring(2), v[++i]);
        }
        a = m;
        go();
    }

    private String opt(String k, String d) {
        return a.getOrDefault(k, d);
    }

    private int num(String k, int d) {
        return Integer.parseInt(opt(k, String.valueOf(d)));
    }

    private double minutes() {
        return (System.nanoTime() - started) / 6e10;
    }

    private static void say(String s) {
        System.err.println("search-bench " + Instant.now() + " " + s);
    }

    // ----------------------------------------------------------------------------------------------------------------------------- driver

    private void go() throws Exception {
        Path scratch = Path.of(opt("scratch", System.getProperty("user.home") + "/suci-bench-scratch/s11-bench"));
        Path out = Path.of(opt("out", scratch.resolve("search-bench.json").toString()));
        long free = Guard.freeBytes(scratch) >> 30;
        if (free < num("start-free-gb", 80)) {
            throw new IllegalStateException("only " + free + " GB free: the bench starts at " + num("start-free-gb", 80) + " GB or more");
        }
        res.put("startedAt", Instant.now().toString());
        res.put("freeGbAtStart", free);
        Guard guard = new Guard(scratch, num("min-free-gb", 40), this::drop);
        try {
            setup();
            int[] stages = Arrays.stream(opt("stages", "1000000,3000000,10000000").split(",")).mapToInt(Integer::parseInt).toArray();
            double budget = num("minutes", 130);
            List<Map<String, Object>> done = new ArrayList<>();
            res.put("stages", done);
            int have = 0;
            double lastMinutes = 0;
            for (int target : stages) {
                double estimate = done.isEmpty() ? 0 : lastMinutes * (double) (target - have) / Math.max(1, have) * 1.15;
                if (!done.isEmpty() && minutes() + estimate > budget) {
                    res.put("stoppedBefore", target + " passages: about " + Math.round(estimate) + " more minutes would pass the " + budget + "-minute budget");
                    say("stopping before " + target + " (estimate " + Math.round(estimate) + " min)");
                    break;
                }
                double t0 = minutes();
                Map<String, Object> st = new LinkedHashMap<>();
                st.put("passages", target);
                done.add(st);
                load(have / EDITIONS, target / EDITIONS, st, have == 0);
                have = target;
                index(st);
                measure(st);
                lastMinutes = minutes() - t0;
                st.put("stageMinutes", Math.round(lastMinutes * 10) / 10.0);
                st.put("freeGbAfter", Guard.freeBytes(scratch) >> 30);
                Files.createDirectories(out.getParent());
                JSON.writeValue(out.toFile(), res);
            }
            res.put("finishedAt", Instant.now().toString());
            JSON.writeValue(out.toFile(), res);
        } finally {
            guard.close();
            if (!a.containsKey("keep")) {
                drop();
            }
        }
    }

    private synchronized void drop() {
        if (ds != null) {
            ds.close();
        }
        try (Connection c = DriverManager.getConnection(opt("db-url", "jdbc:postgresql://localhost:15499/postgres"), opt("db-user", "postgres"), opt("db-password", "t"));
                Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + dbName + " WITH (FORCE)");
        } catch (Exception e) {
            System.err.println("search-bench: could not drop " + dbName + ": " + e);
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------ setup

    private void setup() throws Exception {
        String admin = opt("db-url", "jdbc:postgresql://localhost:15499/postgres");
        try (Connection c = DriverManager.getConnection(admin, opt("db-user", "postgres"), opt("db-password", "t")); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + dbName + " WITH (FORCE)");
            st.execute("CREATE DATABASE " + dbName);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + dbName + "$1");
        try (Connection k = DriverManager.getConnection(url, opt("db-user", "postgres"), opt("db-password", "t"))) {
            SchemaFile.build(k);
        }
        ds = Database.open(new SuciConfig.Database(url, opt("db-user", "postgres"), opt("db-password", "t"), 40), "bench");
        long t0 = System.nanoTime();
        PgDirectory dir = new PgDirectory(ds);
        library = dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank").id();
        for (int w = 0; w < WINGS; w++) {
            dir.add(wing(w), NodeType.WING, "W" + w);
            for (int s = 0; s < STACKS; s++) {
                dir.add(stack(w, s), NodeType.STACK, "S" + s);
            }
        }
        volumeNode = new UUID[VOLUMES];
        try (Connection k = ds.getConnection(); Statement st = k.createStatement()) {
            st.execute("SET search_path = suci");
            st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'bench', '\\x00', '\\x00', 'LOCAL')");
            st.execute("CREATE TABLE bench_volumes (idx INT PRIMARY KEY, node_id UUID NOT NULL)");
        }
        ExecutorService pool = Executors.newFixedThreadPool(16);
        List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < 16; t++) {
            int from = t;
            fs.add(pool.submit(() -> {
                for (int v = from; v < VOLUMES; v += 16) {
                    int w = v % WINGS, s = (v / WINGS) % STACKS, n = v / (WINGS * STACKS);
                    volumeNode[v] = dir.add(CallNumber.parse("cn=V" + n + "," + stack(w, s)), NodeType.VOLUME, "V" + n).id();
                }
                return null;
            }));
        }
        for (Future<?> f : fs) {
            f.get();
        }
        pool.shutdown();
        try (Connection k = ds.getConnection(); PreparedStatement ps = k.prepareStatement("INSERT INTO bench_volumes (idx, node_id) VALUES (?, ?)")) {
            for (int v = 0; v < VOLUMES; v++) {
                ps.setInt(1, v);
                ps.setObject(2, volumeNode[v]);
                ps.addBatch();
            }
            ps.executeBatch();
        }
        long dirMs = (System.nanoTime() - t0) / 1_000_000;
        t0 = System.nanoTime();
        say("cards");
        try (Connection k = ds.getConnection(); Statement st = k.createStatement()) {
            // as the S10 bench: card i is version i / VOLUMES + 1 of document i % VOLUMES, so documents 0..19,999 have a second version (20% superseded)
            st.executeUpdate("INSERT INTO catalog_cards (card_id, volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, signed_manifest, protection, "
                    + "lake_format, lake_snapshot_ref, edition_graph_uri) SELECT md5('bench-card-' || i)::uuid, bv.node_id, (i / " + VOLUMES + ") + 1, 'bench:' || i, "
                    + "repeat('a', 64), '\\x00'::bytea, 'sk-test', '{}', 'NONE', 'delta', 's', 'urn:dn:bench:' || i FROM generate_series(0, " + (EDITIONS - 1) + ") i "
                    + "JOIN bench_volumes bv ON bv.idx = i % " + VOLUMES + " ORDER BY i");
            st.execute("ANALYZE");                                   // the publication trigger refreshes each document's search copy
            for (int lo = 1; lo <= EDITIONS; lo += 5_000) {
                st.executeUpdate("INSERT INTO edition_events (card_id, kind, actor) SELECT card_id, 'PUBLISHED', 'bench' FROM catalog_cards WHERE card_no BETWEEN "
                        + lo + " AND " + (lo + 4_999) + " ORDER BY card_no");
            }
            st.execute("INSERT INTO principals (principal_id, kind, display_name) VALUES ('bench', 'SERVICE', 'bench')");
            // passages get chunk ids the bench chooses (card * 100 + ordinal + 1), so a stage can add passages to every Edition
            st.execute("ALTER TABLE catalog_chunks ALTER COLUMN chunk_id SET GENERATED BY DEFAULT");
            st.execute("DROP INDEX chunk_index_volume, chunk_index_lex, chunk_index_e5_small");
        }
        cardId = new UUID[EDITIONS];
        cardNo = new long[EDITIONS];
        try (Connection k = ds.getConnection(); Statement st = k.createStatement();
                ResultSet rs = st.executeQuery("SELECT substr(edition_dn, 7)::int, card_id, card_no FROM catalog_cards")) {
            while (rs.next()) {
                cardId[rs.getInt(1)] = rs.getObject(2, UUID.class);
                cardNo[rs.getInt(1)] = rs.getLong(3);
            }
        }
        try (Connection k = ds.getConnection(); Statement st = k.createStatement();
                ResultSet rs = st.executeQuery("SELECT count(*) FILTER (WHERE cc.version_num = 2), count(*) FROM bench_volumes bv "
                        + "JOIN catalog_cards cc ON cc.card_id = reader_edition(bv.node_id, now(), now())")) {
            rs.next();
            if (rs.getInt(1) != EDITIONS - VOLUMES || rs.getInt(2) != VOLUMES) {
                throw new IllegalStateException("readers see " + rs.getInt(2) + " documents, " + rs.getInt(1) + " at version 2");
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("editions", EDITIONS);
        m.put("documents", VOLUMES);
        m.put("superseded", EDITIONS - VOLUMES);
        m.put("wings", WINGS);
        m.put("stacks", WINGS * STACKS);
        m.put("directoryMs", dirMs);
        m.put("cardsMs", (System.nanoTime() - t0) / 1_000_000);
        res.put("setup", m);
        corpus();
    }

    static CallNumber wing(int w) {
        return CallNumber.parse("ou=W" + w + ",o=Bank");
    }

    static CallNumber stack(int w, int s) {
        return CallNumber.parse("ou=S" + s + ",ou=W" + w + ",o=Bank");
    }

    // ----------------------------------------------------------------------------------------------------------------------------- corpus

    private static final String[][] SYLLABLES = {
            {"ba", "ca", "de", "fi", "go", "ha", "ke", "la", "mo", "ne", "pi", "ro", "sa", "te", "ve", "wi", "bro", "cla", "sto", "tra", "pre", "con", "der", "mar", "ket"},
            {"ba", "ce", "di", "fo", "ga", "lé", "ma", "né", "po", "ré", "sa", "té", "vi", "jou", "rai", "eau", "cha", "pré", "con", "tre", "mon", "gne", "lai", "oir", "ain"},
            {"ba", "de", "fi", "ga", "ha", "ke", "la", "me", "no", "pe", "ri", "sa", "te", "vo", "zu", "sch", "ste", "ber", "mün", "kä", "hö", "rei", "ung", "lich", "wer"}};
    private static final String[][] ENDINGS = {{"", "", "s", "ing", "ed", "tion", "ment", "er", "ly", "ness"},
            {"", "", "s", "er", "é", "ent", "ion", "ement", "eux", "ité"}, {"", "", "en", "e", "ung", "heit", "lich", "er", "keit", "ten"}};
    static final String[] LANGS = {"en", "fr", "de"};

    private void corpus() {
        SplittableRandom r = new SplittableRandom(20261221);
        r.nextBytes(key);
        for (int l = 0; l < 3; l++) {
            Set<String> words = new LinkedHashSet<>();
            while (words.size() < VOCAB) {
                StringBuilder b = new StringBuilder();
                int n = 2 + r.nextInt(3);
                for (int i = 0; i < n; i++) {
                    b.append(SYLLABLES[l][r.nextInt(SYLLABLES[l].length)]);
                }
                words.add(b.append(ENDINGS[l][r.nextInt(ENDINGS[l].length)]).toString());
            }
            vocab[l] = words.toArray(String[]::new);
        }
        zipf = new double[VOCAB];
        double sum = 0;
        for (int i = 0; i < VOCAB; i++) {
            zipf[i] = sum += 1.0 / (i + 1);
        }
        for (int i = 0; i < VOCAB; i++) {
            zipf[i] /= sum;
        }
        for (int c = 0; c < CLUSTERS; c++) {
            for (int j = 0; j < TOPIC; j++) {
                topic[c][j] = 300 + r.nextInt(VOCAB - 300);
            }
            double norm = 0;
            for (int d = 0; d < DIM; d++) {
                centroid[c][d] = (float) gauss(r);
                norm += centroid[c][d] * centroid[c][d];
            }
            for (int d = 0; d < DIM; d++) {
                centroid[c][d] /= (float) Math.sqrt(norm);
            }
        }
    }

    private static double gauss(SplittableRandom r) {
        return Math.sqrt(-2 * Math.log(1 - r.nextDouble())) * Math.cos(2 * Math.PI * r.nextDouble());
    }

    static int lang(int card) {
        int h = Math.floorMod(card * 0x9E3779B1, 4);
        return h < 2 ? 0 : h - 1;
    }

    static boolean sealed(int card) {
        return Math.floorMod(card * 7919, 10) == 3;
    }

    static int home(int card) {
        return (card % VOLUMES % WINGS) * PER_WING + Math.floorMod(card * 31 + 7, PER_WING);
    }

    private int zipfWord(SplittableRandom r) {
        int i = Arrays.binarySearch(zipf, r.nextDouble());
        return Math.min(VOCAB - 1, i < 0 ? -i - 1 : i);
    }

    /** A unit vector near cluster {@code c}, sometimes mixed with another cluster, as fp16-sized text. */
    private void vector(SplittableRandom r, int c, StringBuilder out) {
        float[] v = new float[DIM];
        int other = r.nextInt(5) == 0 ? r.nextInt(CLUSTERS) : -1;
        double norm = 0;
        for (int d = 0; d < DIM; d++) {
            double x = centroid[c][d] + 0.045 * gauss(r);
            if (other >= 0) {
                x = 0.75 * x + 0.3 * centroid[other][d];
            }
            v[d] = (float) x;
            norm += x * x;
        }
        double n = Math.sqrt(norm);
        out.append('[');
        for (int d = 0; d < DIM; d++) {
            if (d > 0) {
                out.append(',');
            }
            int q = (int) Math.round(v[d] / n * 10000);
            if (q < 0) {
                out.append('-');
                q = -q;
            }
            out.append(q / 10000).append('.');
            String f = Integer.toString(q % 10000);
            out.append("0000", 0, 4 - f.length()).append(f);
        }
        out.append(']');
    }

    String queryVector(SplittableRandom r, int c) {
        StringBuilder b = new StringBuilder();
        vector(r, c, b);
        return b.toString();
    }

    // ------------------------------------------------------------------------------------------------------------------------------- load

    private void load(int fromOrdinal, int toOrdinal, Map<String, Object> st, boolean count) throws Exception {
        say("load ordinals " + fromOrdinal + ".." + toOrdinal);
        long t0 = System.nanoTime();
        int threads = num("load-threads", 14);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicInteger next = new AtomicInteger();
        List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            fs.add(pool.submit(() -> {
                try (Connection c = ds.getConnection()) {
                    c.setAutoCommit(true);
                    CopyManager cm = c.unwrap(PGConnection.class).getCopyAPI();
                    MessageDigest sha = MessageDigest.getInstance("SHA-256");
                    StringBuilder chunks = new StringBuilder(), index = new StringBuilder(), vectors = new StringBuilder(), vec = new StringBuilder();
                    int rows = 0;
                    for (int card; (card = next.getAndIncrement()) < EDITIONS;) {
                        boolean now = card >= EDITIONS - VOLUMES;              // cards 0..19,999 are superseded
                        int l = lang(card), home = home(card), wing = card % VOLUMES % WINGS;
                        for (int o = fromOrdinal; o < toOrdinal; o++) {
                            long id = card * 100L + o + 1;
                            SplittableRandom r = new SplittableRandom(id * 0x9E3779B97F4A7C15L);
                            int x = r.nextInt(10), cluster = x < 7 ? home : x < 9 ? wing * PER_WING + r.nextInt(PER_WING) : r.nextInt(CLUSTERS);
                            int n = 80 + r.nextInt(80);
                            StringBuilder text = new StringBuilder(n * 9);
                            for (int i = 0; i < n; i++) {
                                int w = r.nextInt(4) == 0 ? topic[cluster][r.nextInt(TOPIC)] : zipfWord(r);
                                text.append(vocab[l][w]).append(i % 15 == 14 ? ". " : " ");
                            }
                            String content = text.toString().strip();
                            List<String> terms = Analyzer.of(LANGS[l]).terms(content);
                            String lex = lex(terms);
                            if (count) {
                                df.computeIfAbsent(LANGS[l], k -> new ConcurrentHashMap<>());
                                Map<String, LongAdder> m = df.get(LANGS[l]);
                                new HashSet<>(terms).forEach(term -> m.computeIfAbsent(term, k -> new LongAdder()).increment());
                                passages.computeIfAbsent(LANGS[l], k -> new LongAdder()).increment();
                                lengths.computeIfAbsent(LANGS[l], k -> new LongAdder()).add(terms.size());
                            }
                            byte[] plain = content.getBytes(StandardCharsets.UTF_8);
                            String hash = HexFormat.of().formatHex(sha.digest(plain));
                            chunks.append(id).append('\t').append(cardId[card]).append('\t').append(cardNo[card]).append('\t').append(o).append("\tTEXT\t")
                                    .append(LANGS[l]).append("\t\tchar=").append(o * 2000).append(',').append(o * 2000 + content.length()).append('\t').append(n)
                                    .append('\t').append(hash).append("\tbench\t");
                            if (sealed(card)) {
                                byte[] enc = Envelope.seal(key, plain, IndexStep.aad(cardId[card], o, KEY_ID));
                                chunks.append("\\N\t\\\\x").append(HexFormat.of().formatHex(enc));
                            } else {
                                chunks.append(content).append("\t\\N");
                            }
                            chunks.append('\t').append(lex).append('\t').append(terms.size()).append('\n');
                            vec.setLength(0);
                            vector(r, cluster, vec);
                            vectors.append(id).append('\t').append(MODEL).append('\t').append(vec).append('\n');
                            if (now) {
                                index.append(id).append('\t').append(library).append('\t').append(volumeNode[card % VOLUMES]).append('\t').append(cardNo[card])
                                        .append('\t').append(LANGS[l]).append('\t').append(lex).append('\t').append(terms.size()).append("\t\\N\t").append(MODEL)
                                        .append('\t').append(vec).append('\n');
                            }
                            if (++rows % 2_000 == 0) {
                                flush(cm, chunks, index, vectors);
                            }
                        }
                    }
                    flush(cm, chunks, index, vectors);
                }
                return null;
            }));
        }
        for (Future<?> f : fs) {
            f.get();
        }
        pool.shutdown();
        long ms = (System.nanoTime() - t0) / 1_000_000;
        st.put("loadMs", ms);
        st.put("loadPassagesPerSecond", Math.round((toOrdinal - fromOrdinal) * (double) EDITIONS * 1000 / ms));
        if (count) {
            stats();
        }
    }

    private static void flush(CopyManager cm, StringBuilder chunks, StringBuilder index, StringBuilder vectors) throws Exception {
        if (chunks.isEmpty()) {
            return;
        }
        cm.copyIn("COPY catalog_chunks (chunk_id, card_id, card_no, ordinal, kind, lang, heading, span_ref, words, chunk_sha256, chunker_version, content, "
                + "content_enc, lex, lex_length) FROM STDIN", new StringReader(chunks.toString()));
        if (!index.isEmpty()) {
            cm.copyIn("COPY chunk_index (chunk_id, library_id, volume_node_id, card_no, lang, lex, lex_length, window_to, model_id, embedding) FROM STDIN",
                    new StringReader(index.toString()));
        }
        cm.copyIn("COPY chunk_vectors (chunk_id, model_id, embedding) FROM STDIN", new StringReader(vectors.toString()));
        chunks.setLength(0);
        index.setLength(0);
        vectors.setLength(0);
    }

    /** As PgChunks writes it: each term with its positions. */
    static String lex(List<String> terms) {
        Map<String, StringBuilder> at = new LinkedHashMap<>();
        for (int i = 0; i < terms.size(); i++) {
            StringBuilder b = at.computeIfAbsent(terms.get(i), t -> new StringBuilder());
            b.append(b.isEmpty() ? "" : ",").append(Math.min(i + 1, 16_383));
        }
        StringBuilder out = new StringBuilder();
        at.forEach((t, p) -> out.append(PgChunks.quoted(t)).append(':').append(p).append(' '));
        return out.toString();
    }

    /** Frozen statistics from the first stage's passages, put in use as an approved change would. */
    private void stats() throws Exception {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("INSERT INTO lex_stats_versions (stats_version, source, analyzer, sha256, created_by) VALUES ('bench-1', 'o=Bank', '" + Analyzer.VERSION
                        + "', repeat('a', 64), 'bench')");
            }
            for (String l : df.keySet()) {
                long all = passages.get(l).sum();
                double highest = Bm25.Statistics.weight(all, 0);
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO lex_stats_languages VALUES ('bench-1', ?, ?, ?, ?)")) {
                    ps.setString(1, l);
                    ps.setLong(2, all);
                    ps.setDouble(3, lengths.get(l).sum() / (double) all);
                    ps.setDouble(4, highest);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO lex_stats VALUES ('bench-1', ?, ?, ?)")) {
                    for (Map.Entry<String, LongAdder> e : df.get(l).entrySet()) {
                        ps.setString(1, l);
                        ps.setString(2, e.getKey());
                        ps.setDouble(3, Bm25.Statistics.weight(all, e.getValue().sum()));
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
            }
            try (Statement st = c.createStatement()) {
                st.execute("WITH x AS (INSERT INTO admin_changes (kind, payload, proposed_by, reason) VALUES ('search.stats.set', '{}', 'bench', 'bench') "
                        + "RETURNING change_id) INSERT INTO lex_stats_used (stats_version, change_id) SELECT 'bench-1', change_id FROM x");
            }
            c.commit();
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------ index

    private void index(Map<String, Object> st) throws Exception {
        Map<String, Object> m = new LinkedHashMap<>();
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            c.setAutoCommit(true);
            s.execute("SET maintenance_work_mem = '" + opt("maintenance-mem", "14GB") + "'");
            s.execute("SET max_parallel_maintenance_workers = 16");
            s.execute("DROP INDEX IF EXISTS chunk_index_volume, chunk_index_lex, chunk_index_e5_small");
            String[][] ddl = {{"btreeVolumeMs", "CREATE INDEX chunk_index_volume ON chunk_index (volume_node_id)"},
                    {"ginLexMs", "CREATE INDEX chunk_index_lex ON chunk_index USING GIN (lex)"},
                    {"hnswMs", "CREATE INDEX chunk_index_e5_small ON chunk_index USING hnsw (embedding halfvec_ip_ops) WITH (m = 16, ef_construction = 64) "
                            + "WHERE model_id = 'multilingual-e5-small'"},
                    {"vacuumAnalyzeMs", "VACUUM (ANALYZE) chunk_index, catalog_chunks, chunk_vectors, catalog_cards, library_nodes"}};
            for (String[] d : ddl) {
                say(d[0]);
                long t0 = System.nanoTime();
                s.execute(d[1]);
                m.put(d[0], (System.nanoTime() - t0) / 1_000_000);
            }
            try (ResultSet rs = s.executeQuery("SELECT (SELECT count(*) FROM chunk_index), pg_database_size(current_database()), "
                    + "(SELECT sum(pg_relation_size(relid)) FROM pg_partition_tree('chunk_index')), pg_total_relation_size('catalog_chunks'), "
                    + "pg_total_relation_size('chunk_vectors'), (SELECT sum(pg_relation_size(relid)) FROM pg_partition_tree('chunk_index_lex')), "
                    + "(SELECT sum(pg_relation_size(relid)) FROM pg_partition_tree('chunk_index_e5_small')), "
                    + "(SELECT sum(pg_relation_size(relid)) FROM pg_partition_tree('chunk_index_volume')), "
                    + "(SELECT sum(octet_length(coalesce(content, '')) + octet_length(coalesce(content_enc, ''::bytea))) FROM catalog_chunks)")) {
                rs.next();
                m.put("chunkIndexRows", rs.getLong(1));
                double g = 1L << 30;
                m.put("databaseGb", round(rs.getLong(2) / g));
                m.put("chunkIndexHeapGb", round(rs.getLong(3) / g));
                m.put("catalogChunksGb", round(rs.getLong(4) / g));
                m.put("chunkVectorsGb", round(rs.getLong(5) / g));
                m.put("ginGb", round(rs.getLong(6) / g));
                m.put("hnswGb", round(rs.getLong(7) / g));
                m.put("volumeBtreeGb", round(rs.getLong(8) / g));
                m.put("passageTextGb", round(rs.getLong(9) / g));
            }
        }
        st.put("index", m);
        asOf = Instant.now();
        model = Jdbc.tx(ds, PgVectors::model);
    }

    static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }

    // ---------------------------------------------------------------------------------------------------------------------------- queries

    record Query(String cls, SubtreeScope nodes, String text, String vector) {
    }

    private Query query(String cls, SplittableRandom r) {
        CallNumber bank = CallNumber.parse("o=Bank");
        List<CallNumber> allowed = new ArrayList<>(), denied = new ArrayList<>();
        int w = r.nextInt(WINGS);
        switch (cls) {
            case "0.1%" -> allowed.add(stack(w, r.nextInt(STACKS)));
            case "10%" -> {
                Set<Integer> ws = new TreeSet<>(List.of(w));
                while (ws.size() < 10) {
                    ws.add(r.nextInt(WINGS));
                }
                ws.forEach(x -> allowed.add(wing(x)));
            }
            case "90%" -> {
                allowed.add(bank);
                Set<Integer> ws = new TreeSet<>();
                while (ws.size() < 10) {
                    int x = r.nextInt(WINGS);
                    if (x != w) {
                        ws.add(x);
                    }
                }
                ws.forEach(x -> denied.add(wing(x)));
            }
            case "whole" -> allowed.add(bank);
            case "deny-heavy" -> {
                allowed.add(bank);
                Set<Integer> ss = new TreeSet<>();
                while (ss.size() < 150) {
                    ss.add(r.nextInt(WINGS * STACKS));
                }
                ss.forEach(x -> denied.add(stack(x / STACKS, x % STACKS)));
            }
            case "agent" -> {                                       // the S9 intersection of the agent's and its person's Cards: 5 Wings, 5 Stacks denied
                Set<Integer> ws = new TreeSet<>(List.of(w));
                while (ws.size() < 5) {
                    ws.add(r.nextInt(WINGS));
                }
                ws.forEach(x -> allowed.add(wing(x)));
                for (int x : ws) {
                    denied.add(stack(x, r.nextInt(STACKS)));
                }
            }
            default -> throw new IllegalArgumentException(cls);
        }
        int cluster = w * PER_WING + r.nextInt(PER_WING), l = r.nextInt(3);
        String text = vocab[l][topic[cluster][r.nextInt(TOPIC)]] + " " + vocab[l][topic[cluster][r.nextInt(TOPIC)]] + " " + vocab[l][100 + r.nextInt(2900)];
        return new Query(cls, new SubtreeScope(allowed, denied), text, queryVector(r, cluster));
    }

    static Map<String, Set<String>> terms(String query) {
        Map<String, Set<String>> terms = new HashMap<>();
        terms.put(Analyzer.OTHER, new TreeSet<>(Analyzer.of(Analyzer.OTHER).terms(query)));
        Analyzer.LANGUAGES.forEach(l -> terms.put(l, new TreeSet<>(Analyzer.of(l).terms(query))));
        return terms;
    }

    /** One timed search, as LibrarySearch.answer runs it. */
    record Outcome(double ms, double decryptMs, int sealedHits, int hits, boolean cut, boolean refused, String failed) {
    }

    private Outcome search(Query q, String mode, boolean past) {
        long t0 = System.nanoTime();
        Map<String, Set<String>> terms = terms(q.text());
        Map<String, Bm25.Statistics> stats = Jdbc.tx(ds, c -> LexStats.of(c, terms));
        KeywordSearch.Scope scope = new KeywordSearch.Scope(q.nodes(), past ? asOf : null, past ? asOf : null);
        if (past && Jdbc.tx(ds, c -> KeywordSearch.tooWideAsOf(c, scope))) {
            return new Outcome((System.nanoTime() - t0) / 1e6, 0, 0, 0, false, true, null);
        }
        KeywordSearch.Ranked words = !mode.equals("meaning") ? read(c -> KeywordSearch.rank(c, scope, terms, stats::get)) : new KeywordSearch.Ranked(List.of(), false);
        List<Long> near = !mode.equals("words") ? read(c -> KeywordSearch.nearest(c, scope, q.vector(), model.id())) : List.of();
        List<Fuser.Fused> ranked = Fuser.fuse(List.of(new Fuser.Ranking(2, words.hits().stream().map(Bm25.Hit::id).toList()), new Fuser.Ranking(2, near),
                new Fuser.Ranking(1, List.of())));
        long[] dec = new long[2];
        int hits = collect(ranked, scope, terms, dec);
        return new Outcome((System.nanoTime() - t0) / 1e6, dec[0] / 1e6, (int) dec[1], hits, words.cut(), false, null);
    }

    /** LibrarySearch.collect: confirms in pages of 200 until 10 are shown, three at most from one Edition; opens sealed passages. */
    private int collect(List<Fuser.Fused> ranked, KeywordSearch.Scope scope, Map<String, Set<String>> terms, long[] dec) {
        Map<UUID, Integer> of = new HashMap<>();
        int hits = 0;
        for (int from = 0; from < ranked.size(); from += 200) {
            List<Long> ids = ranked.subList(from, Math.min(ranked.size(), from + 200)).stream().map(Fuser.Fused::id).toList();
            Map<Long, KeywordSearch.Passage> seen = read(c -> KeywordSearch.confirm(c, scope, ids));
            for (long id : ids) {
                KeywordSearch.Passage k = seen.get(id);
                if (k == null || of.getOrDefault(k.cardId(), 0) >= PER_EDITION) {
                    continue;
                }
                String text = k.content();
                if (text == null) {
                    long t = System.nanoTime();
                    text = new String(Envelope.open(key, k.sealed(), IndexStep.aad(k.cardId(), k.ordinal(), KEY_ID)), StandardCharsets.UTF_8);
                    dec[0] += System.nanoTime() - t;
                    dec[1]++;
                }
                if (hits == LIMIT) {
                    return hits;
                }
                of.merge(k.cardId(), 1, Integer::sum);
                Set<String> want = terms.get(Analyzer.group(k.lang()));
                Analyzer.of(k.lang()).tokens(text).stream().filter(t -> want.contains(t.term())).findFirst();
                hits++;
            }
        }
        return hits;
    }

    private <T> T read(Jdbc.Work<T> work) {
        return Jdbc.tx(ds, c -> {
            try (Statement st = c.createStatement()) {
                st.execute("SET LOCAL statement_timeout = '10s'");
            }
            return work.run(c);
        });
    }

    // ---------------------------------------------------------------------------------------------------------------------------- measure

    private void measure(Map<String, Object> st) throws Exception {
        int clients = num("clients", 8), n = num("queries", 300), nPast = num("asof-queries", 60), nRecall = num("recall-queries", 30);
        ExecutorService pool = Executors.newFixedThreadPool(clients);
        SplittableRandom r = new SplittableRandom(st.get("passages").hashCode());
        // warm the caches: a pass over every class and mode, not counted
        say("warm-up");
        run(pool, r, "whole", "fused", false, 4 * clients);
        for (String cls : CLASSES) {
            run(pool, r, cls, "fused", false, 2 * clients);
        }
        Map<String, Object> routes = new LinkedHashMap<>();
        for (String cls : CLASSES) {
            Query q = query(cls, r);
            List<Object> args = new ArrayList<>();
            long inScope = Jdbc.tx(ds, c -> {
                StringBuilder sql = new StringBuilder("SELECT count(*) FROM (SELECT 1 FROM chunk_index i JOIN library_nodes n ON n.node_id = i.volume_node_id WHERE "
                        + "(i.window_to IS NULL OR i.window_to > now()) AND i.model_id = ? AND (");
                q.nodes().allowed().forEach(x -> args.add(x.ltree()));
                sql.append(String.join(" OR ", q.nodes().allowed().stream().map(x -> "n.ltree_path <@ ?::ltree").toList())).append(')');
                if (!q.nodes().denied().isEmpty()) {
                    q.nodes().denied().forEach(x -> args.add(x.ltree()));
                    sql.append(" AND NOT (").append(String.join(" OR ", q.nodes().denied().stream().map(x -> "n.ltree_path <@ ?::ltree").toList())).append(')');
                }
                sql.append(" LIMIT 20000000) x");
                try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
                    ps.setString(1, MODEL);
                    for (int i = 0; i < args.size(); i++) {
                        ps.setObject(i + 2, args.get(i));
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        return rs.getLong(1);
                    }
                }
            });
            routes.put(cls, Map.of("inScopePassages", inScope, "vectorRoute", inScope <= KeywordSearch.MOST_EXACT ? "exact" : "filtered HNSW (iterative relaxed_order)"));
        }
        st.put("routes", routes);
        Map<String, Object> now = new LinkedHashMap<>(), past = new LinkedHashMap<>(), decrypt = new LinkedHashMap<>();
        List<Double> allDecrypt = new ArrayList<>();
        for (boolean p : new boolean[] {false, true}) {
            for (String cls : CLASSES) {
                for (String mode : MODES) {
                        say((p ? "as-of " : "now ") + cls + " " + mode + " at " + Math.round(minutes()) + " min");
                    int want = p ? nPast : n;
                    List<Outcome> os = run(pool, r, cls, mode, p, Math.min(40, want));
                    // a slow cell (median over a second) stops at 40 searches, so the time goes to the larger stages
                    if (want > 40 && os.stream().mapToDouble(Outcome::ms).sorted().skip(20).findFirst().orElse(0) < 1_000) {
                        os.addAll(run(pool, r, cls, mode, p, want - 40));
                    }
                    Map<String, Object> m = new LinkedHashMap<>(Stats.of(os.stream().filter(o -> !o.refused() && o.failed() == null).map(Outcome::ms).toList()));
                    long failed = os.stream().filter(o -> o.failed() != null).count();
                    if (failed > 0) {
                        m.put("failed", failed);
                        m.put("failedExample", os.stream().filter(o -> o.failed() != null).findFirst().get().failed());
                    }
                    long refused = os.stream().filter(Outcome::refused).count();
                    if (refused > 0) {
                        m.put("refusedOver50kDocuments", refused);
                    }
                    m.put("meanHits", round(os.stream().mapToInt(Outcome::hits).average().orElse(0)));
                    if (!mode.equals("meaning")) {
                        m.put("wordsCut", os.stream().filter(Outcome::cut).count());
                    }
                    os.stream().filter(o -> o.sealedHits() > 0).forEach(o -> allDecrypt.add(o.decryptMs()));
                    ((Map<String, Object>) (p ? past : now).computeIfAbsent(cls, k -> new LinkedHashMap<>())).put(mode, m);
                    if (minutes() > num("minutes", 130) + 10) {
                        throw new IllegalStateException("past the time budget while measuring");
                    }
                }
            }
        }
        st.put("now", now);
        st.put("asOf", past);
        decrypt.put("perQueryWithSealedHits", Stats.of(allDecrypt));
        st.put("decryptSnippets", decrypt);
        say("recall");
        Map<String, Object> recall = new LinkedHashMap<>();
        for (String cls : CLASSES) {
            double sum = 0;
            for (int i = 0; i < nRecall; i++) {
                Query q = query(cls, r);
                KeywordSearch.Scope scope = new KeywordSearch.Scope(q.nodes(), null, null);
                List<Long> got = read(c -> KeywordSearch.nearest(c, scope, q.vector(), model.id()));
                // the reference: every in-scope passage's distance, over the narrow chunk_vectors table (chunk ids are card * 100 + ordinal + 1, and
                // the documents' current Editions are cards 20,000 to 99,999), so the whole-Library reference does not read chunk_index's wide rows
                List<Long> exact = Jdbc.tx(ds, c -> {
                    try (Statement s = c.createStatement()) {
                        s.execute("SET LOCAL statement_timeout = 0; SET LOCAL max_parallel_workers_per_gather = 12");
                    }
                    List<Object> args = new ArrayList<>();
                    StringBuilder sql = new StringBuilder("SELECT v.chunk_id FROM chunk_vectors v JOIN (SELECT bv.idx FROM bench_volumes bv JOIN library_nodes n "
                            + "ON n.node_id = bv.node_id WHERE (");
                    q.nodes().allowed().forEach(x -> args.add(x.ltree()));
                    sql.append(String.join(" OR ", q.nodes().allowed().stream().map(x -> "n.ltree_path <@ ?::ltree").toList())).append(')');
                    if (!q.nodes().denied().isEmpty()) {
                        q.nodes().denied().forEach(x -> args.add(x.ltree()));
                        sql.append(" AND NOT (").append(String.join(" OR ", q.nodes().denied().stream().map(x -> "n.ltree_path <@ ?::ltree").toList())).append(')');
                    }
                    sql.append(") s ON s.idx = ((v.chunk_id - 1) / 100) % ").append(VOLUMES).append(" WHERE (v.chunk_id - 1) / 100 >= ").append(EDITIONS - VOLUMES)
                            .append(" ORDER BY (v.embedding <#> ?::halfvec) + 0, v.chunk_id LIMIT 10");
                    try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
                        int p = 1;
                        for (Object x : args) {
                            ps.setObject(p++, x);
                        }
                        ps.setString(p, q.vector());
                        List<Long> out = new ArrayList<>();
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                out.add(rs.getLong(1));
                            }
                        }
                        return out;
                    }
                });
                Set<Long> top = new HashSet<>(exact.subList(0, Math.min(10, exact.size())));
                long found = got.subList(0, Math.min(10, got.size())).stream().filter(top::contains).count();
                sum += top.isEmpty() ? 1 : found / (double) top.size();
            }
            recall.put(cls, Math.round(sum / nRecall * 1000) / 1000.0);
        }
        st.put("recallAt10", recall);
        pool.shutdown();
    }

    private List<Outcome> run(ExecutorService pool, SplittableRandom r, String cls, String mode, boolean past, int n) throws Exception {
        List<Query> qs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            qs.add(query(cls, r));
        }
        List<Future<Outcome>> fs = new ArrayList<>();
        for (Query q : qs) {
            fs.add(pool.submit(() -> {
                long t0 = System.nanoTime();
                try {
                    return search(q, mode, past);
                } catch (RuntimeException e) {            // the 10 s statement timeout, as a reader would get it
                    return new Outcome((System.nanoTime() - t0) / 1e6, 0, 0, 0, false, false, String.valueOf(e.getMessage()));
                }
            }));
        }
        List<Outcome> out = new ArrayList<>();
        for (Future<Outcome> f : fs) {
            out.add(f.get());
        }
        return out;
    }
}
