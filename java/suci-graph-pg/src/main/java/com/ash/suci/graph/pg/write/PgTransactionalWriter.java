// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.write;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.pg.BlankNodes;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.model.TermIds;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphPosition;
import com.ash.suci.graph.spi.TransactionalGraphWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.GZIPOutputStream;
import javax.sql.DataSource;
import org.apache.jena.datatypes.TypeMapper;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.riot.out.NodeFmtLib;

/**
 * Writes graph changes into Sūci's own PostgreSQL, on the caller's connection and inside the caller's transaction: the graph, its
 * {@code graph_outbox} row and whatever else the caller writes (the Dock's step row) commit or roll back together. It never commits.
 *
 * <p><b>Each change</b> first claims its {@code graph_outbox} row by {@code change_id}; a change already there was applied, and is skipped.
 * The outbox row is the change's record (N-Quads, gzip): with this provider it is the history of what was applied; callers do not write
 * another.
 *
 * <p><b>Terms</b> are inserted in id order with {@code ON CONFLICT DO NOTHING}, IRIs and blank nodes first, then literals (whose
 * datatype must exist), and then looked up by hash, the authority: a term whose computed id another term already holds (a collision)
 * takes an id from {@code rdf_term_collision_seq}. Writers lock dictionary rows in one global order (kind, then id), so concurrent writers
 * of overlapping terms wait for each other but never deadlock.
 *
 * <p><b>Blank nodes</b> are kept apart per graph: a label is stored behind the graph's hash, so {@code _:b0} in two graphs are two terms.
 */
public final class PgTransactionalWriter implements TransactionalGraphWriter {

    /** The provider's row in {@code graph_positions}. */
    public static final String PROVIDER = "postgres";

    private static final System.Logger LOG = System.getLogger(PgTransactionalWriter.class.getName());

    private final DataSource ds;
    // OutboxOnlyWriter (Sprint 12): the registry and the outbox rows only; the statements live in an external store
    private final boolean registryOnly;

    /** @param ds the catalog's pool, used only by the non-transactional {@link #apply(List, GraphPosition, long)} */
    public PgTransactionalWriter(DataSource ds) {
        this(ds, false);
    }

    PgTransactionalWriter(DataSource ds, boolean registryOnly) {
        this.ds = ds;
        this.registryOnly = registryOnly;
    }

    @Override
    public GraphPosition apply(Connection c, List<GraphChange> changes) {
        long position = 0;
        try {
            if (!registryOnly && changes.stream().anyMatch(ch -> ch instanceof GraphChange.DropGraph)) {
                TermCollector.exclusive(c);                   // before any row lock of the graph store: see TermCollector
            }
            Freed freed = new Freed(registryOnly);
            for (GraphChange ch : changes) {
                position = Math.max(position, one(c, ch, freed));
            }
            if (!freed.ids.isEmpty()) {
                // once for the whole change list (a shred drops all its graphs in one), not once per graph
                TermCollector.collect(c, freed.ids.stream().mapToLong(Long::longValue).sorted().toArray());
            }
        } catch (SQLException e) {
            throw new GraphException(GraphException.Kind.UNAVAILABLE, "The graph change could not be written: " + e.getMessage(), e);
        }
        return new GraphPosition(position);
    }

