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
 * suci-eval and the search code is package-private: every timed query runs the real {@link LexStats#of}, {@link WordsLane#rank} and
 * {@link MeaningLane#search} side by side on virtual threads, each padded to its step ({@link Pad}), as-of mapped once
 * ({@link KeywordSearch#editions}), then {@link Fuser#fuse} and {@link KeywordSearch#confirm} (a first page of {@link LibrarySearch#firstPage}),
 * over JDBC, as {@link LibrarySearch} does (the Card lookup, the concept lane and the audit line are left out). Each cell reports the routes
 * taken, each lane's unpadded time and the searches with a lane over the 500 ms budget. Its name keeps it out of surefire's patterns; {@code bin/bench.sh --search} runs it.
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
                if (a.containsKey("profile")) {
                    profile(st);
                }
                if (!a.containsKey("profile") || a.containsKey("measure")) {    // --profile N --measure 1: the split, then the sweep, on one load
                    measure(st);
                }
                if (a.containsKey("leakage")) {
                    Files.createDirectories(out.getParent());
                    JSON.writeValue(out.toFile(), res);                // what was measured is kept if the leakage run fails
                    leakage(st);
                }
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
                    StringBuilder chunks = new StringBuilder(), index = new StringBuilder(), vectors = new StringBuilder(), vec = new StringBuilder(), bits = new StringBuilder();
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
                                bits.append(volumeNode[card % VOLUMES]).append('\t').append(id).append('\t').append(MODEL).append('\t');
                                bits(vec, bits);
                                bits.append('\n');
                            }
                            rows++;
                        }
                        if (rows >= 2_000) {                                   // never split a document between two writes
                            flush(cm, chunks, index, vectors, bits);
                            rows = 0;
                        }
                    }
                    flush(cm, chunks, index, vectors, bits);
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

    /** binary_quantize of the vector as written: 1 for a component above zero. */
    static void bits(CharSequence vector, StringBuilder out) {
        int start = 1;
        for (int i = 1; i < vector.length(); i++) {
            char ch = vector.charAt(i);
            if (ch == ',' || ch == ']') {
                boolean zero = true;
                for (int k = start; k < i; k++) {
                    char d = vector.charAt(k);
                    if (d >= '1' && d <= '9') {
                        zero = false;
                        break;
                    }
                }
                out.append(vector.charAt(start) != '-' && !zero ? '1' : '0');
                start = i + 1;
            }
        }
    }

    /**
     * One table written by one loader at a time, so each write's documents land on pages of their own, their passages together as the publish path
     * writes them (one document, one transaction). Concurrent writers would share the pages the relation grows by and scatter a document's rows.
     */
    private static final Object CHUNKS_WRITER = new Object(), INDEX_WRITER = new Object(), BITS_WRITER = new Object();

    private static void flush(CopyManager cm, StringBuilder chunks, StringBuilder index, StringBuilder vectors, StringBuilder bits) throws Exception {
        if (chunks.isEmpty()) {
            return;
        }
        synchronized (CHUNKS_WRITER) {
            cm.copyIn("COPY catalog_chunks (chunk_id, card_id, card_no, ordinal, kind, lang, heading, span_ref, words, chunk_sha256, chunker_version, content, "
                    + "content_enc, lex, lex_length) FROM STDIN", new StringReader(chunks.toString()));
        }
        if (!index.isEmpty()) {
            synchronized (INDEX_WRITER) {
                cm.copyIn("COPY chunk_index (chunk_id, library_id, volume_node_id, card_no, lang, lex, lex_length, window_to, model_id, embedding) FROM STDIN",
                        new StringReader(index.toString()));
            }
        }
        cm.copyIn("COPY chunk_vectors (chunk_id, model_id, embedding) FROM STDIN", new StringReader(vectors.toString()));
        if (!bits.isEmpty()) {
            synchronized (BITS_WRITER) {
                cm.copyIn("COPY chunk_bits (volume_node_id, chunk_id, model_id, bits) FROM STDIN", new StringReader(bits.toString()));
            }
        }
        bits.setLength(0);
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
                    {"ginLexMs", "CREATE INDEX chunk_index_lex ON chunk_index USING GIN (lang_group, lex)"},
                    {"hnswMs", "CREATE INDEX chunk_index_e5_small ON chunk_index USING hnsw (embedding halfvec_ip_ops) WITH (m = 16, ef_construction = 128) "
                            + "WHERE model_id = 'multilingual-e5-small'"},
                    // as chunk_index_refresh keeps it: each document's passage count (the routes' input); the bits are copied with the passages
                    {"passagesPerDocumentMs", "UPDATE chunk_index_documents d SET passages = x.n FROM (SELECT volume_node_id, count(*)::int AS n FROM chunk_index "
                            + "GROUP BY volume_node_id) x WHERE d.volume_node_id = x.volume_node_id AND d.passages IS DISTINCT FROM x.n"},
                    {"vacuumAnalyzeMs", "VACUUM (ANALYZE) chunk_index, chunk_bits, chunk_index_documents, catalog_chunks, chunk_vectors, catalog_cards, library_nodes"}};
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
                    + "(SELECT sum(octet_length(coalesce(content, '')) + octet_length(coalesce(content_enc, ''::bytea))) FROM catalog_chunks), "
                    + "pg_total_relation_size('chunk_bits')")) {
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
                m.put("chunkBitsGb", round(rs.getLong(10) / g));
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
            case "0.1%", "asof-80-docs" -> allowed.add(stack(w, r.nextInt(STACKS)));
            case "asof-480-docs", "asof-2000-docs" -> {               // 6 or 25 Stacks of 80 documents, from random Wings
                Set<Integer> ss = new TreeSet<>();
                while (ss.size() < (cls.equals("asof-480-docs") ? 6 : 25)) {
                    ss.add(r.nextInt(WINGS * STACKS));
                }
                ss.forEach(x -> allowed.add(stack(x / STACKS, x % STACKS)));
            }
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

    /**
     * One timed search, as LibrarySearch.answer runs it: the lanes side by side on virtual threads, each on its own connection and padded to its
     * step ({@link Pad}); a lane whose statements take over {@link #BUDGET_MS} is counted late (a reader's search would leave it out). Then the
     * confirm, a first page of {@link LibrarySearch#firstPage} and pages of 200 after it.
     */
    record Outcome(double ms, double wordsMs, double meaningMs, double embedMs, String wordsRoute, String meaningRoute, int late, double decryptMs,
            int sealedHits, int hits, boolean cut, boolean refused, String failed) {
        static Outcome failed(double ms, String why) {
            return new Outcome(ms, -1, -1, -1, null, null, 0, 0, 0, 0, false, false, why);
        }
    }

    static final int BUDGET_MS = 500;

    /** A lane's answer, its route and how long its statements took (unpadded). */
    record Lane<T>(T value, String route, double ms, double padMs) {
        Lane(T value, String route, double ms) {
            this(value, route, ms, 0);
        }
    }

    private Outcome search(Query q, String mode, boolean past, boolean embed) throws Exception {
        long t0 = System.nanoTime();
        Map<String, Set<String>> terms = terms(q.text());
        Map<String, Bm25.Statistics> stats = Jdbc.tx(ds, c -> LexStats.of(c, terms));
        KeywordSearch.Scope asked = new KeywordSearch.Scope(q.nodes(), past ? asOf : null, past ? asOf : null);
        if (past && Jdbc.tx(ds, c -> KeywordSearch.tooWideAsOf(c, asked))) {
            return new Outcome((System.nanoTime() - t0) / 1e6, -1, -1, -1, null, null, 0, 0, 0, 0, false, true, null);
        }
        // as LibrarySearch: the past mapped to Editions once; now, the scope planned once (cover and passages) for both lanes' routes
        long plan0 = System.nanoTime();
        KeywordSearch.Scope scope = past ? asked.withEditions(read(c -> KeywordSearch.editions(c, asked)))
                : read(c -> KeywordSearch.planned(c, asked, LibrarySearch.MOST_COUNTED));
        double planMs = (System.nanoTime() - plan0) / 1e6;
        if (LibrarySearch.tooWide(scope)) {                         // as LibrarySearch: a carved scope over 2,000,000 passages is refused
            return new Outcome((System.nanoTime() - t0) / 1e6, -1, -1, -1, null, null, 0, 0, 0, 0, false, true, null);
        }
        int laneBudget = LibrarySearch.budget(scope, BUDGET_MS);
        boolean skipWords = LibrarySearch.wordsSkipped(scope);       // as LibrarySearch: over 400,000 passages, by meaning only
        java.util.concurrent.FutureTask<Lane<List<Long>>> meaning = null;
        double[] embedMs = {-1};
        long lanes0 = System.nanoTime();
        if (!mode.equals("words")) {
            meaning = new java.util.concurrent.FutureTask<>(() -> {
                if (embed) {                                       // the real worker's time; the corpus's own vector is searched with
                    long e = System.nanoTime();
                    vectors.of(q.text(), model);
                    embedMs[0] = (System.nanoTime() - e) / 1e6;
                }
                return lane(c -> {
                    MeaningLane.Near near = MeaningLane.search(c, scope, q.vector(), model.id());
                    return new Lane<>(near.ids(), near.route().label, 0);
                });
            });
            Thread.ofVirtual().start(meaning);
        }
        java.util.concurrent.FutureTask<Lane<KeywordSearch.Ranked>> words = null;
        if (!mode.equals("meaning") && !skipWords) {
            words = new java.util.concurrent.FutureTask<>(() -> lane(c -> {
                WordsLane.Route route = WordsLane.route(scope);
                return new Lane<>(WordsLane.rank(c, scope, terms, stats::get, route, KeywordSearch.MOST), route.name().toLowerCase(), 0);
            }));
            Thread.ofVirtual().start(words);
        }
        Lane<KeywordSearch.Ranked> w = words == null ? null : words.get();
        Lane<List<Long>> m = meaning == null ? null : meaning.get();
        int late = (w != null && w.ms() > laneBudget ? 1 : 0) + (m != null && m.ms() > laneBudget ? 1 : 0);
        List<Fuser.Fused> ranked = Fuser.fuse(List.of(new Fuser.Ranking(2, w == null ? List.of() : w.value().hits().stream().map(Bm25.Hit::id).toList()),
                new Fuser.Ranking(2, m == null ? List.of() : m.value()), new Fuser.Ranking(1, List.of())));
        long[] dec = new long[2];
        long confirm0 = System.nanoTime();
        int hits = collect(ranked, scope, terms, dec);
        if (profiling) {                                            // sequential searches only: the last one's split
            Map<String, Double> split = new LinkedHashMap<>();
            split.put("beforeLanesMs", (lanes0 - t0) / 1e6);
            split.put("coverAndCountMs", planMs);
            split.put("lanesWallMs", (confirm0 - lanes0) / 1e6);
            split.put("wordsLaneMs", w == null ? -1 : w.ms());
            split.put("wordsPadMs", w == null ? -1 : w.padMs());
            split.put("meaningLaneMs", m == null ? -1 : m.ms());
            split.put("meaningPadMs", m == null ? -1 : m.padMs());
            split.put("confirmMs", (System.nanoTime() - confirm0) / 1e6);
            lastSplit = split;
        }
        return new Outcome((System.nanoTime() - t0) / 1e6, w == null ? -1 : w.ms(), m == null ? -1 : m.ms(), embedMs[0], w == null ? (skipWords && !mode.equals("meaning") ? "skipped" : null) : w.route(),
                m == null ? null : m.route(), late, dec[0] / 1e6, (int) dec[1], hits, w != null && w.value().cut(), false, null);
    }

    /** One lane's statements in one transaction, timed, then padded to the step as LibrarySearch pads them. */
    private <T> Lane<T> lane(Jdbc.Work<Lane<T>> work) {
        long[] t0 = new long[1];
        Lane<T> out = Jdbc.tx(ds, c -> {
            try (Statement st = c.createStatement()) {
                st.execute("SET LOCAL statement_timeout = '" + (profiling ? "60s" : "10s") + "'");   // a profile waits for the slowest plan
            }
            t0[0] = System.nanoTime();
            return work.run(c);
        });
        double ms = (System.nanoTime() - t0[0]) / 1e6;
        long p = System.nanoTime();
        Pad.to(t0[0]);
        return new Lane<>(out.value(), out.route(), ms, (System.nanoTime() - p) / 1e6);
    }

    /** LibrarySearch.collect: confirms a first page, then pages of 200, until 10 are shown, three at most from one Edition; opens sealed passages. */
    private int collect(List<Fuser.Fused> ranked, KeywordSearch.Scope scope, Map<String, Set<String>> terms, long[] dec) {
        Map<UUID, Integer> of = new HashMap<>();
        int hits = 0;
        for (int from = 0, page = LibrarySearch.firstPage(LIMIT); from < ranked.size(); from += page, page = LibrarySearch.PAGE) {
            List<Long> ids = ranked.subList(from, Math.min(ranked.size(), from + page)).stream().map(Fuser.Fused::id).toList();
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

    // ---------------------------------------------------------------------------------------------------------------------------- leakage

    /** One probe of the 1M leakage run: a route as a search runs it, for one reader, in one world. */
    @FunctionalInterface
    interface Probed {
        List<Long> run(Connection c) throws Exception;
    }

    record LeakProbe(String name, Probed probe) {
    }

    /**
     * Leakage v5 at 1M (S11 search speed, R2 routes): the database is copied (row for row), the largest plants go into the copy, and every
     * route a carved reader can reach (the cover, words "scope", meaning "exact") is timed in both worlds interleaved, {@code --leakage N} a
     * world. Plants: for the DENY-heavy and agent readers, 10,000 passages with the query's own vector and words in a document of a Stack they
     * are denied, and 10,000 more documents under that Stack; for a reader of a tenth of the Bank, 10,000 such passages in another Library in
     * the Bank's partition of {@code chunk_index}. The gate: the same, non-empty answers, and a median shift under max(0.5 ms, 2% of the
     * median); K-S D and its self-control (one world's alternate samples) are reported beside. The whole-Bank reader is not timed: the hidden
     * Library makes it carved in the second world, so its routes change, which is the stated R2 limit (it reveals that another Library
     * exists); its routes in each world are reported.
     */
    private void leakage(Map<String, Object> st) throws Exception {
        int n = num("leakage", 200), warm = 20, plants = 10_000;
        String user = opt("db-user", "postgres"), pw = opt("db-password", "t"), admin = opt("db-url", "jdbc:postgresql://localhost:15499/postgres");
        // both worlds are copies made alike (FILE_COPY), the plants then put in one: the original, longer in the cache and written otherwise, ran
        // 3% slower than a fresh copy at 1M with nothing hidden in between, which a 2% gate cannot tell from a leak
        String twin = dbName + "_planted", control = dbName + "_control";
        say("leakage: copying the database");
        long t0 = System.nanoTime();
        ds.close();
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement s = c.createStatement()) {
            for (String copy : List.of(twin, control)) {
                s.execute("DROP DATABASE IF EXISTS " + copy + " WITH (FORCE)");
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '" + dbName + "' AND pid <> pg_backend_pid()");
                s.execute("CREATE DATABASE " + copy + " TEMPLATE " + dbName + " STRATEGY FILE_COPY");
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        st.put("leakage", out);
        out.put("copyMs", (System.nanoTime() - t0) / 1_000_000);
        ds = Database.open(new SuciConfig.Database(admin.replaceFirst("/[^/?]*(\\?|$)", "/" + control + "$1"), user, pw, 40), "bench-control");
        HikariDataSource planted = Database.open(new SuciConfig.Database(admin.replaceFirst("/[^/?]*(\\?|$)", "/" + twin + "$1"), user, pw, 40), "bench-planted");
        try {
            // the agent's and the DENY-heavy reader's plants share a Stack both are denied, inside one of the agent's Wings, so neither sees
            // the other's; the whole-Library reader is measured first, against a hidden Library only, since it sees all of the Bank
            SplittableRandom r = new SplittableRandom(29);
            Query deny = query("deny-heavy", r), whole = query("whole", r), tenth = query("10%", r), agent;
            do {
                agent = query("agent", r);
            } while (agent.nodes().denied().stream().noneMatch(deny.nodes().denied()::contains));
            Query agentQ = agent;
            CallNumber shared = agent.nodes().denied().stream().filter(deny.nodes().denied()::contains).findFirst().orElseThrow();
            out.put("plantStack", shared.toString());
            long base = 1_000_000_000_000L;
            t0 = System.nanoTime();
            plant(planted, c -> plantLibrary(c, tenth, plants, base + 2L * plants, 300_000));
            out.put("plantLibraryMs", (System.nanoTime() - t0) / 1_000_000);
            Map<String, Object> wholeRoutes = new LinkedHashMap<>();
            for (int w = 0; w < 2; w++) {
                KeywordSearch.Scope p = Jdbc.tx(w == 0 ? ds : planted, c -> KeywordSearch.planned(c, new KeywordSearch.Scope(whole.nodes(), null, null), LibrarySearch.MOST_COUNTED));
                wholeRoutes.put("world " + w, WordsLane.route(p).name().toLowerCase() + " and " + MeaningLane.route(p).label);
            }
            out.put("wholeBankReaderRoutes (stated: another Library is revealed)", wholeRoutes);
            runProbes(out, probes(List.of(tenth)), ds, planted, n, warm);
            t0 = System.nanoTime();
            plant(planted, c -> {
                plantDenied(c, deny, shared, plants, base, 100_000, true);
                plantDenied(c, agentQ, shared, plants, base + plants, 200_000, false);
            });
            out.put("plantDeniedMs", (System.nanoTime() - t0) / 1_000_000);
            runProbes(out, probes(List.of(deny, agentQ)), ds, planted, n, warm);
        } finally {
            planted.close();
            ds.close();
            try (Connection c = DriverManager.getConnection(admin, user, pw); Statement s = c.createStatement()) {
                s.execute("DROP DATABASE IF EXISTS " + twin + " WITH (FORCE)");
                s.execute("DROP DATABASE IF EXISTS " + control + " WITH (FORCE)");
            }
            ds = Database.open(new SuciConfig.Database(url, user, pw, 40), "bench");
        }
    }

    @FunctionalInterface
    interface Planting {
        void run(Connection c) throws Exception;
    }

    /** Plants into the second world, then analyzes both alike. */
    private void plant(HikariDataSource planted, Planting planting) throws Exception {
        say("leakage: planting");
        try (Connection c = planted.getConnection()) {
            c.setAutoCommit(true);
            try (Statement s = c.createStatement()) {
                s.execute("SET search_path = suci, public");
            }
            planting.run(c);
        }
        for (HikariDataSource world : List.of(ds, planted)) {
            try (Connection c = world.getConnection(); Statement s = c.createStatement()) {
                c.setAutoCommit(true);
                s.execute("SET search_path = suci, public");
                s.execute("ANALYZE");
            }
        }
    }

    private List<LeakProbe> probes(List<Query> readers) {
        List<LeakProbe> probes = new ArrayList<>();
        for (Query q : readers) {
            String cls = q.cls();
            KeywordSearch.Scope asked = new KeywordSearch.Scope(q.nodes(), null, null);
            Map<String, Set<String>> terms = terms(q.text());
            Map<String, Bm25.Statistics> stats = Jdbc.tx(ds, c -> LexStats.of(c, terms));
            probes.add(new LeakProbe(cls + " cover", c -> {
                KeywordSearch.Scope p = KeywordSearch.planned(c, asked, LibrarySearch.MOST_COUNTED);
                return new ArrayList<>(List.of(p.passages(), (long) p.cover().keys()));
            }));
            probes.add(new LeakProbe(cls + " words scope", c -> {
                KeywordSearch.Scope p = KeywordSearch.planned(c, asked, LibrarySearch.MOST_COUNTED);
                if (WordsLane.route(p) != WordsLane.Route.SCOPE) {
                    throw new IllegalStateException(cls + " reached the index route");
                }
                return WordsLane.rank(c, p, terms, stats::get).hits().stream().map(Bm25.Hit::id).toList();
            }));
            probes.add(new LeakProbe(cls + " meaning exact", c -> {
                KeywordSearch.Scope p = KeywordSearch.planned(c, asked, LibrarySearch.MOST_COUNTED);
                if (MeaningLane.route(p) != MeaningLane.Route.EXACT) {
                    throw new IllegalStateException(cls + " reached the index route");
                }
                return MeaningLane.search(c, p, q.vector(), model.id()).ids();
            }));
        }
        return probes;
    }

    /** Each probe in both worlds, interleaved (one world then the other, the first alternating), and its verdict. */
    private void runProbes(Map<String, Object> out, List<LeakProbe> probes, HikariDataSource ds, HikariDataSource planted, int n, int warm) {
        List<HikariDataSource> worlds = List.of(ds, planted);
        for (LeakProbe p : probes) {
            say("leakage: " + p.name());
            double[][] times = new double[2][n];
            List<Long> first = timed(ds, p.probe(), new double[1]);
            List<String> differences = new ArrayList<>();
            int[] overTime = new int[2];
            sampling:
            for (int i = -warm; i < n; i++) {
                for (int k = 0; k < 2; k++) {
                    int w = (Math.floorMod(i, 2) + k) % 2;
                    double[] ms = new double[1];
                    List<Long> got;
                    try {
                        got = timed(worlds.get(w), p.probe(), ms);
                    } catch (RuntimeException e) {                  // past the 10 s timeout: counted, and after three the probe stops
                        say("leakage " + p.name() + ": world " + w + " failed: " + e);
                        if (overTime[w] == 0) {
                            explain(worlds.get(w), p.probe());
                        }
                        if (++overTime[w] >= 3) {
                            break sampling;
                        }
                        continue;
                    }
                    if (i >= 0) {
                        times[w][i] = ms[0];
                        if (!got.equals(first) && differences.size() < 3) {
                            differences.add("world " + w + ": " + got.subList(0, Math.min(5, got.size())));
                        }
                    }
                }
            }
            double raw = LeakageV5ServerTest.ksD(times[0], times[1]);
            double padded = LeakageV5ServerTest.ksD(Arrays.stream(times[0]).map(t -> Math.floor(t / Pad.STEP_MILLIS) + 1).toArray(),
                    Arrays.stream(times[1]).map(t -> Math.floor(t / Pad.STEP_MILLIS) + 1).toArray());
            double[] even = new double[(n + 1) / 2], odd = new double[n / 2];
            for (int i = 0; i < n; i++) {
                if (i % 2 == 0) {
                    even[i / 2] = times[0][i];
                } else {
                    odd[i / 2] = times[0][i];
                }
            }
            double self = LeakageV5ServerTest.ksD(even, odd);
            double m0 = median(times[0]), m1 = median(times[1]), shift = Math.abs(m1 - m0), gate = Math.max(0.5, 0.02 * m0);
            // the shift paired: each sample's two worlds ran back to back, the first world alternating; the median difference with the
            // first world first and with it second, averaged, so the order effect (which the self-control shows) cancels, and half their gap
            // is that effect
            double[] firstFirst = new double[(n + 1) / 2], secondFirst = new double[n / 2];
            for (int i = 0; i < n; i++) {
                (i % 2 == 0 ? firstFirst : secondFirst)[i / 2] = times[1][i] - times[0][i];
            }
            double paired = (median(firstFirst) + median(secondFirst)) / 2, order = (median(firstFirst) - median(secondFirst)) / 2;
            // Fable: gated on the paired shift, two-sided; the raw median shift is reported beside it
            String verdict = overTime[0] + overTime[1] > 0 ? "FAIL (over the timeout: " + overTime[0] + " in the first world, " + overTime[1] + " in the second)"
                    : !differences.isEmpty() ? "FAIL (answers differ)" : first.isEmpty() ? "FAIL (empty answer)"
                    : Math.abs(paired) <= gate ? "pass" : "FAIL (paired shift " + round(paired) + " ms, median shift " + round(shift) + " ms, gate " + round(gate) + " ms)";
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("gateMs", round(gate));
            m.put("n", n);
            m.put("medianMs", List.of(round(m0), round(m1)));
            m.put("shiftMs", round(shift));
            m.put("pairedShiftMs", round(paired));
            m.put("orderEffectMs", round(order));
            m.put("unpaddedD", round(raw));
            m.put("paddedD", round(padded));
            m.put("selfControlD", round(self));
            m.put("answersDiffer", differences);
            m.put("verdict", verdict);
            out.put(p.name(), m);
            say("leakage " + p.name() + " " + m);
        }
    }

    /** Runs a probe once more with a minute's timeout, its statements' plans (with times) sent back by auto_explain and printed. */
    private void explain(HikariDataSource world, Probed probe) {
        try (Connection raw = world.getConnection()) {
            raw.setAutoCommit(false);
            List<String> plans = new ArrayList<>();
            Connection c = SearchRoutesLeakageTest.Explained.wrap(raw, plans);
            try (Statement st = raw.createStatement()) {
                st.execute("SET LOCAL statement_timeout = '60s'; LOAD 'auto_explain'; SET LOCAL auto_explain.log_min_duration = 0; "
                        + "SET LOCAL auto_explain.log_analyze = on; SET LOCAL auto_explain.log_buffers = on; SET LOCAL auto_explain.log_level = notice; "
                        + "SET LOCAL client_min_messages = notice");
            }
            long t = System.nanoTime();
            try {
                probe.run(c);
            } catch (Exception e) {
                say("explain: " + e);
            }
            say("explain: " + (System.nanoTime() - t) / 1_000_000 + " ms\n" + String.join("\n----\n", plans));
            raw.rollback();
        } catch (Exception e) {
            say("explain failed: " + e);
        }
    }

    private static double median(double[] t) {
        double[] s = t.clone();
        Arrays.sort(s);
        return s[s.length / 2];
    }

    /** A probe in its own transaction, as a lane runs (10 s a statement), timed unpadded. */
    private static List<Long> timed(HikariDataSource world, Probed probe, double[] ms) {
        return Jdbc.tx(world, c -> {
            try (Statement st = c.createStatement()) {
                st.execute("SET LOCAL statement_timeout = '10s'");
            }
            long t = System.nanoTime();
            try {
                List<Long> got = probe.run(c);
                ms[0] = (System.nanoTime() - t) / 1e6;
                return got;
            } catch (java.sql.SQLException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /** A Stack the reader is denied gets a document's worth of the query's own passages, and (once) 10,000 more documents. */
    private void plantDenied(Connection c, Query q, CallNumber stack, int n, long base, int ordinal, boolean documents) throws Exception {
        UUID doc = UUID.fromString(SearchDb.one(c, "SELECT node_id::text FROM library_nodes WHERE ltree_path <@ '" + stack.ltree()
                + "'::ltree AND node_type = 'VOLUME' AND EXISTS (SELECT 1 FROM chunk_index i WHERE i.volume_node_id = library_nodes.node_id) LIMIT 1"));
        plantPassages(c, q, n, base, ordinal, library, doc, SearchDb.one(c, "SELECT min(chunk_id)::text FROM chunk_index WHERE volume_node_id = '" + doc + "'"));
        SearchDb.run(c, "UPDATE chunk_index_documents SET passages = passages + " + n + " WHERE volume_node_id = '" + doc + "'");
        if (!documents) {
            return;
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) VALUES (?, ?::ltree, ?, 'VOLUME', 'P')")) {
            for (int d = 0; d < 10_000; d++) {
                CallNumber cn = CallNumber.parse("cn=P" + d + "," + stack);
                ps.setString(1, cn.toString());
                ps.setString(2, cn.ltree());
                ps.setArray(3, c.createArrayOf("text", cn.typesRootFirst().toArray()));
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    /** Another Library whose id falls in the Bank's partition of {@code chunk_index}, with the query's own passages in one document. */
    private void plantLibrary(Connection c, Query q, int n, long base, int ordinal) throws Exception {
        int part = -1;
        for (int i = 0; i < 16 && part < 0; i++) {
            if ("t".equals(SearchDb.one(c, "SELECT satisfies_hash_partition('suci.chunk_index'::regclass, 16, " + i + ", '" + library + "'::uuid)"))) {
                part = i;
            }
        }
        SplittableRandom r = new SplittableRandom(31);
        UUID id;
        do {
            id = new UUID(r.nextLong(), r.nextLong());
        } while (!"t".equals(SearchDb.one(c, "SELECT satisfies_hash_partition('suci.chunk_index'::regclass, 16, " + part + ", '" + id + "'::uuid)")));
        UUID doc = null;
        String[] names = {"o=Hid", "ou=W,o=Hid", "ou=S,ou=W,o=Hid", "cn=V,ou=S,ou=W,o=Hid"};
        String[] types = {"LIBRARY", "WING", "STACK", "VOLUME"};
        for (int i = 0; i < names.length; i++) {
            CallNumber cn = CallNumber.parse(names[i]);
            UUID node = i == 0 ? id : UUID.randomUUID();
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO library_nodes (node_id, call_number, ltree_path, rdn_types, node_type, display_name) VALUES (?, ?, ?::ltree, ?, ?, 'H')")) {
                ps.setObject(1, node);
                ps.setString(2, cn.toString());
                ps.setString(3, cn.ltree());
                ps.setArray(4, c.createArrayOf("text", cn.typesRootFirst().toArray()));
                ps.setString(5, types[i]);
                ps.executeUpdate();
            }
            doc = node;
        }
        plantPassages(c, q, n, base, ordinal, id, doc, SearchDb.one(c, "SELECT min(chunk_id)::text FROM chunk_index"));
    }

    /** {@code n} passages copied from {@code template}, each with the query's vector and its words (a third each in English, French, German). */
    private void plantPassages(Connection c, Query q, int n, long base, int ordinal, UUID libraryId, UUID doc, String template) throws Exception {
        Map<String, Set<String>> terms = terms(q.text());
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_chunks (chunk_id, card_id, card_no, ordinal, kind, lang, heading, span_ref, words, "
                + "chunk_sha256, chunker_version, content, content_enc, lex, lex_length) SELECT ? + g, card_id, card_no, ? + g, kind, (ARRAY['en','fr','de'])[1 + g % 3], "
                + "heading, span_ref, words, chunk_sha256, chunker_version, content, content_enc, (ARRAY[array_to_tsvector(?::text[]), array_to_tsvector(?::text[]), "
                + "array_to_tsvector(?::text[])])[1 + g % 3], lex_length FROM catalog_chunks, generate_series(1, ?) g WHERE chunk_id = ?")) {
            ps.setLong(1, base);
            ps.setInt(2, ordinal);
            for (int l = 0; l < 3; l++) {
                ps.setArray(3 + l, c.createArrayOf("text", terms.get(LANGS[l]).toArray()));
            }
            ps.setInt(6, n);
            ps.setLong(7, Long.parseLong(template));
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO chunk_index (chunk_id, library_id, volume_node_id, card_no, lang, lex, lex_length, window_to, "
                + "model_id, embedding) SELECT k.chunk_id, ?, ?, k.card_no, k.lang, k.lex, k.lex_length, NULL, '" + MODEL + "', ?::halfvec FROM catalog_chunks k "
                + "WHERE k.chunk_id BETWEEN ? AND ?")) {
            ps.setObject(1, libraryId);
            ps.setObject(2, doc);
            ps.setString(3, q.vector());
            ps.setLong(4, base + 1);
            ps.setLong(5, base + n);
            ps.executeUpdate();
        }
        SearchDb.run(c, "INSERT INTO chunk_bits (volume_node_id, chunk_id, model_id, bits) SELECT volume_node_id, chunk_id, model_id, "
                + "binary_quantize(embedding)::bit(384) FROM chunk_index WHERE chunk_id BETWEEN " + (base + 1) + " AND " + (base + n));
    }

    // ---------------------------------------------------------------------------------------------------------------------------- measure

    private volatile boolean profiling;
    private volatile Map<String, Double> lastSplit;

    /**
     * S11 speed step 0: the time split of single searches (no other load) in the wide classes, and, with auto_explain on for the database, the
     * plan and duration of every statement each sends (in the server's log, after a marker statement naming the search). Two passes: durations
     * only (auto_explain without ANALYZE, so the split is not slowed), then ANALYZE and BUFFERS for the plans. {@code --profile N} searches a
     * class and mode; {@code --profile-classes} which classes.
     */
    private void profile(Map<String, Object> st) throws Exception {
        int n = num("profile", 10);
        List<String> classes = List.of(opt("profile-classes", "whole,90%,deny-heavy").split(","));
        SplittableRandom r = new SplittableRandom(7);
        profiling = true;
        for (String cls : classes) {                                // warm the JVM and caches, not counted
            for (int i = 0; i < 2; i++) {
                try {
                    search(query(cls, r), "fused", cls.startsWith("asof"), false);
                } catch (Exception e) {
                    say("warm-up search failed: " + e);
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (String pass : List.of("durations", "plans")) {
            String db = dbName;
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                s.execute("LOAD 'auto_explain'");
                s.execute("ALTER DATABASE " + db + " SET session_preload_libraries = 'auto_explain'");
                s.execute("ALTER DATABASE " + db + " SET auto_explain.log_min_duration = 0");
                s.execute("ALTER DATABASE " + db + " SET auto_explain.log_analyze = " + pass.equals("plans"));
                s.execute("ALTER DATABASE " + db + " SET auto_explain.log_buffers = " + pass.equals("plans"));
                s.execute("ALTER DATABASE " + db + " SET auto_explain.log_nested_statements = on");
            }
            ds.close();                                             // new connections take the settings
            ds = Database.open(new SuciConfig.Database(url, opt("db-user", "postgres"), opt("db-password", "t"), 40), "bench");
            Map<String, Object> passOut = new LinkedHashMap<>();
            out.put(pass, passOut);
            SplittableRandom rp = new SplittableRandom(13);
            for (String cls : classes) {
                for (String mode : MODES) {
                    List<Map<String, Double>> splits = new ArrayList<>();
                    for (int i = 0; i < (pass.equals("plans") ? 2 : n); i++) {
                        Query q = query(cls, rp);
                        Jdbc.tx(ds, c -> {
                            try (Statement s = c.createStatement()) {
                                s.execute("SELECT 'suci-profile " + pass + " " + cls + " " + mode + " " + q.hashCode() + "'");
                            }
                            return null;
                        });
                        lastSplit = null;
                        Outcome o;
                        try {
                            o = search(q, mode, cls.startsWith("asof"), false);   // an as-of class is profiled as of the bench's instant
                        } catch (Exception e) {
                            say("profile search failed: " + e);
                            continue;
                        }
                        if (o.refused()) {
                            say("profile " + cls + ": refused (over the cap)");
                            break;
                        }
                        Map<String, Double> split = new LinkedHashMap<>(lastSplit);
                        split.put("totalMs", o.ms());
                        splits.add(split);
                    }
                    Map<String, Object> med = new LinkedHashMap<>();
                    if (splits.isEmpty()) {
                        continue;
                    }
                    for (String k : splits.getFirst().keySet()) {
                        med.put(k, round(splits.stream().mapToDouble(x -> x.get(k)).sorted().toArray()[splits.size() / 2]));
                    }
                    med.put("loadAverage1m", load());                       // the machine's load as the cell ends
                    ((Map<String, Object>) passOut.computeIfAbsent(cls, k -> new LinkedHashMap<>())).put(mode, Map.of("medians", med, "n", splits.size()));
                    say("profile " + pass + " " + cls + " " + mode + " " + med);
                }
            }
        }
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("ALTER DATABASE " + dbName + " RESET ALL");
        }
        profiling = false;
        st.put("profile", out);
    }

    /** The 1-minute load average ({@code /proc/loadavg}), or -1 where there is none. */
    static double load() {
        try {
            return Double.parseDouble(Files.readString(java.nio.file.Path.of("/proc/loadavg")).split(" ")[0]);
        } catch (Exception e) {
            return -1;
        }
    }

    /** The as-of classes, by documents in scope: 1, 6 and 25 Stacks of 80 documents (the cap is 2,000); the 10% class is refused. */
    static final List<String> AS_OF_CLASSES = List.of("asof-80-docs", "asof-480-docs", "asof-2000-docs", "10%");

    /** {@code --classes a,b}: the now classes measured (default all); {@code --asof-classes a,b} or {@code none}: the as-of ones. */
    private List<String> classes() {
        return pick("classes", CLASSES);
    }

    private List<String> asOfClasses() {
        return pick("asof-classes", AS_OF_CLASSES);
    }

    private List<String> pick(String option, List<String> all) {
        String v = opt(option, "");
        if (v.isEmpty()) {
            return all;
        }
        return v.equals("none") ? List.of() : all.stream().filter(List.of(v.split(","))::contains).toList();
    }

    private void measure(Map<String, Object> st) throws Exception {
        int n = num("queries", 400), nPast = num("asof-queries", 60), nRecall = num("recall-queries", 50), nSweep = num("sweep-queries", 40);
        int[] clientCounts = Arrays.stream(opt("clients", "8,24").split(",")).mapToInt(Integer::parseInt).toArray();
        SplittableRandom r = new SplittableRandom(st.get("passages").hashCode());
        String endpoint = opt("embed-endpoint", "");
        if (!endpoint.isEmpty()) {
            vectors = new QueryVectors(new EmbedSettings(endpoint, 4, java.time.Duration.ofSeconds(30), 1, java.time.Duration.ofMillis(200), 8));
        }
        Map<String, Object> routes = new LinkedHashMap<>();
        for (String cls : classes()) {
            Query q = query(cls, r);
            KeywordSearch.Scope scope = new KeywordSearch.Scope(q.nodes(), null, null);
            routes.put(cls, Jdbc.tx(ds, c -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("inScopePassages", ScopeDocs.passages(c, q.nodes(), 100_000_000));
                KeywordSearch.Scope p = KeywordSearch.planned(c, scope, LibrarySearch.MOST_COUNTED);
                if (LibrarySearch.tooWide(p)) {
                    m.put("wordsRoute", "refused");
                    m.put("meaningRoute", "refused");
                } else {
                    m.put("wordsRoute", LibrarySearch.wordsSkipped(p) ? "skipped (over " + LibrarySearch.MOST_WORDS + " passages)" : WordsLane.route(p).name().toLowerCase());
                    m.put("meaningRoute", MeaningLane.route(p).label);
                    m.put("laneBudgetMs", LibrarySearch.budget(p, BUDGET_MS));
                }
                try {
                    m.put("coverKeys", ScopeDocs.cover(c, q.nodes()).keys());
                } catch (ScopeDocs.TooFine e) {
                    m.put("coverKeys", "too fine: " + e.getMessage());
                }
                return m;
            }));
            List<Double> cover = new ArrayList<>(), plan = new ArrayList<>();
            for (int i = 0; i < 30; i++) {                             // the cover alone, and the cover with the count, under the guard
                long t = System.nanoTime();
                read(c -> {
                    try {
                        return ScopeDocs.cover(c, q.nodes());
                    } catch (ScopeDocs.TooFine e) {
                        return null;
                    }
                });
                cover.add((System.nanoTime() - t) / 1e6);
                t = System.nanoTime();
                read(c -> KeywordSearch.planned(c, scope, LibrarySearch.MOST_COUNTED));
                plan.add((System.nanoTime() - t) / 1e6);
            }
            ((Map<String, Object>) routes.get(cls)).put("coverMs", Stats.of(cover));
            ((Map<String, Object>) routes.get(cls)).put("coverAndCountMs", Stats.of(plan));
        }
        st.put("routes", routes);
        Map<String, Object> byClients = new LinkedHashMap<>();
        st.put("now", byClients);
        for (int clients : clientCounts) {
            ExecutorService pool = Executors.newFixedThreadPool(clients);
            say("warm-up, " + clients + " clients");
            run(pool, r, "whole", "fused", false, 4 * clients, false);
            for (String cls : classes()) {
                run(pool, r, cls, "fused", false, 2 * clients, false);
            }
            Map<String, Object> now = new LinkedHashMap<>();
            byClients.put(clients + " clients", now);
            for (String cls : classes()) {
                for (String mode : MODES) {
                    say("now " + cls + " " + mode + ", " + clients + " clients, at " + Math.round(minutes()) + " min");
                    ((Map<String, Object>) now.computeIfAbsent(cls, k -> new LinkedHashMap<>())).put(mode, cell(pool, r, cls, mode, false, n, false));
                    budget();
                }
                if (vectors != null && clients == clientCounts[0]) {
                    ((Map<String, Object>) now.get(cls)).put("fused end to end", cell(pool, r, cls, "fused", false, n, true));
                }
            }
            if (clients == clientCounts[0]) {
                Map<String, Object> past = new LinkedHashMap<>();
                for (String cls : asOfClasses()) {
                    for (String mode : MODES) {
                        say("as-of " + cls + " " + mode + " at " + Math.round(minutes()) + " min");
                        ((Map<String, Object>) past.computeIfAbsent(cls, k -> new LinkedHashMap<>())).put(mode, cell(pool, r, cls, mode, true, nPast, false));
                        budget();
                    }
                }
                st.put("asOf", past);
                st.put("routeSweep", sweep(pool, r, nSweep));
            }
            pool.shutdown();
        }
        if (vectors != null) {
            say("query embedding");
            List<Double> e = new ArrayList<>();
            for (int i = 0; i < num("embed-queries", 200); i++) {
                long t = System.nanoTime();
                vectors.of(query("whole", r).text(), model);
                e.add((System.nanoTime() - t) / 1e6);
            }
            st.put("queryEmbedding", Stats.of(e));
        } else {
            st.put("queryEmbedding", "not measured: pass --embed-endpoint host:port of a running worker");
        }
        say("recall");
        Map<String, Object> recall = new LinkedHashMap<>();
        for (String cls : classes()) {
            // the exact route at re-rank 400 and 1,000; the index routes at ef_search 200, 400 and 800 (gate: recall@10 at least 0.9). A neighbour
            // counts as found when it is in the exact ten or its distance ties the exact tenth: synthetic vectors have thousands of near-ties.
            int[] efs = {200, 400, 800};
            double[] sum = new double[efs.length];
            String routeLabel = null;
            for (int i = 0; i < nRecall; i++) {
                Query q = query(cls, r);
                KeywordSearch.Scope scope = read(c -> KeywordSearch.planned(c, new KeywordSearch.Scope(q.nodes(), null, null), LibrarySearch.MOST_COUNTED));
                if (LibrarySearch.tooWide(scope)) {
                    routeLabel = "refused";
                    break;
                }
                MeaningLane.Route route = MeaningLane.route(scope);
                routeLabel = route.label;
                Exact ref = exact(q);
                Set<Long> top = new HashSet<>(ref.ids());
                for (int d = 0; d < efs.length; d++) {
                    int ef = efs[d], depth = route == MeaningLane.Route.EXACT ? (d == 0 ? 400 : MeaningLane.RERANK) : MeaningLane.RERANK;
                    if (route == MeaningLane.Route.EXACT && d == 2) {
                        continue;
                    }
                    List<Long> got = read(c -> MeaningLane.nearest(c, scope, q.vector(), model.id(), route, depth, ef));
                    List<Long> ten = got.subList(0, Math.min(10, got.size()));
                    Map<Long, Double> far = distances(ten, q.vector());
                    long found = ten.stream().filter(id -> top.contains(id) || ties(far.get(id), ref.tenth())).count();
                    sum[d] += top.isEmpty() ? 1 : Math.min(found, top.size()) / (double) top.size();
                }
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("route", routeLabel);
            if ("refused".equals(routeLabel)) {
                recall.put(cls, m);
                continue;
            }
            if ("exact".equals(routeLabel)) {
                m.put("rerank400", Math.round(sum[0] / nRecall * 1000) / 1000.0);
                m.put("rerank" + MeaningLane.RERANK, Math.round(sum[1] / nRecall * 1000) / 1000.0);
            } else {
                for (int d = 0; d < efs.length; d++) {
                    m.put("ef" + efs[d], Math.round(sum[d] / nRecall * 1000) / 1000.0);
                }
            }
            recall.put(cls, m);
        }
        st.put("recallAt10", recall);
    }

    private void budget() {
        if (minutes() > num("minutes", 130) + 10) {
            throw new IllegalStateException("past the time budget while measuring");
        }
    }

    private QueryVectors vectors;

    /** One cell: a slow cell (median over a second) stops at 40 searches, so the time goes to the larger stages. */
    private Map<String, Object> cell(ExecutorService pool, SplittableRandom r, String cls, String mode, boolean past, int want, boolean embed) throws Exception {
        List<Outcome> os = run(pool, r, cls, mode, past, Math.min(40, want), embed);
        if (want > 40 && os.stream().mapToDouble(Outcome::ms).sorted().skip(20).findFirst().orElse(0) < 1_000) {
            os.addAll(run(pool, r, cls, mode, past, want - 40, embed));
        }
        List<Outcome> ok = os.stream().filter(o -> !o.refused() && o.failed() == null).toList();
        Map<String, Object> m = new LinkedHashMap<>(Stats.of(ok.stream().map(Outcome::ms).toList()));
        if (!mode.equals("meaning")) {
            m.put("wordsLane", Stats.of(ok.stream().map(Outcome::wordsMs).filter(x -> x >= 0).toList()));
            long skipped = ok.stream().filter(o -> "skipped".equals(o.wordsRoute())).count();
            if (skipped > 0) {
                m.put("wordsSkipped", skipped + " of " + ok.size() + ": a carved scope over " + LibrarySearch.MOST_WORDS + " passages is answered by meaning only");
            }
            m.put("wordsRoutes", counts(ok.stream().map(Outcome::wordsRoute).toList()));
            m.put("wordsCut", ok.stream().filter(Outcome::cut).count());
        }
        if (!mode.equals("words")) {
            m.put("meaningLane", Stats.of(ok.stream().map(Outcome::meaningMs).toList()));
            m.put("meaningRoutes", counts(ok.stream().map(Outcome::meaningRoute).toList()));
        }
        if (embed) {
            m.put("queryEmbedding", Stats.of(ok.stream().map(Outcome::embedMs).toList()));
        }
        m.put("searchesWithALateLane", ok.stream().filter(o -> o.late() > 0).count());
        long failed = os.stream().filter(o -> o.failed() != null).count();
        if (failed > 0) {
            m.put("failed", failed);
            m.put("failedExample", os.stream().filter(o -> o.failed() != null).findFirst().get().failed());
        }
        long refused = os.stream().filter(Outcome::refused).count();
        if (refused > 0) {
            m.put("refusedOverTheCap", refused);
        }
        if (refused == os.size()) {                                 // the whole class is over a cap: refused, not timed
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("refused", refused);
            out.put("why", past ? "as of a time, more than " + KeywordSearch.MOST_VOLUMES_AS_OF + " documents"
                    : "a carved scope of more than " + LibrarySearch.MOST_CARVED + " passages");
            return out;
        }
        m.put("meanHits", round(os.stream().mapToInt(Outcome::hits).average().orElse(0)));
        m.put("loadAverage1m", load());
        List<Double> dec = ok.stream().filter(o -> o.sealedHits() > 0).map(Outcome::decryptMs).toList();
        if (!dec.isEmpty()) {
            m.put("decryptSnippets", Stats.of(dec));
        }
        return m;
    }

    static Map<String, Long> counts(List<String> xs) {
        Map<String, Long> m = new java.util.TreeMap<>();
        xs.forEach(x -> m.merge(String.valueOf(x), 1L, Long::sum));
        return m;
    }

    /**
     * Each route a class can reach, its lane alone (unpadded) and forced: words "scope" and meaning "exact" for a carved class (their time
     * against its passages is the stated R2 limit, about 1 s per 700,000), words "stop" and meaning "unfiltered" for a reader of everything.
     * A class over the cap is reported refused.
     */
    private Map<String, Object> sweep(ExecutorService pool, SplittableRandom r, int n) throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String cls : classes()) {
            Query probe = query(cls, r);
            KeywordSearch.Scope planned = read(c -> KeywordSearch.planned(c, new KeywordSearch.Scope(probe.nodes(), null, null), LibrarySearch.MOST_COUNTED));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("inScopePassages", planned.everything() ? "every Library" : planned.passages());
            if (LibrarySearch.tooWide(planned)) {
                m.put("refused", "a carved scope of more than " + LibrarySearch.MOST_CARVED + " passages");
                out.put(cls, m);
                continue;
            }
            List<String> forced = planned.everything() ? List.of("words stop", "meaning unfiltered") : List.of("words scope", "meaning exact");
            for (String route : forced) {
                say("sweep " + cls + " " + route);
                List<Future<Double>> fs = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    Query q = query(cls, r);
                    KeywordSearch.Scope scope = new KeywordSearch.Scope(q.nodes(), null, null);
                    Map<String, Set<String>> terms = terms(q.text());
                    Map<String, Bm25.Statistics> stats = Jdbc.tx(ds, c -> LexStats.of(c, terms));
                    fs.add(pool.submit(() -> {
                        long t = System.nanoTime();
                        read(c -> switch (route) {
                            case "words stop" -> WordsLane.rank(c, scope, terms, stats::get, WordsLane.Route.STOP, KeywordSearch.MOST);
                            case "words scope" -> WordsLane.rank(c, scope, terms, stats::get, WordsLane.Route.SCOPE, KeywordSearch.MOST);
                            case "meaning exact" -> MeaningLane.nearest(c, scope, q.vector(), model.id(), MeaningLane.Route.EXACT, MeaningLane.RERANK);
                            default -> MeaningLane.nearest(c, scope, q.vector(), model.id(), MeaningLane.Route.UNFILTERED, MeaningLane.RERANK);
                        });
                        return (System.nanoTime() - t) / 1e6;
                    }));
                }
                List<Double> ms = new ArrayList<>();
                for (Future<Double> f : fs) {
                    try {
                        ms.add(f.get());
                    } catch (java.util.concurrent.ExecutionException e) {
                        ms.add(10_000.0);                          // the statement timeout
                    }
                }
                m.put(route, Stats.of(ms));
                budget();
            }
            out.put(cls, m);
        }
        return out;
    }

    /**
     * The reference for recall: every in-scope passage's distance, over the narrow chunk_vectors table (chunk ids are card * 100 + ordinal + 1,
     * and the documents' current Editions are cards 20,000 to 99,999), so the whole-Library reference does not read chunk_index's wide rows.
     */
    record Exact(List<Long> ids, double tenth) {
    }

    /** Whether a found neighbour's distance ties the exact tenth (or is nearer): the same halfvec arithmetic, so only rounding separates them. */
    static boolean ties(Double distance, double tenth) {
        return distance != null && !Double.isNaN(tenth) && distance <= tenth + 1e-6;
    }

    /** The distances of the given passages to the query, over chunk_vectors as the reference reads them. */
    private Map<Long, Double> distances(List<Long> ids, String vector) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        return read(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT chunk_id, (embedding <#> ?::halfvec)::float8 FROM chunk_vectors WHERE chunk_id = ANY (?)")) {
                ps.setString(1, vector);
                ps.setArray(2, c.createArrayOf("bigint", ids.toArray()));
                Map<Long, Double> out = new HashMap<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.put(rs.getLong(1), rs.getDouble(2));
                    }
                }
                return out;
            }
        });
    }

    private Exact exact(Query q) {
        return Jdbc.tx(ds, c -> {
            try (Statement s = c.createStatement()) {
                s.execute("SET LOCAL statement_timeout = 0; SET LOCAL max_parallel_workers_per_gather = 12");
            }
            List<Object> args = new ArrayList<>();
            StringBuilder sql = new StringBuilder("SELECT v.chunk_id, ((v.embedding <#> ?::halfvec) + 0)::float8 FROM chunk_vectors v JOIN (SELECT bv.idx FROM bench_volumes bv JOIN library_nodes n "
                    + "ON n.node_id = bv.node_id WHERE (");
            q.nodes().allowed().forEach(x -> args.add(x.ltree()));
            sql.append(String.join(" OR ", q.nodes().allowed().stream().map(x -> "n.ltree_path <@ ?::ltree").toList())).append(')');
            if (!q.nodes().denied().isEmpty()) {
                q.nodes().denied().forEach(x -> args.add(x.ltree()));
                sql.append(" AND NOT (").append(String.join(" OR ", q.nodes().denied().stream().map(x -> "n.ltree_path <@ ?::ltree").toList())).append(')');
            }
            sql.append(") s ON s.idx = ((v.chunk_id - 1) / 100) % ").append(VOLUMES).append(" WHERE (v.chunk_id - 1) / 100 >= ").append(EDITIONS - VOLUMES)
                    .append(" ORDER BY 2, v.chunk_id LIMIT 10");
            try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
                int p = 1;
                ps.setString(p++, q.vector());
                for (Object x : args) {
                    ps.setObject(p++, x);
                }
                List<Long> out = new ArrayList<>();
                double tenth = Double.NaN;
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getLong(1));
                        tenth = rs.getDouble(2);
                    }
                }
                return new Exact(out, out.size() < 10 ? Double.NaN : tenth);
            }
        });
    }

    private List<Outcome> run(ExecutorService pool, SplittableRandom r, String cls, String mode, boolean past, int n, boolean embed) throws Exception {
        List<Query> qs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            qs.add(query(cls, r));
        }
        List<Future<Outcome>> fs = new ArrayList<>();
        for (Query q : qs) {
            fs.add(pool.submit(() -> {
                long t0 = System.nanoTime();
                try {
                    return search(q, mode, past, embed);
                } catch (Exception e) {                          // the 10 s statement timeout, as a reader would get it
                    return Outcome.failed((System.nanoTime() - t0) / 1e6, String.valueOf(e.getMessage()));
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
