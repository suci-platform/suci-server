// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * The searches of leakage v11 (design §4): every table of the database, the sealed columns, the vectors, the lake, the logs and the database's
 * own log settings. Each returns what it found as sentences (empty when clean), so a probe asserts emptiness and a control asserts the plant is
 * among them, by the same function.
 */
final class V11Sweep {

    /** The column types never searched as text: vectors (their numbers cannot hold a word) and binary quantizations. */
    static final Set<String> VECTOR_TYPES = Set.of("halfvec", "vector", "sparsevec", "bit", "varbit");

    private V11Sweep() {
    }

    /** One hit of {@link #tables}: the table, the row (clipped) and the canary found. */
    record Hit(String table, String row, String canary) {

        @Override
        public String toString() {
            return table + " holds '" + canary + "': " + row;
        }
    }

    /** The base tables of the schema the server uses (its search_path's first schema: {@code suci}). */
    static List<String> allTables(Connection c) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT table_name FROM information_schema.tables WHERE table_schema = current_schema() "
                + "AND table_type = 'BASE TABLE' ORDER BY 1"); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    /** The columns of a table and their types ({@code udt_name}), in order. */
    static Map<String, String> columns(Connection c, String table) throws SQLException {
        Map<String, String> out = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT column_name, udt_name FROM information_schema.columns WHERE table_schema = current_schema() "
                + "AND table_name = ? ORDER BY ordinal_position")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString(1), rs.getString(2));
                }
            }
        }
        return out;
    }

    /** The forms a canary is searched in: as written, and for a byte string column its UTF-8 bytes in hex (as {@code row_to_json} writes bytea). */
    static List<String> forms(String canary) {
        List<String> out = new ArrayList<>();
        out.add(canary.toLowerCase(Locale.ROOT));
        out.add(HexFormat.of().formatHex(canary.getBytes(StandardCharsets.UTF_8)));
        return out;
    }

    /**
     * Every row of every table, as {@code row_to_json} of its non-vector columns (a {@code bytea} column is written as hex there, and searched
     * as UTF-8 too), searched case-insensitively for every canary. {@code except} names {@code table.column}s that hold the thing by design (the
     * passages of a <i>live</i> Edition), never a whole table. A table added by any lane is searched without being named.
     */
    static List<Hit> tables(DataSource ds, List<String> canaries, Set<String> except) throws SQLException {
        List<Hit> out = new ArrayList<>();
        List<String> needles = new ArrayList<>();
        for (String c : canaries) {
            if (c != null && !c.isBlank()) {
                needles.add(c);
            }
        }
        if (needles.isEmpty()) {
            return out;
        }
        try (Connection c = ds.getConnection()) {
            for (String table : allTables(c)) {
                Map<String, String> cols = columns(c, table);
                List<String> text = new ArrayList<>(), bytes = new ArrayList<>();
                for (Map.Entry<String, String> col : cols.entrySet()) {
                    if (VECTOR_TYPES.contains(col.getValue()) || except.contains(table + "." + col.getKey())) {
                        continue;
                    }
                    text.add(quote(col.getKey()));
                    if (col.getValue().equals("bytea")) {
                        bytes.add(col.getKey());
                    }
                }
                if (text.isEmpty()) {
                    continue;
                }
                StringBuilder sql = new StringBuilder("SELECT j");
                for (String b : bytes) {
                    sql.append(", ").append(quote(b));
                }
                sql.append(" FROM (SELECT row_to_json(x)::text AS j");
                for (String b : bytes) {
                    sql.append(", x.").append(quote(b));
                }
                sql.append(" FROM (SELECT ").append(String.join(", ", text)).append(" FROM ").append(quote(table)).append(") x) y");
                try (PreparedStatement ps = c.prepareStatement(sql.toString()); ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String j = rs.getString(1);
                        String lower = j == null ? "" : j.toLowerCase(Locale.ROOT);
                        StringBuilder raw = new StringBuilder();
                        for (int i = 0; i < bytes.size(); i++) {
                            byte[] b = rs.getBytes(2 + i);
                            if (b != null) {
                                raw.append(new String(b, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT)).append('\n');
                            }
                        }
                        String r = raw.toString();
                        for (String n : needles) {
                            boolean hit = false;
                            for (String f : forms(n)) {
                                if (lower.contains(f) || r.contains(f)) {
                                    hit = true;
                                    break;
                                }
                            }
                            if (hit) {
                                out.add(new Hit(table, clip(j), n));
                            }
                        }
                    }
                }
            }
        }
        return out;
    }

    /**
     * Every sealed column ({@code *_enc}) of a row that references one of the cards (a column {@code card_id}, {@code source_card} or
     * {@code card}) that is not NULL: sealed text cannot be searched, so it must be gone (the destruction forgets it). Empty when all are.
     */
    static List<String> sealed(DataSource ds, List<UUID> cards) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = ds.getConnection()) {
            Array ids = c.createArrayOf("uuid", cards.toArray());
            for (String table : allTables(c)) {
                Map<String, String> cols = columns(c, table);
                List<String> refs = cols.keySet().stream().filter(k -> Set.of("card_id", "source_card", "card").contains(k) && "uuid".equals(cols.get(k))).toList();
                List<String> enc = cols.keySet().stream().filter(k -> k.endsWith("_enc")).toList();
                if (refs.isEmpty() || enc.isEmpty()) {
                    continue;
                }
                for (String ref : refs) {
                    for (String e : enc) {
                        try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM " + quote(table) + " WHERE " + quote(ref) + " = ANY (?) AND "
                                + quote(e) + " IS NOT NULL")) {
                            ps.setArray(1, ids);
                            try (ResultSet rs = ps.executeQuery()) {
                                rs.next();
                                if (rs.getLong(1) > 0) {
                                    out.add(table + "." + e + " still holds sealed text in " + rs.getLong(1) + " row(s) of the card(s)");
                                }
                            }
                        }
                    }
                }
            }
        }
        return out;
    }

    /** A vector kept before a destruction: its model and its text form ({@code halfvec::text}). */
    record Embedding(long chunk, String model, String vector) {
    }

    /** The vectors of the chunks now, from {@code chunk_vectors} (every model), to be compared after the destruction. */
    static List<Embedding> embeddings(DataSource ds, List<Long> chunks) throws SQLException {
        List<Embedding> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT chunk_id, model_id, embedding::text FROM chunk_vectors "
                + "WHERE chunk_id = ANY (?) ORDER BY chunk_id, model_id")) {
            ps.setArray(1, c.createArrayOf("bigint", chunks.toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Embedding(rs.getLong(1), rs.getString(2), rs.getString(3)));
                }
            }
        }
        return out;
    }

    /**
     * No row in any table with a vector column keyed by the cards or chunks; and for each kept embedding, no vector of the same size in any
     * such table at distance below 1e-6. Empty when clean.
     */
    static List<String> vectors(DataSource ds, List<UUID> cards, List<Long> chunks, List<Embedding> kept) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = ds.getConnection()) {
            Array cardIds = c.createArrayOf("uuid", cards.toArray()), chunkIds = c.createArrayOf("bigint", chunks.toArray());
            for (String table : allTables(c)) {
                Map<String, String> cols = columns(c, table);
                List<String> vec = cols.keySet().stream().filter(k -> VECTOR_TYPES.contains(cols.get(k))).toList();
                if (vec.isEmpty()) {
                    continue;
                }
                for (String key : List.of("card_id", "chunk_id")) {
                    if (!(key.equals("card_id") ? "uuid" : "int8").equals(cols.get(key))) {
                        continue;
                    }
                    try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM " + quote(table) + " WHERE " + quote(key) + " = ANY (?)")) {
                        ps.setArray(1, key.equals("card_id") ? cardIds : chunkIds);
                        try (ResultSet rs = ps.executeQuery()) {
                            rs.next();
                            if (rs.getLong(1) > 0) {
                                out.add(table + " still holds " + rs.getLong(1) + " row(s) keyed by the " + key.replace("_id", "") + "(s)");
                            }
                        }
                    }
                }
                for (String v : vec) {
                    if (!cols.get(v).equals("halfvec") && !cols.get(v).equals("vector")) {
                        continue;                             // a binary quantization is judged by its key above
                    }
                    for (Embedding e : kept) {
                        try (PreparedStatement ps = c.prepareStatement("SELECT min(" + quote(v) + "::vector <-> ?::vector) FROM " + quote(table) + " WHERE "
                                + quote(v) + " IS NOT NULL AND vector_dims(" + quote(v) + "::vector) = vector_dims(?::vector)")) {
                            ps.setString(1, e.vector());
                            ps.setString(2, e.vector());
                            try (ResultSet rs = ps.executeQuery()) {
                                if (rs.next()) {
                                    double d = rs.getDouble(1);
                                    if (!rs.wasNull() && d < 1e-6) {
                                        out.add(table + "." + v + " holds a vector at distance " + d + " from the erased chunk " + e.chunk() + " (" + e.model() + ")");
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return out;
    }

    /** Every file of the lake: its path, size and SHA-256 (v10's {@code lake()}). */
    static Map<String, String> lake(Path root) throws Exception {
        Map<String, String> out = new TreeMap<>();
        if (!Files.isDirectory(root)) {
            return out;
        }
        try (var files = Files.walk(root)) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                byte[] bytes = Files.readAllBytes(f);
                out.put(root.relativize(f).toString().replace('\\', '/'), bytes.length + " "
                        + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
            }
        }
        return out;
    }

    /** The paths added, removed or changed between two listings, those under {@code allowed} (when not null) left out. */
    static List<String> changed(Map<String, String> before, Map<String, String> after, String allowed) {
        TreeSet<String> paths = new TreeSet<>(before.keySet());
        paths.addAll(after.keySet());
        List<String> out = new ArrayList<>();
        for (String path : paths) {
            if (!Objects.equals(before.get(path), after.get(path)) && (allowed == null || !path.startsWith(allowed))) {
                out.add((before.containsKey(path) ? after.containsKey(path) ? "changed " : "removed " : "added ") + path);
            }
        }
        return out;
    }

    /**
     * Every file under the lake root whose path or bytes hold one of the ids or words: as written, in hex of the id's 16 bytes for a UUID, and
     * (case ignored) as text. Empty when none does.
     */
    static List<String> inTheLake(Path root, List<String> ids, List<String> words) throws Exception {
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(root)) {
            return out;
        }
        List<String> needles = new ArrayList<>();
        for (String id : ids) {
            needles.add(id.toLowerCase(Locale.ROOT));
            try {
                UUID u = UUID.fromString(id);
                needles.add(HexFormat.of().formatHex(bytes(u)));
                needles.add(id.replace("-", "").toLowerCase(Locale.ROOT));
            } catch (IllegalArgumentException notAUuid) {
                // a word-like id: as written
            }
        }
        for (String w : words) {
            needles.add(w.toLowerCase(Locale.ROOT));
        }
        try (var files = Files.walk(root)) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                byte[] b = Files.readAllBytes(f);
                String text = new String(b, StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
                String hex = HexFormat.of().formatHex(b);
                String path = root.relativize(f).toString().toLowerCase(Locale.ROOT);
                for (String n : needles) {
                    if (path.contains(n) || text.contains(n) || hex.contains(n)) {
                        out.add(root.relativize(f) + " holds '" + n + "'");
                    }
                }
            }
        }
        return out;
    }

    private static byte[] bytes(UUID u) {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(16);
        b.putLong(u.getMostSignificantBits());
        b.putLong(u.getLeastSignificantBits());
        return b.array();
    }

    /** The class's whole captured output searched for every canary (case ignored): the lines found, clipped. */
    static List<String> logs(String captured, List<String> canaries) {
        List<String> out = new ArrayList<>();
        String lower = captured.toLowerCase(Locale.ROOT);
        for (String c : canaries) {
            if (c == null || c.isBlank()) {
                continue;
            }
            int at = lower.indexOf(c.toLowerCase(Locale.ROOT));
            if (at >= 0) {
                int from = Math.max(0, lower.lastIndexOf('\n', at) + 1), to = lower.indexOf('\n', at);
                out.add("the output holds '" + c + "': " + clip(captured.substring(from, to < 0 ? captured.length() : to)));
            }
        }
        return out;
    }

    /** What the database's own log settings and, where the role may read it, its current log file say. */
    record DatabaseLog(Map<String, String> settings, String file, List<String> found) {
    }

    /**
     * The database's log settings ({@code log_parameter_max_length}, {@code log_statement}, {@code log_min_duration_statement},
     * {@code logging_collector}) and, when the collector is on and the role may, the current log file read by
     * {@code pg_read_file(pg_current_logfile())} searched for the canaries. {@code file} is null when it could not be read (then the probe says so
     * in a measurement and judges the settings alone).
     */
    static DatabaseLog database(DataSource ds, List<String> canaries) throws SQLException {
        Map<String, String> settings = new LinkedHashMap<>();
        String file = null;
        List<String> found = new ArrayList<>();
        try (Connection c = ds.getConnection()) {
            for (String s : List.of("log_parameter_max_length", "log_statement", "log_min_duration_statement", "logging_collector")) {
                try (PreparedStatement ps = c.prepareStatement("SELECT current_setting(?)")) {
                    ps.setString(1, s);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        settings.put(s, rs.getString(1));
                    }
                }
            }
            if ("on".equals(settings.get("logging_collector"))) {
                try (PreparedStatement ps = c.prepareStatement("SELECT pg_read_file(pg_current_logfile())"); ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        file = rs.getString(1);
                    }
                } catch (SQLException cannot) {
                    file = null;
                }
            }
        }
        if (file != null) {
            found.addAll(logs(file, canaries));
        }
        return new DatabaseLog(settings, file == null ? null : file.length() + " characters", found);
    }

    /** A content hash in the three spellings a leak would carry it: hex, base64 and base64url. */
    static List<String> hashForms(String hex) {
        byte[] b = HexFormat.of().parseHex(hex);
        return List.of(hex, Base64.getEncoder().encodeToString(b), Base64.getUrlEncoder().withoutPadding().encodeToString(b));
    }

    private static String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    private static String clip(String s) {
        return s == null ? "" : s.length() > 400 ? s.substring(0, 400) + "…" : s;
    }
}
