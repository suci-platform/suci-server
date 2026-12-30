// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.CardScope;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.diff.Counts;
import com.ash.suci.diff.DiffItem;
import com.ash.suci.diff.Ref;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.model.TermIds;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * A small Library for the ripple tests. Risk holds the policies (stack Pol), Ops the procedures (stack Proc), Wall a desk behind a wall (stack
 * Desk). pub, owen and the group procs (olga is in it) read Risk and Ops; cara reads Risk and curates Ops; wally reads and curates Wall only;
 * ann and bob read Risk; audra reads nothing and holds ripple.oversee in the tests' readers. Volumes are made per scenario.
 */
final class RippleWorld {

    static final CallNumber BANK = CallNumber.parse("o=Bank"), RISK = CallNumber.parse("ou=Risk,o=Bank"), OPS = CallNumber.parse("ou=Ops,o=Bank"),
            WALL = CallNumber.parse("ou=Wall,o=Bank"), POLS = CallNumber.parse("ou=Pol,ou=Risk,o=Bank"), PROCS = CallNumber.parse("ou=Proc,ou=Ops,o=Bank"),
            DESK = CallNumber.parse("ou=Desk,ou=Wall,o=Bank");
    static final String VAR = "urn:concept:var", DESK_SUBJECT = "urn:subject:desk";
    private static final Instant SINCE = Instant.parse("2020-01-01T00:00:00Z");

    final DataSource ds;
    final AccessControl access;
    private final PgDirectory dir;

