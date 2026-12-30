// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Reads one Edition as the diff needs it ({@link Side}), from the tables every other reader uses: {@code catalog_chunks} (a sealed passage
 * opened with the Edition's key, as the Librarian opens one), {@code facts}, the current statements of the Edition's graph and of its slices
 * in {@code rdf_quads}, and the ontology versions bound over its Volume when it was committed. What it reads lives only as long as the
 * {@link Side}; nothing is written. It decides no access: its callers ({@link DiffJob}, {@link DiffReader}) have decided it already.
 *
 * <p>Stateless apart from its two collaborators, so one instance serves every thread.
 */
public final class SideReader {

    /** Opens a sealed passage ({@code catalog_chunks.content_enc}) with its Edition's key; throws when the key is destroyed (a shred). */
    @FunctionalInterface
    public interface Unsealer {
        String open(UUID card, int ordinal, String keyId, byte[] sealed);
    }

    /**
     * The predicates the given ontology versions limit to one value ({@code sh:maxCount 1}), as IRIs. Worked out by the ontology module, which
     * this one does not depend on; {@link #NONE} treats every predicate as many-valued (a new object is then a removal and an addition).
     */
    @FunctionalInterface
    public interface SingleValued {
        /** Read on the caller's connection, inside its snapshot. */
        Set<String> predicates(Connection c, List<String> ontologyVersions) throws SQLException;

        SingleValued NONE = (c, v) -> Set.of();
    }

    /** The card is not there at all. */
    public static final class Gone extends RuntimeException {
        Gone(String sentence) {
            super(sentence, null, false, false);
        }
    }

    /**
     * A sealed passage did not open. That is a shred only if the card is shredded, which this snapshot may not show yet (the key is destroyed
     * outside it), so the caller asks again in a fresh transaction ({@link DiffJob#shredded}) and treats anything else as a failure to retry.
     */
    public static final class Unopened extends RuntimeException {
        private final UUID card;

        Unopened(UUID card, Throwable cause) {
            super("A passage of the Edition could not be opened.", cause, false, false);
            this.card = card;
        }

        public UUID card() {
            return card;
        }
    }

    private final Unsealer unsealer;
    private final SingleValued single;

    public SideReader(Unsealer unsealer, SingleValued single) {
        this.unsealer = unsealer;
        this.single = single;
    }

