// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.directory.NodeType;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Ontology Editions (kept once, never changed) and their bindings: nearest wins down the tree, a change closes rows and never updates
 * them, every earlier answer can be given again, and the impact of a change counts what it reaches.
 */
class PgOntologiesTest {

    static final String RISK = "https://ns.test.example/risk";
    static final CallNumber BANK = CallNumber.parse("o=Bank"), RISK_WING = CallNumber.parse("ou=Risk,o=Bank"), OPS = CallNumber.parse("ou=Ops,o=Bank"),
            CREDIT = CallNumber.parse("ou=Credit,ou=Risk,o=Bank"), POLICY = CallNumber.parse("cn=Policy,ou=Credit,ou=Risk,o=Bank"),
            OTHER = CallNumber.parse("cn=Other,ou=Credit,ou=Risk,o=Bank");

    static TestDatabase db;
    static PgOntologies ont;

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        PgDirectory dir = new PgDirectory(db.ds);
        dir.add(BANK, NodeType.LIBRARY, "Bank");
        dir.add(RISK_WING, NodeType.WING, "Risk");
        dir.add(OPS, NodeType.WING, "Ops");
        dir.add(CREDIT, NodeType.STACK, "Credit");
        dir.add(POLICY, NodeType.VOLUME, "Policy");
        dir.add(OTHER, NodeType.VOLUME, "Other");
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
            st.execute("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, signed_manifest, protection, "
                    + "lake_format, lake_snapshot_ref, edition_graph_uri) SELECT node_id, 1, call_number || '@1', repeat('a', 64), '\\x00', 'sk-test', '{}', "
                    + "'NONE', 'delta', 's', 'urn:g' FROM library_nodes WHERE call_number = '" + POLICY + "'");
        }
        ont = new PgOntologies(db.ds);
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    static PgOntologies.Edition edition(String version, String owlSha) {
        String h = "b".repeat(64);
        return new PgOntologies.Edition(RISK + "/" + version, RISK, version, "Risk", "linkml", "owl " + owlSha, "shacl", h, owlSha, h, owlSha, "{}",
                new byte[] {1}, "sk-test", "{}", "ada", Instant.parse("2027-01-01T00:00:00Z"));
    }

    static long epoch() throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT epoch FROM cache_epochs WHERE cache_name = 'ontology'")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** Only the risk ontology's bindings (other tests bind other ontologies in the same tree). */
    static java.util.stream.Stream<PgOntologies.Binding> risk(List<PgOntologies.Binding> bindings) {
        return bindings.stream().filter(b -> b.ontologyIri().equals(RISK));
    }

    static String effective(CallNumber at, AsOf asOf) {
        return ont.view(at, asOf).effective().stream().filter(b -> b.ontologyIri().equals(RISK)).map(b -> b.versionIri() + " from " + b.from())
                .findFirst().orElse(null);
    }

    @Test
    void anEditionIsKeptOnceAndNeverChanged() throws SQLException {
        long before = epoch();
        PgOntologies.Published first = ont.publish(edition("0.9.0", "c".repeat(64)));
        assertTrue(first.created());
        assertEquals(before + 1, epoch());
        PgOntologies.Published again = ont.publish(edition("0.9.0", "c".repeat(64)));
        assertFalse(again.created(), "the same Edition again is the one already kept");
        assertEquals(first.edition().publishedAt(), again.edition().publishedAt());
        assertThrows(PgOntologies.Conflict.class, () -> ont.publish(edition("0.9.0", "d".repeat(64))));
        assertEquals("owl " + "c".repeat(64), ont.edition(RISK + "/0.9.0").orElseThrow().owl());
        assertTrue(ont.editions().stream().anyMatch(e -> e.versionIri().equals(RISK + "/0.9.0") && e.owl() == null), "lists leave the texts out");
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            assertThrows(SQLException.class, () -> st.execute("UPDATE ontology_editions SET title = 'x'"));
        }
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            assertThrows(SQLException.class, () -> st.execute("DELETE FROM ontology_editions"));
        }
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            assertThrows(SQLException.class, () -> st.execute("TRUNCATE ontology_editions CASCADE"));
        }
    }

    @Test
    void nearestWinsAndEveryEarlierAnswerStands() throws Exception {
        ont.publish(edition("1.0.0", "1".repeat(64)));
        ont.publish(edition("2.0.0", "2".repeat(64)));
        assertThrows(PgOntologies.NotFound.class, () -> ont.bind(BANK, RISK, RISK + "/9.9.9", null, "ada"));
        Instant beforeAny = Instant.now();
        Thread.sleep(20);
        long e0 = epoch();
        PgOntologies.Binding atBank = ont.bind(BANK, RISK, RISK + "/1.0.0", null, "ada");
        assertEquals(BANK, atBank.from());
        assertEquals("ada", atBank.boundBy());
        assertTrue(epoch() > e0);
        Thread.sleep(20);
        Instant onlyBank = Instant.now();
        Thread.sleep(20);
        ont.bind(CREDIT, RISK, RISK + "/2.0.0", null, "ada");

        AsOf now = AsOf.now();
        assertEquals(RISK + "/2.0.0 from " + CREDIT, effective(POLICY, now), "the nearest binding wins: Credit pins 2.0.0");
        assertEquals(RISK + "/1.0.0 from " + BANK, effective(OPS, now));
        PgOntologies.View credit = ont.view(CREDIT, now);
        assertEquals(List.of(RISK + "/2.0.0"), risk(credit.direct()).map(PgOntologies.Binding::versionIri).toList());
        assertEquals(List.of(RISK + "/1.0.0"), risk(credit.inherited()).map(PgOntologies.Binding::versionIri).toList());
        assertEquals(CREDIT, risk(credit.effective()).findFirst().orElseThrow().from(), "the node's own binding is in effective, from itself");

        // the impact of a change at the Library: everything but Credit's subtree, which keeps its own binding
        PgOntologies.Impact bank = ont.impact(BANK, RISK, null);
        assertEquals(List.of(CREDIT), bank.shadowedBelow());
        assertEquals(3, bank.nodes());                                         // Bank, Risk, Ops
        assertEquals(0, bank.volumes());
        PgOntologies.Impact atCredit = ont.impact(CREDIT, RISK, null);
        assertEquals(3, atCredit.nodes());                                     // Credit and its two Volumes
        assertEquals(2, atCredit.volumes());
        assertEquals(1, atCredit.editions());
        assertEquals(List.of(), atCredit.shadowedBelow());

        // rebinding closes, never updates: one row in force per node and ontology, the old one kept in transaction time
        Thread.sleep(20);
        Instant pinned = Instant.now();
        Thread.sleep(20);
        ont.bind(CREDIT, RISK, RISK + "/1.0.0", null, "bo");
        assertEquals(RISK + "/1.0.0 from " + CREDIT, effective(POLICY, AsOf.now()));
        assertEquals(RISK + "/2.0.0 from " + CREDIT, effective(POLICY, new AsOf(pinned, pinned)), "as it was then");

        Thread.sleep(20);
        ont.unbind(CREDIT, RISK);
        assertThrows(PgOntologies.NotFound.class, () -> ont.unbind(CREDIT, RISK));
        assertEquals(RISK + "/1.0.0 from " + BANK, effective(POLICY, AsOf.now()), "unbound: the Library's binding applies again");
        assertTrue(risk(ont.view(CREDIT, AsOf.now()).direct()).findAny().isEmpty());
        assertEquals(RISK + "/2.0.0 from " + CREDIT, effective(POLICY, new AsOf(pinned, pinned)));
        assertEquals(RISK + "/1.0.0 from " + BANK, effective(POLICY, new AsOf(onlyBank, onlyBank)));
        assertEquals(null, effective(POLICY, new AsOf(beforeAny, beforeAny)), "before any binding there was none");
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT count(*) FILTER (WHERE tx_to IS NULL AND valid_to IS NULL), count(*) FROM ontology_bindings b "
                        + "JOIN library_nodes n USING (node_id) WHERE n.call_number = '" + CREDIT + "'")) {
            rs.next();
            assertEquals(0, rs.getInt(1));
            assertTrue(rs.getInt(2) >= 4, "every row kept: " + rs.getInt(2));
        }
    }

    @Test
    void aBackDatedBindingIsSeenAtItsBusinessDateButNotBeforeItWasRecorded() throws Exception {
        String ops = "https://ns.test.example/ops";
        PgOntologies.Edition e = new PgOntologies.Edition(ops + "/1", ops, "1", "Ops", "l", "o", "s", "e".repeat(64), "e".repeat(64), "e".repeat(64),
                "e".repeat(64), "{}", new byte[] {1}, "sk-test", "{}", "ada", Instant.now());
        ont.publish(e);
        Instant recorded = Instant.now();
        Thread.sleep(20);
        Instant lastYear = recorded.minusSeconds(365L * 86400);
        ont.bind(OPS, ops, ops + "/1", lastYear, "ada");
        Instant mid = lastYear.plusSeconds(86400);
        assertTrue(ont.view(OPS, new AsOf(mid, Instant.now())).direct().stream().anyMatch(b -> b.versionIri().equals(ops + "/1")));
        assertTrue(ont.view(OPS, new AsOf(mid, recorded)).direct().isEmpty(), "not known before it was recorded");
        assertTrue(ont.view(OPS, new AsOf(lastYear.minusSeconds(1), Instant.now())).direct().isEmpty(), "not in force before its date");
    }

    @Test
    void aBindingIsOnlyEverClosedAndNeverDatedInTheFuture() throws Exception {
        String audit = "https://ns.test.example/audit";
        ont.publish(new PgOntologies.Edition(audit + "/1", audit, "1", "Audit", "l", "o", "s", "f".repeat(64), "f".repeat(64), "f".repeat(64),
                "f".repeat(64), "{}", new byte[] {1}, "sk-test", "{}", "ada", Instant.now()));
        assertThrows(PgOntologies.Refused.class, () -> ont.bind(RISK_WING, audit, audit + "/1", Instant.now().plusSeconds(3600), "ada"));
        assertTrue(ont.view(RISK_WING).direct().isEmpty(), "nothing was bound");
        ont.bind(RISK_WING, audit, audit + "/1", null, "ada");
        assertEquals(1, ont.view(RISK_WING).direct().size(), "a read right after the change sees it");
        for (String sql : List.of("UPDATE ontology_bindings SET version_iri = version_iri WHERE tx_to IS NULL",
                "UPDATE ontology_bindings SET valid_to = now() + interval '1 day' WHERE tx_to IS NULL", "DELETE FROM ontology_bindings",
                "TRUNCATE ontology_bindings")) {
            try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
                assertThrows(SQLException.class, () -> st.execute(sql), sql);
            }
        }
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            assertThrows(SQLException.class, () -> st.execute("UPDATE ontology_bindings SET tx_to = tx_from - interval '1 second' WHERE tx_to IS NULL"),
                    "transaction time never runs backwards");
        }
    }

    @Test
    void theImpactNeverCountsOrNamesANodeTheCallerCannotSee() throws Exception {
        String lens = "https://ns.test.example/lens";
        ont.publish(new PgOntologies.Edition(lens + "/1", lens, "1", "Lens", "l", "o", "s", "9".repeat(64), "9".repeat(64), "9".repeat(64),
                "9".repeat(64), "{}", new byte[] {1}, "sk-test", "{}", "ada", Instant.now()));
        ont.bind(BANK, lens, lens + "/1", null, "ada");
        ont.bind(CREDIT, lens, lens + "/1", null, "ada");
        PgAccessControl ac = new PgAccessControl(db.ds);
        Instant past = Instant.now().minusSeconds(60);
        for (String who : List.of("dee", "dan")) {
            ac.addPrincipal(who, com.ash.suci.core.access.PrincipalKind.USER, who);
            ac.assignRole(who, "admin", BANK, past, "setup");
        }
        ac.grant(new com.ash.suci.core.access.AclEntry(null, CREDIT, "dee", com.ash.suci.core.access.Permission.READ,
                com.ash.suci.core.access.Effect.DENY, past, null, "setup", "barrier"));
        ac.grant(new com.ash.suci.core.access.AclEntry(null, OPS, "dan", com.ash.suci.core.access.Permission.READ,
                com.ash.suci.core.access.Effect.DENY, past, null, "setup", "barrier"));
        PgOntologies.Impact all = ont.impact(BANK, lens, null);
        assertEquals(List.of(CREDIT), all.shadowedBelow());
        assertEquals(3, all.nodes());                                          // Bank, Risk, Ops
        PgOntologies.Impact dee = ont.impact(BANK, lens, "dee");
        assertEquals(List.of(), dee.shadowedBelow(), "Credit is hidden from dee: not named");
        assertEquals(3, dee.nodes());
        PgOntologies.Impact dan = ont.impact(BANK, lens, "dan");
        assertEquals(List.of(CREDIT), dan.shadowedBelow());
        assertEquals(2, dan.nodes(), "Ops is hidden from dan: not counted");
        PgOntologies.Impact deeAtCredit = ont.impact(CREDIT, lens, "dee");
        assertEquals(0, deeAtCredit.nodes());
        assertEquals(0, deeAtCredit.volumes());
        assertEquals(0, deeAtCredit.editions());
    }
}