    /**
     * Applies changes in a transaction of its own (not the catalog's): for tools and rebuilds. The fencing token must not be older than the
     * newest seen; the store's position becomes at least {@code upTo}.
     */
    @Override
    public GraphPosition apply(List<GraphChange> changes, GraphPosition upTo, long fencingToken) {
        try (Connection c = ds.getConnection()) {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO graph_positions (provider, position, fencing_token) VALUES (?, 0, ?) "
                        + "ON CONFLICT (provider) DO UPDATE SET fencing_token = EXCLUDED.fencing_token, updated_at = now() "
                        + "WHERE graph_positions.fencing_token <= EXCLUDED.fencing_token RETURNING position")) {
                    ps.setString(1, PROVIDER);
                    ps.setLong(2, fencingToken);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            throw new GraphException(GraphException.Kind.FENCED, "A newer graph writer holds the lease, so this write is refused.");
                        }
                    }
                }
                GraphPosition reached = apply(c, changes);
                long to = Math.max(reached.value(), upTo == null ? 0 : upTo.value());
                try (PreparedStatement ps = c.prepareStatement("UPDATE graph_positions SET position = GREATEST(position, ?), updated_at = now() "
                        + "WHERE provider = ?")) {
                    ps.setLong(1, to);
                    ps.setString(2, PROVIDER);
                    ps.executeUpdate();
                }
                c.commit();
                return new GraphPosition(to);
            } catch (RuntimeException | SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(auto);
            }
        } catch (SQLException e) {
            throw new GraphException(GraphException.Kind.UNAVAILABLE, "The graph change could not be written: " + e.getMessage(), e);
        }
    }

    /**
     * Places a DOMAIN graph under a Directory node, whose access rules then govern it (an Edition graph is placed by its card). Creates the
     * graph's row if there is none yet; a graph that is not placed is in no subtree, so no subtree scope reads it. The database derives a
     * Domain KG's graph's place from its IRI, so the node given here only counts where the KG allows it.
     */
    public static void place(Connection c, Term.Iri graph, GraphTier tier, CallNumber node) throws SQLException {
        if (tier == GraphTier.EDITION) {
            throw new GraphException(GraphException.Kind.INVALID, "An Edition graph is placed by its card, not by hand.");
        }
        reserved(graph.value());
        refuseShelf(tier);
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO rdf_graphs (iri, tier, ltree_path) VALUES (?, ?, ?::ltree) "
                + "ON CONFLICT (iri) DO UPDATE SET ltree_path = EXCLUDED.ltree_path WHERE rdf_graphs.tier = EXCLUDED.tier RETURNING graph_id")) {
            ps.setString(1, graph.value());
            ps.setString(2, tier.name());
            ps.setString(3, node.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new GraphException(GraphException.Kind.INVALID, "The graph " + graph.value() + " exists with another tier.");
                }
            }
        }
        term(c, graph);
    }

    /**
     * Refuses a SHELF graph (Sprint 13): placed at a node, it would be governed by that node's ACL, a grant by placement. A Shelf's graph is
     * worked out per reader from its member Editions' own graphs, and nothing writes one.
     */
    static void refuseShelf(GraphTier tier) {
        if (tier == GraphTier.SHELF) {
            throw new GraphException(GraphException.Kind.INVALID, "Shelf graphs are not written: a Shelf's graph is its member Editions' own graphs.");
        }
    }

    /** Graph IRIs Sūci gives its own markers (the default graph, an empty scope); no stored graph may take one. */
    public static final String RESERVED_PREFIX = "urn:suci:graph:";

    /** Refuses a graph IRI in Sūci's reserved space: a stored graph named so would be read as a marker. */
    public static void reserved(String graphIri) {
        if (graphIri != null && graphIri.startsWith(RESERVED_PREFIX)) {
            throw new GraphException(GraphException.Kind.INVALID, "Graph IRIs that start with " + RESERVED_PREFIX + " are reserved.");
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------- changes

    /** The terms the dropped statements of one change list used: collected once, at its end. */
    private static final class Freed {
        final Set<Long> ids = new java.util.HashSet<>();
        /** No statements are kept here (an external store holds them): only the registry and the outbox are written. */
        final boolean registryOnly;

        Freed(boolean registryOnly) {
            this.registryOnly = registryOnly;
        }

        void add(long[] used) {
            for (long id : used) {
                ids.add(id);
            }
        }
    }

    private long one(Connection c, GraphChange ch, Freed freed) throws SQLException {
        String kind;
        String graphIri;
        List<Quad> quads;
        switch (ch) {
            case GraphChange.CreateGraph g -> {
                kind = "CREATE_GRAPH";
                graphIri = g.graph().value();
                quads = g.quads();
            }
            case GraphChange.AddQuads a -> {
                kind = "ADD_QUADS";
                graphIri = oneGraph(a.quads(), "add");
                quads = a.quads();
            }
            case GraphChange.RemoveQuads r -> {
                kind = "REMOVE_QUADS";
                graphIri = oneGraph(r.quads(), "remove");
                quads = r.quads();
            }
            case GraphChange.DropGraph d -> {
                kind = "DROP_GRAPH";
                graphIri = d.graph().value();
                quads = List.of();
            }
        }
        if (ch.changeId() == null || ch.changeId().isBlank()) {
            throw new GraphException(GraphException.Kind.INVALID, "A graph change has a change id.");
        }
        reserved(graphIri);
        if (ch instanceof GraphChange.CreateGraph g) {
            refuseShelf(g.tier());                          // before the claim: a refused change leaves nothing in the outbox
        }
        Long position = claim(c, ch.changeId(), kind, graphIri, nquads(quads, ch));
        if (position == null) {
            try (PreparedStatement ps = c.prepareStatement("SELECT position FROM graph_outbox WHERE change_id = ?")) {
                ps.setString(1, ch.changeId());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        }
        switch (ch) {
            case GraphChange.CreateGraph g -> create(c, g, freed);
            case GraphChange.AddQuads a -> add(c, a.quads(), freed.registryOnly);
            case GraphChange.RemoveQuads r -> remove(c, r.quads(), freed.registryOnly);
            case GraphChange.DropGraph d -> drop(c, d.graph(), freed);
        }
        return position;
    }

    /**
     * The one graph a quad change touches. An empty change has no graph to record, and a change across graphs would be recorded in the
     * outbox under one graph only (its shredding and its relay are per graph), so both are refused.
     */
    private static String oneGraph(List<Quad> quads, String verb) {
        if (quads == null || quads.isEmpty()) {
            throw new GraphException(GraphException.Kind.INVALID, "A change to " + verb + " statements needs at least one statement.");
        }
        String graph = quads.getFirst().graph().value();
        for (Quad q : quads) {
            if (!q.graph().value().equals(graph)) {
                throw new GraphException(GraphException.Kind.INVALID, "A change to " + verb + " statements touches one graph only.");
            }
        }
        return graph;
    }

    private static Long claim(Connection c, String changeId, String kind, String graph, byte[] body) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO graph_outbox (change_id, kind, graph_iri, body) VALUES (?, ?, ?, ?) "
                + "ON CONFLICT (change_id) DO NOTHING RETURNING position")) {
            ps.setString(1, changeId);
            ps.setString(2, kind);
            ps.setString(3, graph);
            ps.setBytes(4, body);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private record GraphRow(long id, GraphTier tier, boolean dropped) {
    }

    private static GraphRow graphRow(Connection c, Term.Iri graph) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT graph_id, tier, dropped_at IS NOT NULL FROM rdf_graphs WHERE iri = ? FOR UPDATE")) {
            ps.setString(1, graph.value());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new GraphRow(rs.getLong(1), GraphTier.valueOf(rs.getString(2)), rs.getBoolean(3)) : null;
            }
        }
    }

    private static void create(Connection c, GraphChange.CreateGraph g, Freed freed) throws SQLException {
        GraphRow row = graphRow(c, g.graph());
        Timestamp txFrom;
        long gid;
        if (g.tier() == GraphTier.EDITION) {
            String card = null;
            String path = null;
            txFrom = null;
            try (PreparedStatement ps = c.prepareStatement("SELECT cc.card_id::text, n.ltree_path::text, cc.committed_at FROM catalog_cards cc "
                    + "JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE cc.edition_graph_uri = ?")) {
                ps.setString(1, g.graph().value());
                try (ResultSet rs = ps.executeQuery()) {
                    int n = 0;
                    while (rs.next()) {
                        card = rs.getString(1);
                        path = rs.getString(2);
                        txFrom = rs.getTimestamp(3);
                        n++;
                    }
                    if (n != 1) {
                        throw new GraphException(GraphException.Kind.INVALID, "The Edition graph " + g.graph().value() + " belongs to "
                                + (n == 0 ? "no" : "more than one") + " catalog card.");
                    }
                }
            }
            if (row != null) {
                // the same change id never gets here (its outbox claim fails first): any other write to a live card's graph is refused
                String owner = editionOwner(c, row.id);
                if (owner == null || owner.equals(card) || cardExists(c, owner)) {
                    throw new GraphException(GraphException.Kind.INVALID, "The Edition graph " + g.graph().value() + " exists: it is written once.");
                }
                retireOrphan(c, row.id, owner, g.graph(), freed);
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO rdf_graphs (iri, tier, card_id, ltree_path) VALUES (?, 'EDITION', ?::uuid, "
                    + "?::ltree) RETURNING graph_id")) {
                ps.setString(1, g.graph().value());
                ps.setString(2, card);
                ps.setString(3, path);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    gid = rs.getLong(1);
                }
            }
        } else {
            if (row == null) {
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO rdf_graphs (iri, tier) VALUES (?, ?) RETURNING graph_id")) {
                    ps.setString(1, g.graph().value());
                    ps.setString(2, g.tier().name());
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        gid = rs.getLong(1);
                    }
                }
            } else if (row.tier != g.tier()) {
                throw new GraphException(GraphException.Kind.INVALID, "The graph " + g.graph().value() + " exists with another tier.");
            } else {
                gid = row.id;
                if (row.dropped) {
                    try (PreparedStatement ps = c.prepareStatement("UPDATE rdf_graphs SET dropped_at = NULL WHERE graph_id = ?")) {
                        ps.setLong(1, gid);
                        ps.executeUpdate();
                    }
                }
            }
            txFrom = now(c);
        }
        if (freed.registryOnly) {
            return;
        }
        term(c, g.graph());
        insertQuads(c, gid, g.graph(), g.quads(), txFrom);
    }

    private static String editionOwner(Connection c, long gid) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT card_id::text FROM rdf_graphs WHERE graph_id = ?")) {
            ps.setLong(1, gid);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static boolean cardExists(Connection c, String cardId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM catalog_cards WHERE card_id = ?::uuid")) {
            ps.setString(1, cardId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Moves aside an Edition graph whose catalog card is gone. Cards are never deleted through Sūci, so this happens only when the
     * catalogue was changed underneath it (the lake audit reports that as a cut or a fork); the Edition number is then reused, and the
     * new card's graph must not be blocked by the old one forever. The old row is kept, renamed and dropped, as evidence; its quads go, as
     * a dropped graph's do, and its body stays in the outbox.
     */
    private static void retireOrphan(Connection c, long gid, String owner, Term.Iri graph, Freed freed) throws SQLException {
        if (!freed.registryOnly) {
            // rare (the catalogue changed underneath Sūci): here the exclusive term lock comes after this graph's row lock
            TermCollector.exclusive(c);
            freed.add(TermCollector.deleteStatements(c, gid));
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE rdf_graphs SET iri = iri || '#orphaned-' || graph_id, "
                + "dropped_at = COALESCE(dropped_at, now()) WHERE graph_id = ?")) {
            ps.setLong(1, gid);
            ps.executeUpdate();
        }
        LOG.log(System.Logger.Level.WARNING, "The Edition graph {0} belonged to card {1}, which is no longer in the catalogue; it was moved aside "
                + "so the card now holding that Edition number can be written.", graph.value(), owner);
    }

    private static void add(Connection c, List<Quad> quads, boolean registryOnly) throws SQLException {
        Timestamp now = now(c);
        for (Map.Entry<Term.Iri, List<Quad>> e : byGraph(quads).entrySet()) {
            GraphRow row = graphRow(c, e.getKey());
            if (row == null || row.dropped) {
                throw new GraphException(GraphException.Kind.INVALID, "The graph " + e.getKey().value() + " does not exist: create it first.");
            }
            if (row.tier == GraphTier.EDITION) {
                throw new GraphException(GraphException.Kind.INVALID, "An Edition graph is written once and never changed.");
            }
            if (!registryOnly) {
                insertQuads(c, row.id, e.getKey(), e.getValue(), now);
            }
        }
    }

    private static void remove(Connection c, List<Quad> quads, boolean registryOnly) throws SQLException {
        for (Map.Entry<Term.Iri, List<Quad>> e : byGraph(quads).entrySet()) {
            GraphRow row = graphRow(c, e.getKey());
            if (row == null || row.dropped) {
                continue;
            }
            if (row.tier == GraphTier.EDITION) {
                throw new GraphException(GraphException.Kind.INVALID, "An Edition graph is written once and never changed.");
            }
            if (registryOnly) {
                continue;
            }
            Map<Term, Long> ids = lookup(c, terms(e.getKey(), e.getValue()));
            List<long[]> spo = new ArrayList<>();
            for (Quad q : e.getValue()) {
                Long s = ids.get(scoped(e.getKey(), q.subject()));
                Long p = ids.get(q.predicate());
                Long o = ids.get(scoped(e.getKey(), q.object()));
                if (s != null && p != null && o != null) {
                    spo.add(new long[] {s, p, o});
                }
            }
            if (spo.isEmpty()) {
                continue;
            }
            String match = "g = ? AND tx_to IS NULL AND (s, p, o) IN (SELECT * FROM unnest(?::bigint[], ?::bigint[], ?::bigint[]))";
            // a statement added in this same transaction never existed for anyone else: it is deleted, not closed (tx_to > tx_from)
            for (String sql : List.of("DELETE FROM rdf_quads WHERE tx_from = now() AND " + match,
                    "UPDATE rdf_quads SET tx_to = now() WHERE tx_from < now() AND " + match)) {
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setLong(1, row.id);
                    bindColumns(c, ps, 2, spo);
                    ps.executeUpdate();
                }
            }
        }
    }

    /**
     * Drops a graph; the dictionary terms only it used (a literal may quote a shredded Edition) are collected at the end of the change list
     * ({@link TermCollector}), whose exclusive lock {@link #apply(Connection, List)} took first.
     */
    private static void drop(Connection c, Term.Iri graph, Freed freed) throws SQLException {
        GraphRow row = graphRow(c, graph);
        if (row == null || row.dropped) {
            return;
        }
        if (!freed.registryOnly) {
            freed.add(TermCollector.deleteStatements(c, row.id));
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE rdf_graphs SET dropped_at = now() WHERE graph_id = ?")) {
            ps.setLong(1, row.id);
            ps.executeUpdate();
        }
    }

    private static Map<Term.Iri, List<Quad>> byGraph(List<Quad> quads) {
        Map<Term.Iri, List<Quad>> out = new TreeMap<>(Comparator.comparing(Term.Iri::value));
        for (Quad q : quads) {
            out.computeIfAbsent(q.graph(), k -> new ArrayList<>()).add(q);
        }
        return out;
    }

    private static Timestamp now(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT now()"); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getTimestamp(1);
        }
    }

    // --------------------------------------------------------------------------------------------------------------------------- quads

    private static void insertQuads(Connection c, long gid, Term.Iri graph, List<Quad> quads, Timestamp txFrom) throws SQLException {
        if (quads.isEmpty()) {
            return;
        }
        Map<Term, Long> ids = ensure(c, terms(graph, quads));
        Set<List<Long>> rows = new java.util.TreeSet<>(Comparator.<List<Long>, Long>comparing(r -> r.get(0)).thenComparing(r -> r.get(1))
                .thenComparing(r -> r.get(2)));
        for (Quad q : quads) {
            rows.add(List.of(ids.get(scoped(graph, q.subject())), ids.get(q.predicate()), ids.get(scoped(graph, q.object()))));
        }
        List<long[]> spo = rows.stream().map(r -> new long[] {r.get(0), r.get(1), r.get(2)}).toList();
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO rdf_quads (g, s, p, o, tx_from) SELECT ?, u.s, u.p, u.o, ? "
                + "FROM unnest(?::bigint[], ?::bigint[], ?::bigint[]) AS u(s, p, o) ON CONFLICT (g, s, p, o) WHERE tx_to IS NULL DO NOTHING")) {
            ps.setLong(1, gid);
            ps.setTimestamp(2, txFrom);
            bindColumns(c, ps, 3, spo);
            ps.executeUpdate();
        }
    }

    private static void bindColumns(Connection c, PreparedStatement ps, int first, List<long[]> spo) throws SQLException {
        for (int k = 0; k < 3; k++) {
            Long[] col = new Long[spo.size()];
            for (int i = 0; i < col.length; i++) {
                col[i] = spo.get(i)[k];
            }
            ps.setArray(first + k, c.createArrayOf("bigint", col));
        }
    }

    /** The terms of these quads (blank nodes scoped to the graph), with each literal's datatype. */
    private static Set<Term> terms(Term.Iri graph, List<Quad> quads) {
        Set<Term> out = new LinkedHashSet<>();
        for (Quad q : quads) {
            if (!q.graph().equals(graph)) {
                throw new GraphException(GraphException.Kind.INVALID, "A quad in " + q.graph().value() + " was given for " + graph.value() + ".");
            }
            for (Term t : List.of(scoped(graph, q.subject()), q.predicate(), scoped(graph, q.object()))) {
                if (t instanceof Term.QuotedTriple) {
                    throw new GraphException(GraphException.Kind.UNSUPPORTED, "Quoted triples (RDF-star) are not supported by this graph store.");
                }
                out.add(t);
                if (t instanceof Term.Literal l) {
                    out.add(l.datatype());
                }
            }
        }
        return out;
    }

    /** A blank node as stored: its label behind its graph's hash ({@link BlankNodes}), so graphs never share one. */
    static Term scoped(Term.Iri graph, Term t) {
        if (!(t instanceof Term.BlankNode b)) {
            return t;
        }
        String label = BlankNodes.scoped(BlankNodes.prefix(graph.value()), b.label());
        return label.equals(b.label()) ? b : new Term.BlankNode(label);
    }

    // --------------------------------------------------------------------------------------------------------------------------- terms

    private static void term(Connection c, Term.Iri iri) throws SQLException {
        ensure(c, Set.of(iri));
    }

    /** The ids of these terms, inserting the missing ones: IRIs and blank nodes first, then literals; each batch in id order. */
    static Map<Term, Long> ensure(Connection c, Set<Term> terms) throws SQLException {
        Map<Term, Long> ids = new HashMap<>();
        if (!terms.isEmpty()) {
            TermCollector.share(c);                       // a term found here must still be there when this transaction's statements land
        }
        List<Term> nodes = terms.stream().filter(t -> !(t instanceof Term.Literal)).toList();
        List<Term> literals = terms.stream().filter(t -> t instanceof Term.Literal).toList();
        insertBatch(c, nodes, ids);
        insertBatch(c, literals, ids);
        return ids;
    }

    private record Row(Term term, long id, String hash, short kind, String lexical, Term.Iri datatype, String lang) {
    }

    private static void insertBatch(Connection c, List<Term> terms, Map<Term, Long> ids) throws SQLException {
        if (terms.isEmpty()) {
            return;
        }
        List<Row> rows = new ArrayList<>();
        for (Term t : terms) {
            TermIds.Key k = TermIds.key(t);
            switch (t) {
                case Term.Iri i -> rows.add(new Row(t, k.id(), hex(k.hash()), TermIds.IRI, checked(i.value()), null, null));
                case Term.BlankNode b -> rows.add(new Row(t, k.id(), hex(k.hash()), TermIds.BLANK, checked(b.label()), null, null));
                case Term.Literal l -> rows.add(new Row(t, k.id(), hex(k.hash()), TermIds.LITERAL, checked(l.lexical()), l.datatype(),
                        l.lang() == null ? null : checked(l.lang())));
                case Term.QuotedTriple q -> throw new GraphException(GraphException.Kind.UNSUPPORTED,
                        "Quoted triples (RDF-star) are not supported by this graph store.");
            }
        }
        rows.sort(Comparator.comparingLong(Row::id).thenComparing(Row::hash));
        insert(c, rows, rows.stream().map(Row::id).toList(), ids);
        Map<String, Long> found = byHash(c, rows.stream().map(Row::hash).toList());
        List<Row> collided = new ArrayList<>();
        for (Row r : rows) {
            Long id = found.get(r.hash);
            if (id == null) {
                collided.add(r);
            } else {
                ids.put(r.term, id);
            }
        }
        // another term holds the computed id: the hash decides, and the newcomer takes an id from the negative range
        for (Row r : collided) {
            long id;
            try (PreparedStatement ps = c.prepareStatement("SELECT nextval('rdf_term_collision_seq')"); ResultSet rs = ps.executeQuery()) {
                rs.next();
                id = rs.getLong(1);
            }
            insert(c, List.of(r), List.of(id), ids);
            Long got = byHash(c, List.of(r.hash)).get(r.hash);
            if (got == null) {
                throw new GraphException(GraphException.Kind.UNAVAILABLE, "A term could not be added to the dictionary.");
            }
            ids.put(r.term, got);
        }
    }

    private static void insert(Connection c, List<Row> rows, List<Long> idOf, Map<Term, Long> ids) throws SQLException {
        int n = rows.size();
        Long[] id = new Long[n];
        Short[] kind = new Short[n];
        String[] lex = new String[n];
        Long[] dt = new Long[n];
        String[] lang = new String[n];
        String[] hash = new String[n];
        for (int i = 0; i < n; i++) {
            Row r = rows.get(i);
            id[i] = idOf.get(i);
            kind[i] = r.kind;
            lex[i] = r.lexical;
            dt[i] = r.datatype == null ? null : ids.get(r.datatype);
            if (r.datatype != null && dt[i] == null) {
                throw new IllegalStateException("datatype inserted after its literal");
            }
            lang[i] = r.lang;
            hash[i] = r.hash;
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO rdf_terms (term_id, kind, lexical, datatype_id, lang, term_hash) "
                + "SELECT u.id, u.kind, u.lex, u.dt, u.lang, decode(u.h, 'hex') FROM unnest(?::bigint[], ?::smallint[], ?::text[], ?::bigint[], "
                + "?::text[], ?::text[]) WITH ORDINALITY AS u(id, kind, lex, dt, lang, h, n) ORDER BY u.n ON CONFLICT DO NOTHING")) {
            ps.setArray(1, c.createArrayOf("bigint", id));
            ps.setArray(2, c.createArrayOf("smallint", kind));
            ps.setArray(3, c.createArrayOf("text", lex));
            ps.setArray(4, c.createArrayOf("bigint", dt));
            ps.setArray(5, c.createArrayOf("text", lang));
            ps.setArray(6, c.createArrayOf("text", hash));
            ps.executeUpdate();
        }
    }

    private static Map<String, Long> byHash(Connection c, List<String> hashes) throws SQLException {
        Map<String, Long> out = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT encode(term_hash, 'hex'), term_id FROM rdf_terms "
                + "WHERE term_hash = ANY(SELECT decode(h, 'hex') FROM unnest(?::text[]) h)")) {
            ps.setArray(1, c.createArrayOf("text", hashes.toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString(1), rs.getLong(2));
                }
            }
        }
        return out;
    }

    /** The ids of terms already in the dictionary (none inserted). */
    private static Map<Term, Long> lookup(Connection c, Set<Term> terms) throws SQLException {
        Map<String, Term> byHash = new LinkedHashMap<>();
        for (Term t : terms) {
            byHash.put(hex(TermIds.hash(t)), t);
        }
        Map<Term, Long> out = new HashMap<>();
        byHash(c, List.copyOf(byHash.keySet())).forEach((h, id) -> out.put(byHash.get(h), id));
        return out;
    }

    private static String hex(byte[] b) {
        return HexFormat.of().formatHex(b);
    }

    private static String checked(String s) {
        if (s.indexOf('\0') >= 0) {
            throw new GraphException(GraphException.Kind.INVALID, "A term holds a NUL character, which cannot be stored.");
        }
        return s;
    }

    // ------------------------------------------------------------------------------------------------------------------------- outbox

    /**
     * The outbox body: the change as N-Quads, gzip-compressed; a dropped graph carries only {@code # drop: reason}. The same bytes as the
     * relay's {@code OutboxBodies.encode} (suci-app), which decodes them.
     */
    static byte[] nquads(List<Quad> quads, GraphChange ch) {
        StringBuilder sb = new StringBuilder();
        if (ch instanceof GraphChange.DropGraph d) {
            sb.append("# drop: ").append(d.reason() == null ? "" : d.reason().replace('\n', ' ')).append('\n');
        }
        for (Quad q : quads) {
            sb.append(NodeFmtLib.strNT(node(q.subject()))).append(' ').append(NodeFmtLib.strNT(NodeFactory.createURI(q.predicate().value())))
                    .append(' ').append(NodeFmtLib.strNT(node(q.object()))).append(' ').append(NodeFmtLib.strNT(NodeFactory.createURI(q.graph().value())))
                    .append(" .\n");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream z = new GZIPOutputStream(out)) {
            z.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }

    private static Node node(Term t) {
        return switch (t) {
            case Term.Iri i -> NodeFactory.createURI(i.value());
            case Term.BlankNode b -> NodeFactory.createBlankNode(b.label());
            case Term.Literal l -> l.lang() != null ? NodeFactory.createLiteralLang(l.lexical(), l.lang())
                    : NodeFactory.createLiteralDT(l.lexical(), TypeMapper.getInstance().getSafeTypeByName(l.datatype().value()));
            case Term.QuotedTriple q -> throw new GraphException(GraphException.Kind.UNSUPPORTED,
                    "Quoted triples (RDF-star) are not supported by this graph store.");
        };
    }
}