    /** How many passages the Edition has: read before any text, so a diff past {@link Caps#MAX_PASSAGES} reads none. */
    public static int passageCount(Connection c, UUID card) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM catalog_chunks WHERE card_id = ?")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** The Edition, whole. Throws {@link Gone} when the card is not there and {@link Unopened} when a sealed passage does not open. */
    public Side read(Connection c, UUID card) throws SQLException {
        int version;
        String keyId;
        try (PreparedStatement ps = c.prepareStatement("SELECT version_num, key_id FROM catalog_cards WHERE card_id = ?")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new Gone("The Edition is not there.");
                }
                version = rs.getInt(1);
                keyId = rs.getString(2);
            }
        }
        List<Side.Passage> passages = passages(c, card, keyId);
        List<Side.Fact> facts = facts(c, card, passages);
        // the facts' own slice restates the facts as statements: compared once, as numbers, so a changed number neither shows nor ripples twice
        List<Ref.Quad> quads = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT q.g, q.s, q.p, q.o FROM rdf_quads q WHERE q.tx_to IS NULL AND q.g IN "
                + "(SELECT g.graph_id FROM rdf_graphs g WHERE g.card_id = ? AND g.dropped_at IS NULL AND g.tier IN ('EDITION', 'DOMAIN') "
                + "AND g.iri NOT LIKE 'urn:kg:facts/%') ORDER BY 1, 2, 3, 4")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    quads.add(new Ref.Quad(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)));
                }
            }
        }
        List<String> ontologies = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT b.version_iri COLLATE \"C\" AS v FROM catalog_cards cc JOIN library_nodes v ON v.node_id = cc.volume_node_id "
                + "JOIN library_nodes n ON n.ltree_path @> v.ltree_path JOIN ontology_bindings b ON b.node_id = n.node_id WHERE cc.card_id = ? "
                + "AND b.valid_from <= cc.committed_at AND (b.valid_to IS NULL OR b.valid_to > cc.committed_at) "
                + "AND b.tx_from <= cc.committed_at AND (b.tx_to IS NULL OR b.tx_to > cc.committed_at) ORDER BY v")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ontologies.add(rs.getString(1));
                }
            }
        }
        return new Side(card, version, passages, facts, quads, ontologies);
    }

    private List<Side.Passage> passages(Connection c, UUID card, String keyId) throws SQLException {
        List<Side.Passage> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT ordinal, chunk_sha256, kind, span_ref, content, content_enc FROM catalog_chunks WHERE card_id = ? "
                + "ORDER BY ordinal")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int ordinal = rs.getInt(1);
                    String text = rs.getString(5);
                    if (text == null) {
                        byte[] sealed = rs.getBytes(6);
                        try {
                            text = keyId == null || sealed == null ? null : unsealer.open(card, ordinal, keyId, sealed);
                        } catch (RuntimeException e) {
                            throw new Unopened(card, e);
                        }
                        if (text == null) {
                            throw new Unopened(card, null);
                        }
                    }
                    int start = NumberPairs.spanStart(rs.getString(4));
                    start = start == Integer.MAX_VALUE || start < 0 ? 0 : start;
                    out.add(new Side.Passage(ordinal, rs.getString(2), rs.getString(3), text, start));
                }
            }
        }
        return out;
    }

    private static List<Side.Fact> facts(Connection c, UUID card, List<Side.Passage> passages) throws SQLException {
        // passages by where they start, for placing a fact's span in one
        int[] starts = new int[passages.size()], ends = new int[passages.size()], ordinals = new int[passages.size()];
        List<Side.Passage> byStart = new ArrayList<>(passages);
        byStart.sort(java.util.Comparator.comparingInt(Side.Passage::start).thenComparingInt(Side.Passage::ordinal));
        for (int i = 0; i < byStart.size(); i++) {
            starts[i] = byStart.get(i).start();
            ends[i] = byStart.get(i).start() + byStart.get(i).text().length();
            ordinals[i] = byStart.get(i).ordinal();
        }
        List<Side.Fact> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT tier, ordinal, kind, subject_iri, concept_iri, op, value, value_hi, value_date, unit_ucum, currency, "
                + "as_of, table_ref, span_ref, extractor FROM facts WHERE card_id = ? ORDER BY tier, ordinal")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String span = rs.getString(14);
                    out.add(new Side.Fact(rs.getShort(1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getBigDecimal(7),
                            rs.getBigDecimal(8), rs.getObject(9, java.time.LocalDate.class), rs.getString(10), rs.getString(11),
                            rs.getObject(12, java.time.LocalDate.class), rs.getString(13), span, place(starts, ends, ordinals, NumberPairs.spanStart(span)),
                            rs.getString(15)));
                }
            }
        }
        return out;
    }

    /** The ordinal of the passage a span starting at {@code at} lies in, or null. */
    private static Integer place(int[] starts, int[] ends, int[] ordinals, int at) {
        if (at == Integer.MAX_VALUE) {
            return null;
        }
        int lo = 0, hi = starts.length;
        while (lo < hi) {                                                   // the last passage starting at or before at
            int mid = (lo + hi) >>> 1;
            if (starts[mid] <= at) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        int i = lo - 1;
        return i >= 0 && at < ends[i] ? ordinals[i] : null;
    }

    /**
     * What the triple diff needs of the two sides' terms: which are blank nodes, which predicates are single-valued in both sides' ontologies,
     * and each graph's class (the Edition graph, or a slice's IRI without its card).
     */
    public Terms terms(Connection c, Side a, Side b) throws SQLException {
        Set<Long> ids = new HashSet<>(), graphs = new HashSet<>();
        for (Side s : List.of(a, b)) {
            for (Ref.Quad q : s.quads()) {
                ids.add(q.subject());
                ids.add(q.object());
                graphs.add(q.graph());
            }
        }
        Set<Long> blanks = new HashSet<>();
        if (!ids.isEmpty()) {
            try (PreparedStatement ps = c.prepareStatement("SELECT term_id FROM rdf_terms WHERE kind = 2 AND term_id = ANY (?)")) {
                ps.setArray(1, c.createArrayOf("int8", ids.toArray(new Long[0])));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        blanks.add(rs.getLong(1));
                    }
                }
            }
        }
        Map<Long, String> classes = new HashMap<>();
        if (!graphs.isEmpty()) {
            try (PreparedStatement ps = c.prepareStatement("SELECT graph_id, tier, iri, card_id FROM rdf_graphs WHERE graph_id = ANY (?)")) {
                ps.setArray(1, c.createArrayOf("int8", graphs.toArray(new Long[0])));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String iri = rs.getString(3), cardId = String.valueOf(rs.getObject(4, UUID.class));
                        String cls = "EDITION".equals(rs.getString(2)) ? "edition" : iri.endsWith("/" + cardId) ? iri.substring(0, iri.length() - cardId.length()) : iri;
                        classes.put(rs.getLong(1), cls);
                    }
                }
            }
        }
        Set<String> sa = single.predicates(c, a.ontologyVersions()), sb = single.predicates(c, b.ontologyVersions());
        Set<String> both = new HashSet<>(sa);
        both.retainAll(sb);
        Set<Long> singles = new HashSet<>();
        if (!both.isEmpty()) {
            try (PreparedStatement ps = c.prepareStatement("SELECT term_id FROM rdf_terms WHERE kind = 1 AND lexical = ANY (?)")) {
                ps.setArray(1, c.createArrayOf("text", both.toArray(new String[0])));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        singles.add(rs.getLong(1));
                    }
                }
            }
        }
        return new Known(Set.copyOf(blanks), Set.copyOf(singles), Map.copyOf(classes), !runs(c, a.card()).equals(runs(c, b.card())));
    }

    /** Terms as read for one diff. Immutable. */
    /** The extractor runs that last read the card, one a tier: tier, model card and models.lock. */
    private static Set<String> runs(Connection c, java.util.UUID card) throws SQLException {
        Set<String> out = new HashSet<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT ON (tier) tier, model_card_id, models_lock_sha256 FROM extraction_runs "
                + "WHERE card_id = ? AND tier IN ('T1', 'T2', 'T3') ORDER BY tier, at DESC, run_no DESC")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1) + "|" + rs.getString(2) + "|" + rs.getString(3));
                }
            }
        }
        return out;
    }

    record Known(Set<Long> blanks, Set<Long> singles, Map<Long, String> classes, boolean runsDiffer) implements Terms {
        @Override
        public boolean blank(long term) {
            return blanks.contains(term);
        }

        @Override
        public boolean singleValued(long predicate) {
            return singles.contains(predicate);
        }

        @Override
        public String graphClass(long graph) {
            return classes.getOrDefault(graph, "");
        }
    }
}
