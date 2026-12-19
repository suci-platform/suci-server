// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.instant;
import static com.ash.suci.persistence.PgAccessControl.ts;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AsOf;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * Ontology Editions and their bindings to nodes (Sprint 7, F-ONT). An Edition is kept as published, never changed: publishing the same
 * Edition again (the same bytes) answers with the one already kept, and another bundle under the same {@code versionIri} is refused. A binding says
 * which Edition of an ontology applies at a node and below it; bindings add up down the tree, and for one ontology the nearest binding
 * (the node's own, else its closest ancestor's) wins. Bindings are bitemporal: a change closes the row in transaction time and records
 * what holds from then on, so every earlier answer can be given again ({@code validAt}, {@code knownAt}). Every change bumps the
 * {@code ontology} cache epoch.
 */
public final class PgOntologies {

    /** An ontology Edition. In lists the three texts are null. */
    public record Edition(String versionIri, String ontologyIri, String version, String title, String linkml, String owl, String shacl,
            String linkmlSha256, String owlSha256, String shaclSha256, String bundleSha256, String compiler, byte[] signature, String signingKeyId,
            String signedManifest, String publishedBy, Instant publishedAt) {

        /** The same Edition: the same bundle, byte for byte (the compiler's output is byte-identical on every run). */
        boolean sameBundle(Edition o) {
            return bundleSha256.equals(o.bundleSha256);
        }
    }

    /** What publishing did: {@code created} false when the same Edition was already kept. */
    public record Published(Edition edition, boolean created) {
    }

    /** A binding of an ontology Edition at a node ({@code from}). */
    public record Binding(UUID id, String ontologyIri, String versionIri, Instant validFrom, Instant validTo, String boundBy, Instant boundAt,
            CallNumber from) {
    }

    /** A node's bindings: its own, the nearest ancestor's per ontology, and the result (nearest wins), each in ontology order. */
    public record View(CallNumber node, List<Binding> direct, List<Binding> inherited, List<Binding> effective) {
    }

    /** What a change at a node would reach: the nodes, Volumes and Editions under it whose effective binding it decides. */
    public record Impact(int nodes, int volumes, long editions, List<CallNumber> shadowedBelow) {
    }

