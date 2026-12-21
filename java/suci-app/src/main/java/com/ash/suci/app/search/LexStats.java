// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.core.CallNumber;
import com.ash.suci.query.lexical.Analyzer;
import com.ash.suci.query.lexical.Bm25;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The frozen word statistics search ranks with (Sprint 11): built once from the documents under a node, never changed, and used only after a
 * second person agrees. A term that few documents have is left out: it counts as the rarest anyway, and the statistics, which outlive the
 * documents, then hold no name or number that only one of them had.
 */
final class LexStats {

    static final int MOST_PASSAGES = 500_000;
    static final int FEWEST_DOCUMENTS = 5;
    /** The passages' language as their terms were made: a language without a stemmer counts as {@code und}. */
    private static final String LANG = "CASE WHEN i.lang = ANY (?) THEN i.lang ELSE '" + Analyzer.OTHER + "' END";
    private static final String UNDER = " FROM chunk_index i JOIN library_nodes n ON n.node_id = i.volume_node_id WHERE n.ltree_path <@ ?::ltree AND i.lex_length > 0";

    /** @param terms the words kept, in all languages */
    record Built(String version, long passages, long terms) {
    }

    private LexStats() {
    }

    /** Builds a version from what readers see under the node now. The same words give the same version, which is then kept as it is. */
    static Built build(Connection c, CallNumber under, String by) throws SQLException {
        Map<String, long[]> languages = new TreeMap<>();              // passages, terms in all
        long passages = 0;
        try (PreparedStatement ps = c.prepareStatement("SELECT " + LANG + ", count(*), sum(i.lex_length)" + UNDER + " GROUP BY 1")) {
            ps.setArray(1, c.createArrayOf("text", Analyzer.LANGUAGES.toArray()));
            ps.setString(2, under.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    languages.put(rs.getString(1), new long[] {rs.getLong(2), rs.getLong(3)});
                    passages += rs.getLong(2);
                }
            }
        }
        if (passages == 0) {
            throw new IllegalStateException("There are no searchable passages under " + under + ".");
        }
        if (passages > MOST_PASSAGES) {
            throw new IllegalStateException("There are more than " + MOST_PASSAGES + " passages under " + under + ": choose a smaller part of the Library.");
        }
        Map<String, Map<String, Double>> weights = new TreeMap<>();
        long terms = 0;
        try (PreparedStatement ps = c.prepareStatement("SELECT " + LANG + ", u.lexeme, count(*) FROM (SELECT i.lang, i.lex, i.volume_node_id" + UNDER
                + ") i, unnest(i.lex) u GROUP BY 1, 2 HAVING count(DISTINCT i.volume_node_id) >= " + FEWEST_DOCUMENTS)) {
            ps.setArray(1, c.createArrayOf("text", Analyzer.LANGUAGES.toArray()));
            ps.setString(2, under.ltree());
            ps.setFetchSize(10_000);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long all = languages.get(rs.getString(1))[0];
                    weights.computeIfAbsent(rs.getString(1), l -> new TreeMap<>()).put(rs.getString(2), Bm25.Statistics.weight(all, Math.min(all, rs.getLong(3))));
                    terms++;
                }
            }
        }
        MessageDigest d = sha256();
        d.update((Analyzer.VERSION + "\n").getBytes(StandardCharsets.UTF_8));
        languages.forEach((l, n) -> d.update((l + " " + n[0] + " " + n[1] + "\n").getBytes(StandardCharsets.UTF_8)));
        weights.forEach((l, w) -> w.forEach((t, idf) -> d.update((l + " " + t + " " + Double.toHexString(idf) + "\n").getBytes(StandardCharsets.UTF_8))));
        String hash = HexFormat.of().formatHex(d.digest()), version = "built-" + hash.substring(0, 16);
        Built built = new Built(version, passages, terms);
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO lex_stats_versions (stats_version, source, analyzer, sha256, created_by) VALUES (?, ?, ?, ?, ?) "
                + "ON CONFLICT (stats_version) DO NOTHING")) {
            ps.setString(1, version);
            ps.setString(2, under.toString());
            ps.setString(3, Analyzer.VERSION);
            ps.setString(4, hash);
            ps.setString(5, by);
            if (ps.executeUpdate() == 0) {
                return built;
            }
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO lex_stats_languages (stats_version, lang, passages, average_length, highest_idf) VALUES (?, ?, ?, ?, ?)")) {
            for (var l : languages.entrySet()) {
                ps.setString(1, version);
                ps.setString(2, l.getKey());
                ps.setLong(3, l.getValue()[0]);
                ps.setDouble(4, (double) l.getValue()[1] / l.getValue()[0]);
                ps.setDouble(5, Bm25.Statistics.weight(l.getValue()[0], Math.min(l.getValue()[0], FEWEST_DOCUMENTS - 1)));   // an unknown word weighs as one just under the bar: nothing tells them apart
                ps.addBatch();
            }
            ps.executeBatch();
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO lex_stats (stats_version, lang, term, idf) VALUES (?, ?, ?, ?)")) {
            int n = 0;
            for (var l : weights.entrySet()) {
                for (var t : l.getValue().entrySet()) {
                    ps.setString(1, version);
                    ps.setString(2, l.getKey());
                    ps.setString(3, t.getKey());
                    ps.setDouble(4, t.getValue());
                    ps.addBatch();
                    if (++n % 5000 == 0) {
                        ps.executeBatch();
                    }
                }
            }
            ps.executeBatch();
        }
        return built;
    }

    /** The version in use, if any; one made by another analyzer has other terms, so it is not used. */
    static Optional<String> used(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT v.stats_version FROM (SELECT stats_version FROM lex_stats_used ORDER BY used_no DESC LIMIT 1) u "
                + "JOIN lex_stats_versions v USING (stats_version) WHERE v.analyzer = ?")) {
            ps.setString(1, Analyzer.VERSION);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        }
    }

    /** Versions whose figures are held in memory; past it the cache starts again (a version in use is read again on its next search). */
    static final int VERSIONS_HELD = 4;
    /** Terms held for one version, known and unknown; past it that version's terms start again. */
    static final int TERMS_HELD = 200_000;
    /** A term the version has no weight for: it weighs as the highest. */
    private static final double UNKNOWN = Double.NaN;

    /**
     * A version's figures, as far as searches have asked for them. A version is never changed (S11 search speed §5), so what is held is what
     * the table says, and holding it says nothing of any document: hidden or not, the figures are the same for every reader.
     */
    private record Held(Map<String, double[]> languages, double highest, Map<String, Double> terms) {
    }

    private static final Map<String, Held> HELD = new ConcurrentHashMap<>();

    /**
     * What a query needs of the version in use, for each of its languages; {@link Bm25#uniform} while there is none. Only which version is in
     * use is read every time: a version's languages and term weights are read once and held.
     */
    static Map<String, Bm25.Statistics> of(Connection c, Map<String, Set<String>> terms) throws SQLException {
        Map<String, Bm25.Statistics> out = new HashMap<>();
        Optional<String> version = used(c);
        if (version.isEmpty()) {
            terms.keySet().forEach(l -> out.put(l, Bm25.uniform()));
            return out;
        }
        Held held = held(c, version.get());
        Map<String, Double> weights = new HashMap<>();               // this search's terms, known or not (NaN)
        List<String[]> asked = new ArrayList<>();
        for (var e : terms.entrySet()) {
            for (String t : e.getValue()) {
                Double w = held.terms().get(key(e.getKey(), t));
                if (w == null) {
                    asked.add(new String[] {e.getKey(), t});
                } else {
                    weights.put(key(e.getKey(), t), w);
                }
            }
        }
        if (!asked.isEmpty()) {
            try (PreparedStatement ps = c.prepareStatement("SELECT s.lang, s.term, s.idf FROM lex_stats s JOIN unnest(?::text[], ?::text[]) q(lang, term) "
                    + "ON s.lang = q.lang AND s.term = q.term WHERE s.stats_version = ?")) {
                ps.setArray(1, c.createArrayOf("text", asked.stream().map(a -> a[0]).toArray()));
                ps.setArray(2, c.createArrayOf("text", asked.stream().map(a -> a[1]).toArray()));
                ps.setString(3, version.get());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        weights.put(key(rs.getString(1), rs.getString(2)), rs.getDouble(3));
                    }
                }
            }
            if (held.terms().size() + asked.size() > TERMS_HELD) {
                held.terms().clear();
            }
            for (String[] a : asked) {
                String k = key(a[0], a[1]);
                weights.putIfAbsent(k, UNKNOWN);
                held.terms().put(k, weights.get(k));
            }
        }
        for (var e : terms.entrySet()) {
            String lang = e.getKey();
            Map<String, Double> idf = new HashMap<>();
            for (String t : e.getValue()) {
                double w = weights.get(key(lang, t));
                if (!Double.isNaN(w)) {
                    idf.put(t, w);
                }
            }
            double[] l = held.languages().getOrDefault(lang, new double[] {Bm25.uniform().averageLength(), held.highest()});   // a language it had no passages in
            out.put(lang, new Bm25.Statistics(version.get(), lang, l[0], l[1], idf));
        }
        return out;
    }

    private static Held held(Connection c, String version) throws SQLException {
        Held held = HELD.get(version);
        if (held != null) {
            return held;
        }
        double highest = 0;
        Map<String, double[]> languages = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT lang, average_length, highest_idf FROM lex_stats_languages WHERE stats_version = ?")) {
            ps.setString(1, version);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    languages.put(rs.getString(1), new double[] {rs.getDouble(2), rs.getDouble(3)});
                    highest = Math.max(highest, rs.getDouble(3));
                }
            }
        }
        if (HELD.size() >= VERSIONS_HELD) {
            HELD.clear();
        }
        Held made = new Held(Map.copyOf(languages), highest, new ConcurrentHashMap<>());
        Held before = HELD.putIfAbsent(version, made);
        return before == null ? made : before;
    }

    private static String key(String lang, String term) {
        return lang + ' ' + term;                                    // a term has no space
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