    RippleWorld(DataSource ds) throws SQLException {
        this.ds = ds;
        this.access = new PgAccessControl(ds);
        this.dir = new PgDirectory(ds);
        dir.add(BANK, NodeType.LIBRARY, "Bank");
        dir.add(RISK, NodeType.WING, "Risk");
        dir.add(OPS, NodeType.WING, "Ops");
        dir.add(WALL, NodeType.WING, "Wall");
        dir.add(POLS, NodeType.STACK, "Pol");
        dir.add(PROCS, NodeType.STACK, "Proc");
        dir.add(DESK, NodeType.STACK, "Desk");
        exec("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
        exec("INSERT INTO principals (principal_id, kind, display_name) VALUES ('pub', 'USER', 'Pub'), ('owen', 'USER', 'Owen'), ('olga', 'USER', 'Olga'), "
                + "('procs', 'GROUP', 'Procedures'), ('wally', 'USER', 'Wally'), ('cara', 'USER', 'Cara'), ('ann', 'USER', 'Ann'), ('bob', 'USER', 'Bob'), "
                + "('audra', 'USER', 'Audra'), ('system', 'SERVICE', 'System')");
        exec("INSERT INTO group_members (group_id, member_id) VALUES ('procs', 'olga')");
        exec("INSERT INTO key_rings (ring_id, provider, master_ref, scope_path, created_by) VALUES ('r', 'LOCAL', 'k', 'Bank', 'test')");
        for (String p : List.of("pub", "owen", "procs", "cara", "ann", "bob")) {
            grant(RISK, p, Permission.READ);
        }
        for (String p : List.of("pub", "owen", "procs")) {
            grant(OPS, p, Permission.READ);
        }
        grant(OPS, "cara", Permission.CURATE);
        grant(WALL, "wally", Permission.CURATE);
    }

    void grant(CallNumber node, String principal, Permission permission) {
        access.grant(AclEntry.of(node, principal, permission, Effect.ALLOW, SINCE, "test", "test"));
    }

    /** A reader as the API would build one now; {@code oversee} for ripple.oversee. task.work is held wherever the reader reads. */
    Reader reader(String principal, boolean oversee) {
        CardScope read = access.scope(principal, Permission.READ, AsOf.now()), curate = access.scope(principal, Permission.CURATE, AsOf.now());
        Set<String> groups = new HashSet<>(read.identities());
        groups.remove(principal);
        return new Reader(principal, false, groups, Scope.of(read), Scope.of(curate), Scope.of(read), oversee);
    }

    /** A Volume under the stack. */
    CallNumber volume(CallNumber stack, String name) {
        CallNumber v = stack.child("cn", name);
        dir.add(v, NodeType.VOLUME, name);
        return v;
    }

    UUID node(CallNumber cn) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT node_id FROM library_nodes WHERE ltree_path = ?::ltree")) {
            ps.setString(1, cn.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getObject(1, UUID.class);
            }
        }
    }

    static String editionIri(CallNumber vol, int v) {
        return "urn:dn:" + vol + "@" + v;
    }

    /** A committed Edition, not yet published. */
    UUID card(CallNumber vol, int v) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, "
                + "sha256, signature, signing_key_id, signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri) "
                + "VALUES (?, ?, ?, repeat('a', 64), '\\x00', 'sk-test', '{}', 'NONE', 'delta', 's', ?) RETURNING card_id")) {
            ps.setObject(1, node(vol));
            ps.setInt(2, v);
            ps.setString(3, "v=" + v + "," + vol);
            ps.setString(4, editionIri(vol, v));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getObject(1, UUID.class);
            }
        }
    }

    void event(UUID card, String kind) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO edition_events (card_id, kind, actor) VALUES (?, ?, 'test')")) {
            ps.setObject(1, card);
            ps.setString(2, kind);
            ps.executeUpdate();
        }
    }

    void publish(UUID card) throws SQLException {
        event(card, "PUBLISHED");
    }

    /** A shred as PgEditionKeys.eraseDerived ends one: the event, then the ripple's own forgetting, in one transaction. */
    void shred(UUID card) throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO edition_events (card_id, kind, actor) VALUES (?, 'SHREDDED', 'test')")) {
                ps.setObject(1, card);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT ripple_forget(ARRAY[?::uuid])")) {
                ps.setObject(1, card);
                ps.executeQuery().close();
            }
            c.commit();
            c.setAutoCommit(true);
        }
    }

    /** A LIMIT fact: {@code value} a decimal, {@code subject} may be null. */
    void fact(UUID card, int tier, int ordinal, String concept, String subject, String value, String currency) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO facts (card_id, tier, ordinal, kind, subject_iri, concept_iri, "
                + "op, value, value_text, currency, span_ref, extractor) VALUES (?, ?, ?, 'LIMIT', ?, ?, '<=', ?::numeric, 'x', ?, 'char=0,1', 't1')")) {
            ps.setObject(1, card);
            ps.setInt(2, tier);
            ps.setInt(3, ordinal);
            ps.setString(4, subject);
            ps.setString(5, concept);
            ps.setString(6, value);
            ps.setString(7, currency);
            ps.executeUpdate();
        }
    }

    /** The Edition graph of a card. */
    long graph(UUID card, CallNumber vol, int v) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO rdf_graphs (iri, tier, card_id, ltree_path) "
                + "VALUES (?, 'EDITION', ?, ?::ltree) RETURNING graph_id")) {
            ps.setString(1, editionIri(vol, v));
            ps.setObject(2, card);
            ps.setString(3, vol.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    /** An IRI term, by its computed id. */
    long iri(String iri) throws SQLException {
        Term.Iri t = new Term.Iri(iri);
        long id = TermIds.id(t);
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO rdf_terms (term_id, kind, lexical, term_hash) "
                + "VALUES (?, 1, ?, ?) ON CONFLICT DO NOTHING")) {
            ps.setLong(1, id);
            ps.setString(2, iri);
            ps.setBytes(3, TermIds.hash(t));
            ps.executeUpdate();
        }
        return id;
    }

    void quad(long g, long s, long p, long o) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO rdf_quads (g, s, p, o) VALUES (?, ?, ?, ?)")) {
            ps.setLong(1, g);
            ps.setLong(2, s);
            ps.setLong(3, p);
            ps.setLong(4, o);
            ps.executeUpdate();
        }
    }

    /** A passage of a card, by the hash of its text. */
    void chunk(UUID card, int ordinal, String sha) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_chunks (card_id, card_no, ordinal, kind, lang, heading, "
                + "span_ref, words, chunk_sha256, chunker_version, content) SELECT card_id, card_no, ?, 'TEXT', 'en', '', 'char=0,1', 1, ?, 'c1', 'x' "
                + "FROM catalog_cards WHERE card_id = ?")) {
            ps.setInt(1, ordinal);
            ps.setString(2, sha);
            ps.setObject(3, card);
            ps.executeUpdate();
        }
    }

    /** The card's passages are all written (what the ripple waits for before it compares answers). */
    void chunked(UUID card) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO chunk_state (card_id, version, passages) "
                + "SELECT ?, 'c1', count(*) FROM catalog_chunks WHERE card_id = ?")) {
            ps.setObject(1, card);
            ps.setObject(2, card);
            ps.executeUpdate();
        }
    }

    /** A finished diff from a to b with these items, as the diff lane stores one, true to both sides' readings now (so not stale). */
    UUID diff(CallNumber vol, UUID a, UUID b, List<DiffItem> items) throws SQLException {
        try (Connection c = ds.getConnection()) {
            UUID diff;
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO edition_diffs (volume_node_id, card_a, card_b, state, diff_sha256, counts, computed_at, "
                    + "readings_a, readings_b) VALUES (?, ?, ?, 'DONE', repeat('d', 64), ?::jsonb, now(), diff_readings(?), diff_readings(?)) RETURNING diff_id")) {
                ps.setObject(1, node(vol));
                ps.setObject(2, a);
                ps.setObject(3, b);
                ps.setString(4, Counts.of(items).toJson());
                ps.setObject(5, a);
                ps.setObject(6, b);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    diff = rs.getObject(1, UUID.class);
                }
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO edition_diff_items (diff_id, section, ordinal, kind, cause, under, a_tier, a_ordinal, "
                    + "a_sha256, a_quad, b_tier, b_ordinal, b_sha256, b_quad) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                for (DiffItem i : items) {
                    ps.setObject(1, diff);
                    ps.setString(2, i.section().name());
                    ps.setInt(3, i.ordinal());
                    ps.setString(4, i.kind().name());
                    ps.setString(5, i.cause().name());
                    ps.setObject(6, i.under());
                    side(c, ps, 7, i.a());
                    side(c, ps, 11, i.b());
                    ps.executeUpdate();
                }
            }
            return diff;
        }
    }

    private static void side(Connection c, PreparedStatement ps, int at, Ref r) throws SQLException {
        ps.setObject(at, r instanceof Ref.Fact f ? (Object) (short) f.tier() : null, java.sql.Types.SMALLINT);
        ps.setObject(at + 1, r instanceof Ref.Fact f ? (Object) f.ordinal() : r instanceof Ref.Passage p ? (Object) p.ordinal() : null, java.sql.Types.INTEGER);
        ps.setString(at + 2, r instanceof Ref.Passage p ? p.chunkSha256() : null);
        ps.setArray(at + 3, r instanceof Ref.Quad q ? c.createArrayOf("bigint", new Long[] {q.graph(), q.subject(), q.predicate(), q.object()}) : null);
    }

    void owner(CallNumber vol, String person, String group) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO volume_owners (node_id, principal_id, group_id, set_by, change_id) "
                + "VALUES (?, ?, ?, 'cara', gen_random_uuid())")) {
            ps.setObject(1, node(vol));
            ps.setString(2, person);
            ps.setString(3, group);
            ps.executeUpdate();
        }
    }

    /** A static Shelf homed at a Wing, owned by {@code owner}. */
    UUID shelf(CallNumber home, String owner) throws SQLException {
        try (Connection c = ds.getConnection()) {
            UUID id;
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO shelves (kind, home_node_id, owner, created_by) VALUES ('SHELF', ?, ?, ?) RETURNING shelf_id")) {
                ps.setObject(1, node(home));
                ps.setString(2, owner);
                ps.setString(3, owner);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    id = rs.getObject(1, UUID.class);
                }
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO shelf_versions (shelf_id, version, name, mode, state, active_from, created_by) "
                    + "VALUES (?, 1, 'Limits', 'STATIC', 'ACTIVE', now(), ?)")) {
                ps.setObject(1, id);
                ps.setString(2, owner);
                ps.executeUpdate();
            }
            return id;
        }
    }

    void pin(UUID shelf, CallNumber vol, UUID card) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO shelf_members (shelf_id, node_id, effect, pinned_card, added_by) "
                + "VALUES (?, ?, 'INCLUDE', ?, 'cara')")) {
            ps.setObject(1, shelf);
            ps.setObject(2, node(vol));
            ps.setObject(3, card);
            ps.executeUpdate();
        }
    }

    /** A recorded Librarian answer of {@code principal}, at its own pair now, that used one passage. */
    UUID answer(String principal, UUID shelf, UUID card, int ordinal, String sha) throws SQLException {
        UUID id = UUID.randomUUID();
        try (Connection c = ds.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO librarian_answers (answer_id, ask_key, principal, shelf_id, shelf_version, valid_at, known_at, "
                    + "question_mac, question_key_id, search_request, result) VALUES (?, ?, ?, ?, 1, now(), now(), repeat('e', 64), 'r/librarian-question/1', '{}', 'NO_SUPPORT')")) {
                ps.setObject(1, id);
                ps.setString(2, id.toString());
                ps.setString(3, principal);
                ps.setObject(4, shelf);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO librarian_answer_passages (answer_id, rank, card_id, ordinal, chunk_sha256, used) "
                    + "VALUES (?, 1, ?, ?, ?, TRUE)")) {
                ps.setObject(1, id);
                ps.setObject(2, card);
                ps.setInt(3, ordinal);
                ps.setString(4, sha);
                ps.executeUpdate();
            }
        }
        return id;
    }

    void exec(String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    long count(String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