    /** The same versionIri was published with other content. */
    public static final class Conflict extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        public Conflict(String message) {
            super(message);
        }
    }

    /** A change refused as asked (e.g. a binding dated in the future). */
    public static final class Refused extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        public Refused(String message) {
            super(message);
        }
    }

    /** Something named is not there (a node, an Edition, a binding). */
    public static final class NotFound extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        public NotFound(String message) {
            super(message);
        }
    }

    private static final String EDITION = "SELECT version_iri, ontology_iri, version, title, %s, linkml_sha256, owl_sha256, shacl_sha256, bundle_sha256, "
            + "compiler::text, signature, signing_key_id, signed_manifest, published_by, published_at FROM ontology_editions ";

    private static final String BINDING = "SELECT b.binding_id, b.ontology_iri, b.version_iri, b.valid_from, b.valid_to, b.bound_by, b.bound_at, n.call_number "
            + "FROM ontology_bindings b JOIN library_nodes n ON n.node_id = b.node_id ";

    private final DataSource ds;

    public PgOntologies(DataSource ds) {
        this.ds = ds;
    }

    // ------------------------------------------------------------------------------------------------------------------------ Editions

    /**
     * Keeps a new Edition. The same content under its versionIri again answers with the Edition already kept ({@code created} false);
     * other content under it is a {@link Conflict}.
     */
    public Published publish(Edition e) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                int n;
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO ontology_editions (version_iri, ontology_iri, version, title, linkml, owl, shacl, "
                        + "linkml_sha256, owl_sha256, shacl_sha256, bundle_sha256, compiler, signature, signing_key_id, signed_manifest, published_by, published_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?) ON CONFLICT (version_iri) DO NOTHING")) {
                    set(ps, e.versionIri(), e.ontologyIri(), e.version(), e.title(), e.linkml(), e.owl(), e.shacl(), e.linkmlSha256(), e.owlSha256(),
                            e.shaclSha256(), e.bundleSha256(), e.compiler() == null ? "{}" : e.compiler(), e.signature(), e.signingKeyId(), e.signedManifest(),
                            e.publishedBy(), ts(e.publishedAt()));
                    n = ps.executeUpdate();
                }
                if (n == 1) {
                    epoch(c);
                    c.commit();
                    return new Published(edition(c, e.versionIri(), true).orElseThrow(), true);
                }
                Edition kept = edition(c, e.versionIri(), true).orElseThrow();
                c.commit();
                if (!kept.sameBundle(e)) {
                    throw new Conflict(e.versionIri() + " was published already with another bundle; publish a new version instead.");
                }
                return new Published(kept, false);
            } catch (SQLException | RuntimeException x) {
                c.rollback();
                throw x;
            }
        } catch (SQLException x) {
            throw new IllegalStateException("cannot keep the ontology Edition: " + x.getMessage(), x);
        }
    }

    /** One Edition, with its texts. */
    public Optional<Edition> edition(String versionIri) {
        try (Connection c = ds.getConnection()) {
            return edition(c, versionIri, true);
        } catch (SQLException x) {
            throw new IllegalStateException(x.getMessage(), x);
        }
    }

    /** Every Edition without its texts, newest first. */
    public List<Edition> editions() {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(EDITION.formatted("NULL, NULL, NULL")
                + "ORDER BY published_at DESC, version_iri")) {
            return editions(ps);
        } catch (SQLException x) {
            throw new IllegalStateException(x.getMessage(), x);
        }
    }

    private static Optional<Edition> edition(Connection c, String versionIri, boolean texts) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(EDITION.formatted(texts ? "linkml, owl, shacl" : "NULL, NULL, NULL") + "WHERE version_iri = ?")) {
            set(ps, versionIri);
            List<Edition> one = editions(ps);
            return one.isEmpty() ? Optional.empty() : Optional.of(one.getFirst());
        }
    }

    private static List<Edition> editions(PreparedStatement ps) throws SQLException {
        List<Edition> out = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new Edition(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7),
                        rs.getString(8), rs.getString(9), rs.getString(10), rs.getString(11), rs.getString(12), rs.getBytes(13), rs.getString(14),
                        rs.getString(15), rs.getString(16), instant(rs, 17)));
            }
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------------------------------ bindings

    /** The bindings at and above a node now, by the database's clock (so a read right after a change sees it). */
    public View view(CallNumber node) {
        return view(node, null);
    }

    /** The bindings at and above a node as they stood at {@code asOf} (null: now, by the database's clock). */
    public View view(CallNumber node, AsOf asOf) {
        return asOf == null ? view(node, null, null) : view(node, asOf.validAt(), asOf.knownAt());
    }

    /** The bindings at and above a node valid at {@code validAt} as recorded by {@code knownAt}; either null: now, by the database's clock. */
    public View view(CallNumber node, Instant validAt, Instant knownAt) {
        List<Binding> path;
        try (Connection c = ds.getConnection()) {
            Instant now = validAt == null || knownAt == null ? clock(c) : null;
            AsOf at = new AsOf(validAt == null ? now : validAt, knownAt == null ? now : knownAt);
            try (PreparedStatement ps = c.prepareStatement(BINDING + "WHERE n.ltree_path @> ?::ltree "
                    + "AND b.valid_from <= ? AND (b.valid_to IS NULL OR b.valid_to > ?) AND b.tx_from <= ? AND (b.tx_to IS NULL OR b.tx_to > ?) "
                    + "ORDER BY nlevel(n.ltree_path) DESC, b.ontology_iri")) {
                set(ps, node.ltree(), ts(at.validAt()), ts(at.validAt()), ts(at.knownAt()), ts(at.knownAt()));
                path = bindings(ps);
            }
        } catch (SQLException x) {
            throw new IllegalStateException("cannot read ontology bindings: " + x.getMessage(), x);
        }
        List<Binding> direct = new ArrayList<>();
        Map<String, Binding> inherited = new LinkedHashMap<>(), effective = new LinkedHashMap<>();
        for (Binding b : path) {                                            // nearest first: the first per ontology wins
            if (b.from().equals(node)) {
                direct.add(b);
            } else {
                inherited.putIfAbsent(b.ontologyIri(), b);
            }
            effective.putIfAbsent(b.ontologyIri(), b);
        }
        return new View(node, direct, sorted(inherited), sorted(effective));
    }

    private static List<Binding> sorted(Map<String, Binding> m) {
        return m.values().stream().sorted(java.util.Comparator.comparing(Binding::ontologyIri)).toList();
    }

    /**
     * Binds {@code versionIri} (a published Edition of {@code ontologyIri}) at {@code node} from {@code validFrom} (null: now; never in the
     * future). The node's binding for that ontology is closed (its row ends in transaction time; what held before {@code validFrom} is
     * recorded again with that end), never updated.
     */
    public Binding bind(CallNumber node, String ontologyIri, String versionIri, Instant validFrom, String by) {
        return change(node, ontologyIri, (c, t) -> {
            if (validFrom != null && validFrom.isAfter(t)) {
                throw new Refused("validFrom may not be in the future: a binding holds from now or from a past date.");
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM ontology_editions WHERE version_iri = ? AND ontology_iri = ?")) {
                set(ps, versionIri, ontologyIri);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new NotFound("there is no published Edition " + versionIri + " of " + ontologyIri);
                    }
                }
            }
            Instant from = validFrom == null ? t : validFrom;
            UUID nodeId = nodeId(c, node);
            close(c, t, nodeId, ontologyIri, from);
            UUID id;
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO ontology_bindings (node_id, ontology_iri, version_iri, bound_by, bound_at, "
                    + "valid_from, tx_from) VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING binding_id")) {
                set(ps, nodeId, ontologyIri, versionIri, by, ts(t), ts(from), ts(t));
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    id = rs.getObject(1, UUID.class);
                }
            }
            try (PreparedStatement ps = c.prepareStatement(BINDING + "WHERE b.binding_id = ?")) {
                set(ps, id);
                return bindings(ps).getFirst();
            }
        });
    }

    /** Ends the node's binding for {@code ontologyIri} now; {@link NotFound} when it has none in force. */
    public void unbind(CallNumber node, String ontologyIri) {
        change(node, ontologyIri, (c, t) -> {
            if (close(c, t, nodeId(c, node), ontologyIri, t) == 0) {
                throw new NotFound(node + " has no binding of " + ontologyIri);
            }
            return null;
        });
    }

    /**
     * Closes the node's rows for the ontology that are in force at or after {@code from}: each is ended in transaction time at {@code t},
     * and the part before {@code from}, if any, recorded again with {@code valid_to = from}. Answers how many rows were in force at {@code t}.
     */
    private static int close(Connection c, Instant t, UUID nodeId, String ontologyIri, Instant from) throws SQLException {
        int current;
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM ontology_bindings b WHERE b.node_id = ? AND b.ontology_iri = ? "
                + "AND b.tx_to IS NULL AND b.valid_from <= ? AND (b.valid_to IS NULL OR b.valid_to > ?)")) {
            set(ps, nodeId, ontologyIri, ts(t), ts(t));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                current = rs.getInt(1);
            }
        }
        try (PreparedStatement ps = c.prepareStatement("WITH old AS (UPDATE ontology_bindings SET tx_to = ? WHERE node_id = ? AND ontology_iri = ? "
                + "AND tx_to IS NULL AND (valid_to IS NULL OR valid_to > ?) RETURNING *) "
                + "INSERT INTO ontology_bindings (node_id, ontology_iri, version_iri, bound_by, bound_at, valid_from, valid_to, tx_from) "
                + "SELECT node_id, ontology_iri, version_iri, bound_by, bound_at, valid_from, ?, ? FROM old WHERE valid_from < ?")) {
            set(ps, ts(t), nodeId, ontologyIri, ts(from), ts(from), ts(t), ts(from));
            ps.executeUpdate();
        }
        return current;
    }

    /**
     * What a change of the node's binding for {@code ontologyIri} would reach, now: the node and every node under it that has no binding of
     * its own for that ontology between (those keep theirs: {@code shadowedBelow}, nearest the node first), with their Volumes and Editions.
     * With {@code principal}, only nodes that principal may see are counted or named (a count never includes a node it hides); null: all.
     */
    public Impact impact(CallNumber node, String ontologyIri, String principal) {
        return impactSeenBy(node, ontologyIri, principal == null ? null : List.of(principal));
    }

    /** As {@link #impact(CallNumber, String, String)}, counting only nodes every one of {@code principals} may see (null: all of them). */
    public Impact impactSeenBy(CallNumber node, String ontologyIri, List<String> principals) {
        String own = "SELECT x.ltree_path FROM ontology_bindings b JOIN library_nodes x ON x.node_id = b.node_id WHERE b.ontology_iri = ? "
                + "AND b.tx_to IS NULL AND b.valid_from <= ? AND (b.valid_to IS NULL OR b.valid_to > ?) AND x.ltree_path <@ ?::ltree AND x.ltree_path <> ?::ltree";
        try (Connection c = ds.getConnection()) {
            nodeId(c, node);
            Instant t = clock(c);
            String seenN = principals == null ? "" : principals.isEmpty() ? " AND false" : "";
            String seenM = seenN;
            List<Object> reachArgs = new ArrayList<>();
            if (principals != null) {
                for (String principal : principals) {
                    java.sql.Array ids = PgStacks.ids(c, principal);
                    seenN += " AND " + PgStacks.REACH.formatted("n.ltree_path");
                    seenM += " AND " + PgStacks.REACH.formatted("m.ltree_path");
                    reachArgs.addAll(List.of(ids, ids, ids));
                }
            }
            Object[] reach = reachArgs.toArray();
            List<CallNumber> shadowed = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT n.call_number FROM library_nodes n WHERE n.ltree_path IN (" + own + ")" + seenN
                    + " ORDER BY nlevel(n.ltree_path), n.call_number")) {
                set(ps, concat(new Object[] {ontologyIri, ts(t), ts(t), node.ltree(), node.ltree()}, reach));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        shadowed.add(CallNumber.parse(rs.getString(1)));
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT count(*), count(*) FILTER (WHERE m.node_type = 'VOLUME'), "
                    + "COALESCE(sum((SELECT count(*) FROM catalog_cards cc WHERE cc.volume_node_id = m.node_id)), 0) FROM library_nodes m "
                    + "WHERE m.ltree_path <@ ?::ltree AND NOT EXISTS (SELECT 1 FROM (" + own + ") s WHERE m.ltree_path <@ s.ltree_path)" + seenM)) {
                set(ps, concat(new Object[] {node.ltree(), ontologyIri, ts(t), ts(t), node.ltree(), node.ltree()}, reach));
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return new Impact(rs.getInt(1), rs.getInt(2), rs.getLong(3), shadowed);
                }
            }
        } catch (SQLException x) {
            throw new IllegalStateException("cannot read ontology bindings: " + x.getMessage(), x);
        }
    }

    private static Object[] concat(Object[] a, Object[] b) {
        Object[] out = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /** The database's clock, now (not the transaction's start). */
    private static Instant clock(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT clock_timestamp()"); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return instant(rs, 1);
        }
    }

    private interface Work<T> {
        T run(Connection c, Instant t) throws SQLException;
    }

    /**
     * One change of a node's binding, alone for that node and ontology, with the cache epoch bumped in the same transaction. Its
     * transaction time {@code t} is the database's clock read once the lock is held, so a change that waited for another is after it.
     */
    private <T> T change(CallNumber node, String ontologyIri, Work<T> work) {
        Objects.requireNonNull(ontologyIri, "ontologyIri");
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended('suci-ontology-binding:' || ? || ' ' || ?, 0))")) {
                    set(ps, node.toString(), ontologyIri);
                    ps.execute();
                }
                T out = work.run(c, clock(c));
                epoch(c);
                c.commit();
                return out;
            } catch (SQLException | RuntimeException x) {
                c.rollback();
                throw x;
            }
        } catch (SQLException x) {
            throw new IllegalStateException("cannot change ontology bindings: " + x.getMessage(), x);
        }
    }

    private static UUID nodeId(Connection c, CallNumber node) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT node_id FROM library_nodes WHERE call_number = ?")) {
            set(ps, node.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new NotFound("there is no node " + node);
                }
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private static void epoch(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT bump_epoch('ontology')")) {
            ps.execute();
        }
    }

    private static void set(PreparedStatement ps, Object... args) throws SQLException {
        PgAccessControl.bind(ps, args);
    }

    private static List<Binding> bindings(PreparedStatement ps) throws SQLException {
        List<Binding> out = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new Binding(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), instant(rs, 4), instant(rs, 5), rs.getString(6),
                        instant(rs, 7), CallNumber.parse(rs.getString(8))));
            }
        }
        return out;
    }
}
