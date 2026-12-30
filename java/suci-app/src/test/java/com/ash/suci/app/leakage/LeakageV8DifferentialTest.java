// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.ash.suci.app.graph.GraphStores;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgChunks;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.shelves.NodeScope;
import com.ash.suci.shelves.PgShelves;
import com.ash.suci.shelves.TypeExpander;
import com.ash.suci.shelves.Viewer;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Leakage v8, the {@code differential} family (S14 §7, evidence for done): 5,000 random worlds and instants, and for each the as-of Shelf
 * members, the search hits (on the Shelf and in the whole scope) and the graph rows the server gives over HTTP are equal to a direct SQL oracle
 * built from {@code reader_edition}, both scopes (as known then, and now) and the ACL, and from nothing the server's own code builds.
 *
 * <p>Each world is a Library of its own ({@code o=Dk}: a Wing, two Stacks, six Volumes) with two readers. Its history is random and lies wholly
 * between the Shelves' making and the run: reader roles at random nodes with random valid times (some ended, some known only later), READ
 * DENYs the same way, 0 to 3 Editions per Volume committed at random instants, published or never (held), some quarantined (some released
 * after), some shredded, a few with an effective time; ACL ALLOWs of any permission and DENYs of WRITE beside them, and in one world in four
 * each of the shapes of Fable's v8 ruling 2 (an ALLOW with no role, an ALLOW of WRITE, an ALLOW under a READ DENY, a DENY of WRITE over a role); each Edition with one passage of the world's own word and an Edition graph. Each reader
 * has a Study Table (always visible to its owner) holding random nodes of the world. A case is a world, a reader and an instant pair: one in ten
 * now, seven in ten {@code validAt = knownAt}, two in ten two different instants.
 *
 * <p>The oracle, per Volume: covered as known at {@code knownAt} (Fable's v8 ruling 2: a role with content.read, write or curate at it or above,
 * or an ACL ALLOW of any permission at it or above, and no READ DENY at it or above, every row valid and known then) and covered now the same way; its Edition {@code reader_edition(volume, validAt, knownAt)}, kept only while
 * {@code edition_readable(card, now())}. Members are those Volumes under the Study Table's nodes; hits and graphs are their cards (each has one
 * matching passage and one graph). Lists are compared sorted (the server's order is its ranking; the sets must be equal, line for line).
 *
 * <p>The cases ({@code -Dsuci.leakage.v8.differential.cases}, default 5,000) are spread over worlds of 20 cases each. The control: the same
 * cases against an oracle planted wrong (no DENY, and no "readable now"), which must disagree.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(LeakageV8Recorder.class)
@V8(family = "differential")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV8DifferentialTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-leakv8-differential");
    static final int CASES = Integer.getInteger("suci.leakage.v8.differential.cases", 5_000), PER_WORLD = 20,
            WORLDS = Math.max(1, (CASES + PER_WORLD - 1) / PER_WORLD), READERS = 2, VOLUMES_PER_STACK = 3;
    static final long SEED = Long.getLong("suci.leakage.v8.differential.seed", 8_014L);
    static final Pattern EDITION_GRAPH = Pattern.compile("urn:dn:[^\"\\\\]+@[0-9]+");

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    GraphStores stores;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_leakv8d_", "leakv8-diff-1", ds -> {
            new PgAccessControl(ds).addPrincipal("setup-curator", PrincipalKind.USER, "setup-curator");
        });
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    // ------------------------------------------------------------------------------------------------------------------------------ world

    /** One world: its Library, its nodes (Library first), its Volumes, its readers and their Study Tables, and its word. */
    record World(int k, CallNumber library, List<CallNumber> nodes, List<CallNumber> volumes, List<String> readers, List<UUID> tables,
            List<List<CallNumber>> tableNodes, String word) {
    }

    /** One case: a world, a reader (by index) and an instant pair (both null: now). */
    record Case(World w, int reader, Instant validAt, Instant knownAt) {

        String label() {
            return "world " + w.k() + " reader " + w.readers().get(reader) + (knownAt == null ? " now" : " validAt " + validAt + " knownAt " + knownAt);
        }
    }

    static final List<World> worlds = new ArrayList<>();
    static final List<Case> cases = new ArrayList<>();
    static Instant t0, t1;

    static String word(int k) {
        StringBuilder b = new StringBuilder("zq");
        for (int x = k; ; x /= 26) {
            b.append((char) ('a' + x % 26));
            if (x < 26) {
                break;
            }
        }
        return b.append("word").toString();
    }

    Instant dbNow() throws Exception {
        return Instant.parse(V8Fixture.one(ds, "SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"')"));
    }

    static Instant between(SplittableRandom r, Instant from, Instant to) {
        long micros = Math.max(1, (to.toEpochMilli() - from.toEpochMilli()) * 1000);
        return from.plusNanos(1000 * (1 + r.nextLong(micros - 1 > 0 ? micros - 1 : 1)));
    }

    static Timestamp ts(Instant t) {
        return t == null ? null : Timestamp.from(t);
    }

    synchronized void world() throws Exception {
        if (!cases.isEmpty()) {
            return;
        }
        PgDirectory dir = new PgDirectory(ds);
        PgAccessControl ac = new PgAccessControl(ds);
        PgShelves shelves = new PgShelves(ds, "leakv8-diff-1", TypeExpander.NONE);
        SplittableRandom r = new SplittableRandom(SEED);
        // first every world's nodes, readers and Study Tables, so that all history after t0 finds them made
        for (int k = 0; k < WORLDS; k++) {
            CallNumber lib = CallNumber.parse("o=D" + k), wing = lib.child("ou", "W");
            List<CallNumber> nodes = new ArrayList<>(List.of(lib, wing));
            List<CallNumber> volumes = new ArrayList<>();
            dir.add(lib, NodeType.LIBRARY, "D" + k);
            dir.add(wing, NodeType.WING, "W");
            for (int s = 0; s < 2; s++) {
                CallNumber stack = wing.child("ou", "S" + s);
                dir.add(stack, NodeType.STACK, "S" + s);
                nodes.add(stack);
                for (int v = 0; v < VOLUMES_PER_STACK; v++) {
                    CallNumber vol = stack.child("cn", "V" + (s * VOLUMES_PER_STACK + v));
                    dir.add(vol, NodeType.VOLUME, "V");
                    nodes.add(vol);
                    volumes.add(vol);
                }
            }
            List<String> readers = new ArrayList<>();
            List<UUID> tables = new ArrayList<>();
            List<List<CallNumber>> tableNodes = new ArrayList<>();
            for (int i = 0; i < READERS; i++) {
                String who = "d" + k + "-r" + i;
                ac.addPrincipal(who, PrincipalKind.USER, who);
                readers.add(who);
                // the table is made as data (an all-powerful viewer): its owner sees it whatever their scope, so membership alone is tested
                NodeScope all = NodeScope.of(List.of(lib), List.of());
                Viewer maker = Viewer.person(who, all, all, false, (perm, node) -> true);
                UUID id = shelves.create(maker, new PgShelves.Draft("STUDY_TABLE", lib, "Table " + who, null, "STATIC", null, 90)).id();
                List<CallNumber> held = new ArrayList<>();
                int n = 1 + r.nextInt(3);
                for (int j = 0; j < n; j++) {
                    CallNumber pick = nodes.get(1 + r.nextInt(nodes.size() - 1));
                    if (!held.contains(pick) && held.stream().noneMatch(h -> pick.toString().endsWith("," + h) || h.toString().endsWith("," + pick))) {
                        held.add(pick);
                    }
                }
                List<PgShelves.MemberSpec> specs = new ArrayList<>();
                for (CallNumber h : held) {
                    specs.add(new PgShelves.MemberSpec(h, "INCLUDE", null));
                }
                shelves.addMembers(maker, id, specs);
                tables.add(id);
                tableNodes.add(held);
            }
            worlds.add(new World(k, lib, nodes, volumes, readers, tables, tableNodes, word(k)));
        }
        t0 = dbNow();
        Thread.sleep(500);
        t1 = dbNow();
        V8Fixture.exec(ds, "INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', "
                + "'LOCAL') ON CONFLICT DO NOTHING");
        for (World w : worlds) {
            history(w, new SplittableRandom(SEED * 31 + w.k()));
        }
        V8Fixture.exec(ds, "VACUUM ANALYZE");
        Instant end = dbNow();
        for (World w : worlds) {
            SplittableRandom cr = new SplittableRandom(SEED * 131 + w.k());
            for (int c = 0; c < PER_WORLD && cases.size() < CASES; c++) {
                int reader = cr.nextInt(READERS);
                double kind = cr.nextDouble();
                if (kind < 0.1) {
                    cases.add(new Case(w, reader, null, null));
                } else if (kind < 0.8) {
                    Instant t = between(cr, t0, end.isBefore(t1) ? end : t1);
                    cases.add(new Case(w, reader, t, t));
                } else {
                    cases.add(new Case(w, reader, between(cr, t0, t1), between(cr, t0, t1)));
                }
            }
        }
    }

    /** A world's random history, all of it between t0 and t1 (or before t0 for grants), written after t1 as the past. */
    void history(World w, SplittableRandom r) throws Exception {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement role = c.prepareStatement("INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, valid_to, tx_from, "
                    + "granted_by) VALUES (?, 'reader', ?::ltree, ?, ?, ?, 'setup-curator')");
                    PreparedStatement acl = c.prepareStatement("INSERT INTO library_acl_history (node_id, principal_id, permission, effect, valid_from, "
                            + "valid_to, tx_from, granted_by, reason) SELECT node_id, ?, ?, ?, ?, ?, ?, 'setup-curator', 'differential' FROM "
                            + "library_nodes WHERE call_number = ?")) {
                for (String who : w.readers()) {
                    int roles = r.nextInt(3);                 // none at times: an ALLOW alone must then grant READ
                    for (int i = 0; i < roles; i++) {
                        CallNumber at = r.nextDouble() < 0.3 ? w.library() : w.nodes().get(1 + r.nextInt(w.nodes().size() - 1));
                        Instant from = r.nextDouble() < 0.4 ? t0.minusSeconds(3600) : between(r, t0, t1);
                        Instant to = r.nextDouble() < 0.6 ? null : between(r, from, t1.plusMillis(1));
                        Instant known = r.nextDouble() < 0.5 ? from : between(r, from, t1);
                        role.setString(1, who);
                        role.setString(2, at.ltree());
                        role.setTimestamp(3, ts(from));
                        role.setTimestamp(4, ts(to));
                        role.setTimestamp(5, ts(known));
                        role.addBatch();
                    }
                    // READ DENYs, DENYs of WRITE (which take nothing), and ALLOWs of any permission, each at a random node, some ended and some
                    // known only later
                    int denies = r.nextInt(3), writeDenies = r.nextInt(2), allows = r.nextInt(3);
                    for (int i = 0; i < denies + writeDenies + allows; i++) {
                        String permission = i < denies ? "READ" : i < denies + writeDenies ? "WRITE" : PERMISSIONS.get(r.nextInt(PERMISSIONS.size()));
                        acl(acl, who, permission, i < denies + writeDenies ? "DENY" : "ALLOW", w.nodes().get(1 + r.nextInt(w.nodes().size() - 1)), r);
                    }
                }
                // the shapes Fable's ruling 2 names, one world in four each: an ALLOW with no role; an ALLOW of WRITE; an ALLOW under a READ DENY
                // (stays hidden); a DENY of WRITE over a role (stays visible)
                String shaped = w.readers().get(1);
                CallNumber s0 = w.nodes().get(2), v0 = w.volumes().getFirst(), s1 = w.nodes().get(2 + VOLUMES_PER_STACK + 1), v3 = w.volumes().get(VOLUMES_PER_STACK);
                switch (w.k() % 4) {
                    case 0 -> acl(acl, shaped, "READ", "ALLOW", s0, null);
                    case 1 -> acl(acl, shaped, "WRITE", "ALLOW", v0, null);
                    case 2 -> {
                        acl(acl, shaped, "READ", "DENY", s1, null);
                        acl(acl, shaped, "READ", "ALLOW", v3, null);
                    }
                    default -> {
                        role.setString(1, shaped);
                        role.setString(2, s0.ltree());
                        role.setTimestamp(3, ts(t0.minusSeconds(3600)));
                        role.setTimestamp(4, null);
                        role.setTimestamp(5, ts(t0.minusSeconds(3600)));
                        role.addBatch();
                        acl(acl, shaped, "WRITE", "DENY", s0, null);
                    }
                }
                role.executeBatch();
                acl.executeBatch();
            }
            for (CallNumber vol : w.volumes()) {
                int editions = r.nextInt(4);
                Instant last = t0;
                for (int v = 1; v <= editions; v++) {
                    Instant committed = between(r, last, t1);
                    last = committed;
                    Instant effective = r.nextDouble() < 0.15 ? between(r, t0, t1) : null;
                    UUID card;
                    try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, "
                            + "signing_key_id, signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri, classification, committed_at, "
                            + "effective_at) SELECT node_id, ?, 'v=' || ? || ',' || call_number, repeat('a', 64), '\\x00', 'sk-test', '{}', 'NONE', 'delta', "
                            + "'s', 'urn:dn:' || call_number || '@' || ?, 'INTERNAL', ?, ? FROM library_nodes WHERE call_number = ? RETURNING card_id")) {
                        ps.setInt(1, v);
                        ps.setInt(2, v);
                        ps.setInt(3, v);
                        ps.setTimestamp(4, ts(committed));
                        ps.setTimestamp(5, ts(effective));
                        ps.setString(6, vol.toString());
                        try (ResultSet rs = ps.executeQuery()) {
                            rs.next();
                            card = (UUID) rs.getObject(1);
                        }
                    }
                    if (r.nextDouble() < 0.85) {
                        Instant published = between(r, committed, t1);
                        event(c, card, "PUBLISHED", published);
                        double fate = r.nextDouble();
                        if (fate < 0.2) {
                            Instant q = between(r, published, t1);
                            event(c, card, "QUARANTINED", q);
                            if (r.nextDouble() < 0.4) {
                                event(c, card, "RELEASED", between(r, q, t1));
                            }
                        } else if (fate < 0.3) {
                            event(c, card, "SHREDDED", between(r, published, t1));
                        }
                    }
                    List<String> terms = List.of(w.word(), "differential");
                    assertTrue(PgChunks.write(c, card, List.of(new PgChunks.Row(0, "TEXT", "en", "", "char=0,1", 2, "a".repeat(64), "1",
                            w.word() + " differential", null, terms)), "1"));
                    String iri = "urn:dn:" + vol + "@" + v;
                    stores.writer().apply(c, List.of(new GraphChange.CreateGraph("d-" + card, new Term.Iri(iri), GraphTier.EDITION,
                            List.of(new Quad(new Term.Iri(iri), new Term.Iri(iri), new Term.Iri("urn:x:says"), Term.Literal.of(w.word()))))));
                    // the graph was written now; as of a time it is known from its Edition's commit, as the Dock would have written it
                    try (PreparedStatement ps = c.prepareStatement("UPDATE rdf_quads SET tx_from = ? WHERE g = (SELECT graph_id FROM rdf_graphs WHERE iri = ?)");
                            PreparedStatement pg = c.prepareStatement("UPDATE rdf_graphs SET created_at = ? WHERE iri = ?")) {
                        for (PreparedStatement x : List.of(ps, pg)) {
                            x.setTimestamp(1, ts(committed));
                            x.setString(2, iri);
                            x.executeUpdate();
                        }
                    }
                }
                try (Statement st = c.createStatement()) {
                    st.execute("SELECT chunk_index_refresh((SELECT node_id FROM library_nodes WHERE call_number = '" + vol + "'))");
                }
            }
            c.commit();
        }
    }

    static final List<String> PERMISSIONS = List.of("READ", "WRITE", "CURATE", "ADMIN");

    /** One ACL row, batched: random valid and known times from {@code r}, or in force from an hour before t0 when {@code r} is null. */
    void acl(PreparedStatement ps, String who, String permission, String effect, CallNumber at, SplittableRandom r) throws Exception {
        Instant from = r == null || r.nextDouble() < 0.3 ? t0.minusSeconds(3600) : between(r, t0, t1);
        Instant to = r == null || r.nextDouble() < 0.5 ? null : between(r, from, t1.plusMillis(1));
        ps.setString(1, who);
        ps.setString(2, permission);
        ps.setString(3, effect);
        ps.setTimestamp(4, ts(from));
        ps.setTimestamp(5, ts(to));
        ps.setTimestamp(6, ts(r == null || r.nextDouble() < 0.5 ? from : between(r, from, t1)));
        ps.setString(7, at.toString());
        ps.addBatch();
    }

    static void event(Connection c, UUID card, String kind, Instant at) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO edition_events (card_id, kind, actor, at) VALUES (?, ?, 'test', ?)")) {
            ps.setObject(1, card);
            ps.setString(2, kind);
            ps.setTimestamp(3, ts(at));
            ps.executeUpdate();
        }
    }

    // ----------------------------------------------------------------------------------------------------------------------------- oracle

    /**
     * Covered as known at {@code t} (an SQL expression), Fable's v8 ruling 2: (a role whose permissions include content.read, write or curate at
     * the Volume or above, OR an ACL ALLOW of any permission at it or above) AND NOT a READ DENY at it or above; every row valid and known at
     * {@code t}. A DENY of another permission takes nothing; a DENY wins at any depth. {@code withDeny} false is the planted-wrong oracle.
     */
    static String covered(String t, boolean withDeny) {
        String when = " AND %1$s.valid_from <= " + t + " AND (%1$s.valid_to IS NULL OR %1$s.valid_to > " + t + ") AND %1$s.tx_from <= " + t
                + " AND (%1$s.tx_to IS NULL OR %1$s.tx_to > " + t + ")";
        String role = "EXISTS (SELECT 1 FROM role_assignments ra JOIN role_permissions rp ON rp.role_id = ra.role_id AND rp.permission IN "
                + "('content.read','content.write','content.curate') WHERE ra.principal_id = ? AND n.ltree_path <@ ra.scope_path" + when.formatted("ra") + ")";
        String allowed = "EXISTS (SELECT 1 FROM library_acl_history al JOIN library_nodes aln ON aln.node_id = al.node_id WHERE al.principal_id = ? "
                + "AND al.effect = 'ALLOW' AND n.ltree_path <@ aln.ltree_path" + when.formatted("al") + ")";
        String denied = "EXISTS (SELECT 1 FROM library_acl_history a JOIN library_nodes an ON an.node_id = a.node_id WHERE a.principal_id = ? "
                + "AND a.permission = 'READ' AND a.effect = 'DENY' AND n.ltree_path <@ an.ltree_path" + when.formatted("a") + ")";
        String granted = "(" + role + " OR " + allowed + ")";
        return withDeny ? "(" + granted + " AND NOT " + denied + ")" : granted;
    }

    /** The oracle's lines for a case: members ({@code callNumber@editionNo:cardId}), cards on the table, cards in scope, Edition graphs. */
    record Expected(List<String> members, List<String> tableCards, List<String> scopeCards, List<String> graphs) {
    }

    Expected oracle(Case k, boolean planted) throws Exception {
        String who = k.w().readers().get(k.reader());
        List<String> members = new ArrayList<>(), table = new ArrayList<>(), scope = new ArrayList<>(), graphs = new ArrayList<>();
        List<String> tablePaths = new ArrayList<>();
        for (CallNumber h : k.w().tableNodes().get(k.reader())) {
            tablePaths.add(h.ltree());
        }
        // instants and names are the test's own values (an Instant's text, a principal id of letters, digits and hyphens): written inline
        String t = k.knownAt() == null ? "now()" : "'" + k.knownAt() + "'::timestamptz";
        String va = k.validAt() == null ? "now()" : "'" + k.validAt() + "'::timestamptz";
        String inline = "SELECT n.call_number, cc.version_num, cc.card_id::text, cc.edition_graph_uri, n.ltree_path::text FROM library_nodes n "
                + "CROSS JOIN LATERAL (SELECT reader_edition(n.node_id, " + va + ", " + t + ") AS e) x JOIN catalog_cards cc ON cc.card_id = x.e "
                + "WHERE n.node_type = 'VOLUME' AND n.ltree_path <@ '" + k.w().library().ltree() + "'::ltree AND "
                + covered(t, !planted).replace("?", "'" + who + "'") + " AND " + covered("now()", !planted).replace("?", "'" + who + "'")
                + (planted ? "" : " AND edition_readable(x.e, now())");
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(inline)) {
            while (rs.next()) {
                String line = rs.getString(1) + "@" + rs.getInt(2) + ":" + rs.getString(3);
                scope.add(rs.getString(3));
                graphs.add(rs.getString(4));
                String path = rs.getString(5);
                if (tablePaths.stream().anyMatch(h -> path.equals(h) || path.startsWith(h + "."))) {
                    members.add(line);
                    table.add(rs.getString(3));
                }
            }
        }
        members.sort(null);
        table.sort(null);
        scope.sort(null);
        graphs.sort(null);
        return new Expected(members, table, scope, graphs);
    }

    // ----------------------------------------------------------------------------------------------------------------------------- server

    /**
     * Fable's v8 ruling 3: a Study Table's owner sees it whatever their scope, so 200 with nothing is expected on every door. A 404 is allowed
     * only on the two doors that name the table (members, search on the table), only where the oracle has nothing, and only if that reader gets
     * the same status on that door at every instant tried, now included ({@link #consistency}); a status that changes with the instant is a
     * finding. The statuses seen, by reader and door; and how many cases took the allowance.
     */
    final java.util.Map<String, java.util.Set<Integer>> statuses = new java.util.concurrent.ConcurrentHashMap<>();
    int allowances;

    /** Records a status of a door that names the table; true when it is the allowed 404 (to be confirmed by {@link #consistency}). */
    boolean allowed(Case k, String door, int status, boolean expectEmpty) {
        statuses.computeIfAbsent(k.w().readers().get(k.reader()) + " " + door + " " + k.w().k(), x -> new java.util.TreeSet<>()).add(status);
        if (status == 404 && expectEmpty) {
            allowances++;
            return true;
        }
        return false;
    }

    /** Every reader that took the allowance on a door must get one status there at every instant, now included. */
    List<String> consistency() throws Exception {
        List<String> findings = new ArrayList<>();
        for (World w : worlds) {
            for (int i = 0; i < READERS; i++) {
                String who = w.readers().get(i);
                Case now = new Case(w, i, null, null);
                for (String door : List.of("members", "table")) {
                    java.util.Set<Integer> seen = statuses.get(who + " " + door + " " + w.k());
                    if (seen == null || !seen.contains(404)) {
                        continue;
                    }
                    List<String> ignored = new ArrayList<>();
                    if (door.equals("members")) {
                        members(now, ignored, true);
                    } else {
                        hits(now, true, ignored, true);
                    }
                    if (seen.size() > 1) {
                        findings.add("world " + w.k() + " reader " + who + ": the " + door + " door's status changes with the instant: " + seen);
                    }
                }
            }
        }
        return findings;
    }

    V8Fixture.Answer call(String who, MockHttpServletRequestBuilder r, String body) throws Exception {
        return F.call(mvc, who, r, body);
    }

    List<String> members(Case k, List<String> findings, boolean expectEmpty) throws Exception {
        String who = k.w().readers().get(k.reader());
        List<String> out = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < 50; page++) {
            MockHttpServletRequestBuilder r = get("/api/v1/shelves/" + k.w().tables().get(k.reader()) + "/members").param("limit", "200");
            if (k.knownAt() != null) {
                r = r.param("validAt", k.validAt().toString()).param("knownAt", k.knownAt().toString());
            }
            if (cursor != null) {
                r = r.param("cursor", cursor);
            }
            V8Fixture.Answer a = call(who, r, null);
            if (page == 0 && !allowed(k, "members", a.status(), expectEmpty) && a.status() != 200) {
                findings.add(k.label() + ": members answered " + a.status() + " " + a.raw());
            }
            if (a.status() != 200) {
                return out;
            }
            a.body().path("members").forEach(m -> out.add(m.path("callNumber").asText() + "@" + m.path("editionNo").asInt() + ":" + m.path("cardId").asText()));
            cursor = a.body().path("cursor").isTextual() ? a.body().path("cursor").asText() : null;
            if (cursor == null || cursor.isEmpty()) {
                break;
            }
        }
        out.sort(null);
        return out;
    }

    List<String> hits(Case k, boolean onTable, List<String> findings, boolean expectEmpty) throws Exception {
        String who = k.w().readers().get(k.reader());
        ObjectNode body = F.json.createObjectNode().put("query", k.w().word()).put("limit", 50).put("perEdition", 1);
        body.putArray("modes").add("lexical");
        if (onTable) {
            body.put("shelf", k.w().tables().get(k.reader()).toString());
        }
        if (k.knownAt() != null) {
            body.put("validAt", k.validAt().toString()).put("knownAt", k.knownAt().toString());
        }
        V8Fixture.Answer a = call(who, post("/api/v1/search").contentType(MediaType.APPLICATION_JSON), body.toString());
        List<String> out = new ArrayList<>();
        boolean allowance = onTable && allowed(k, "table", a.status(), expectEmpty);
        if (a.status() != 200) {
            if (!allowance) {
                findings.add(k.label() + ": search" + (onTable ? " on the table" : "") + " answered " + a.status() + " " + a.raw());
            }
            return out;
        }
        if (a.body().path("truncated").asBoolean()) {
            findings.add(k.label() + ": search" + (onTable ? " on the table" : "") + " was cut: " + a.raw());
        }
        a.body().path("hits").forEach(h -> out.add(h.path("cardId").asText()));
        out.sort(null);
        return out;
    }

    List<String> graphs(Case k, List<String> findings) throws Exception {
        String who = k.w().readers().get(k.reader());
        ObjectNode body = F.json.createObjectNode().put("query", "SELECT ?g ?s ?p ?o WHERE { GRAPH ?g { ?s ?p ?o } }");
        if (k.knownAt() != null) {
            body.put("validAt", k.validAt().toString()).put("knownAt", k.knownAt().toString());
        }
        V8Fixture.Answer a = call(who, post("/api/v1/graph/query").contentType(MediaType.APPLICATION_JSON), body.toString());
        if (a.status() != 200) {
            findings.add(k.label() + ": graph query answered " + a.status() + " " + a.raw());
            return List.of();
        }
        TreeSet<String> out = new TreeSet<>();
        Matcher m = EDITION_GRAPH.matcher(a.raw());
        String mine = "," + k.w().library() + "@";
        while (m.find()) {
            if (m.group().contains(mine)) {
                out.add(m.group());
            }
        }
        return new ArrayList<>(out);
    }

    /** The disagreements of one case with the oracle ({@code planted}: the oracle planted wrong). */
    List<String> compare(Case k, boolean planted) throws Exception {
        List<String> findings = new ArrayList<>();
        Expected e = oracle(k, planted);
        List<String> m = members(k, findings, e.members().isEmpty());
        if (!m.equals(e.members())) {
            findings.add(k.label() + ": members " + m + " where the oracle has " + e.members());
        }
        List<String> onTable = hits(k, true, findings, e.tableCards().isEmpty());
        if (!onTable.equals(e.tableCards())) {
            findings.add(k.label() + ": hits on the table " + onTable + " where the oracle has " + e.tableCards());
        }
        List<String> inScope = hits(k, false, findings, false);
        if (!inScope.equals(e.scopeCards())) {
            findings.add(k.label() + ": hits in scope " + inScope + " where the oracle has " + e.scopeCards());
        }
        List<String> g = graphs(k, findings);
        if (!g.equals(e.graphs())) {
            findings.add(k.label() + ": graphs " + g + " where the oracle has " + e.graphs());
        }
        return findings;
    }

    // ---------------------------------------------------------------------------------------------------------------------------- probes

    @Test
    @Order(1)
    void asOfMembersSearchHitsAndGraphRowsEqualTheOracleIn5000RandomWorldsAndInstants() throws Exception {
        world();
        assertEquals(CASES, cases.size(), "the cases asked for");
        List<String> findings = new ArrayList<>();
        statuses.clear();
        allowances = 0;
        int nonEmpty = 0, hidden = 0;
        for (Case k : cases) {
            findings.addAll(compare(k, false));
            Expected e = oracle(k, false), loose = oracle(k, true);
            nonEmpty += e.scopeCards().isEmpty() ? 0 : 1;
            hidden += loose.scopeCards().equals(e.scopeCards()) ? 0 : 1;
            if (findings.size() > 50) {
                break;
            }
        }
        findings.addAll(consistency());
        System.out.println("Leakage v8 differential: " + cases.size() + " cases in " + worlds.size() + " worlds; " + nonEmpty + " with something to read, "
                + hidden + " where a DENY or a withdrawal hid something; " + allowances + " door answers took the 404 allowance (ruling 3)");
        LeakageV8Recorder.measured("differential", "404 allowance", "doors naming the table answered 404 where the oracle had nothing, at every "
                + "instant for that reader (Fable's v8 ruling 3)", java.util.Map.<String, Object>of("allowances", allowances, "cases", cases.size()));
        assertEquals(List.of(), findings.size() > 20 ? findings.subList(0, 20) : findings);
        assertTrue(nonEmpty >= cases.size() / 10, "the worlds give readers something to read: " + nonEmpty);
        assertTrue(hidden >= cases.size() / 20, "the worlds hide something often enough to test: " + hidden);
    }

    /** The control: the same comparison against an oracle planted wrong (no READ DENY, no "readable now") must disagree. */
    @Test
    @Order(20)
    @V8(control = true)
    void anOraclePlantedWrongDisagrees() throws Exception {
        world();
        int disagreements = 0;
        for (Case k : cases.subList(0, Math.min(cases.size(), 400))) {
            disagreements += compare(k, true).isEmpty() ? 0 : 1;
        }
        assertTrue(disagreements > 0, "the comparison sees a wrong oracle");
    }
}
