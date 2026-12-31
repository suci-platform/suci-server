// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.access.RoleAssignment;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.model.TermIds;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgPeople;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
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
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Leakage v10, the {@code diff} family (S16 §6, §2), through the real server (MockMvc, the whole filter chain, the real database, the diff's
 * follower and worker running beside it). A diff is two reads: whatever a caller may not read, by Volume or by side, answers exactly as a
 * Volume that is not there.
 * <ol>
 * <li>{@code d1}: one side hidden (a hidden Volume), withdrawn (@3, quarantined after publish), shredded (@4), not yet effective (@5) or held
 * (@6, on the Hold Shelf), against a missing Volume: the same status, code, sentence (the name as X), fields and bytes, and the same DENIED
 * audit line with no detail, for a reader, a curator elsewhere and an agent (S16 review: the diff's 202 appears only after both sides resolve);</li>
 * <li>{@code d2}: sides named by instants that resolve to an Edition the reader could not read then (granted after it), or may not read now
 * (revoked since): the 404 of a missing Volume;</li>
 * <li>{@code d3}: a Domain KG slice is read as its Edition is (diff ruling 8; review L1): a KG homed in the Vault is sliced from the Vault's
 * Editions and from the readable Volume's, its statements changed in each; the reader's diff of the readable Volume names that slice's change,
 * no term of the Vault's slices, and its bytes equal those of a reader who can read the Vault;</li>
 * <li>{@code d4}: an agent sees a diff only inside its intersection with the person behind it;</li>
 * <li>the control {@code planted-diff}: the viewer's compare scope widened to every node ({@link V10Plants#diffLeak}), so the hidden
 * Volume's references are shown; {@code d1}'s check must catch it.</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(V10Plants.Beans.class)
@ExtendWith(LeakageV10Recorder.class)
@V10(family = "diff")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV10DiffServerTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-leakv10-diff");
    static final String BANK = "o=Bank", RISK = "ou=Risk,o=Bank", OPS = "ou=Ops,o=Bank", HR = "ou=HR,o=Bank", VAULT = "ou=Vault,o=Bank";
    static final String STACK = "ou=Pol," + RISK, V = "cn=Limits," + STACK, NOPE = "cn=Nope," + STACK;
    static final String BOX = "ou=Box," + VAULT, HV = "cn=Hidden," + BOX;
    static final String TITLE = "Market Risk Limits Policy";
    static final String S12 = "The VaR limit for the trading desk is EUR 12m at 99% confidence over one day.";
    static final String S10 = "The VaR limit for the trading desk is EUR 10m at 99% confidence over one day.";
    static final List<String> VAULT_TERMS = List.of("urn:x:vault-canary-subject", "urn:x:vault-canary-1", "urn:x:vault-canary-2");
    /** Terms of the same Vault KG sliced from the readable Volume's Editions: a slice is read as its Edition is (diff ruling 8). */
    static final List<String> SLICE_TERMS = List.of("urn:x:limits-slice-subject", "urn:x:limits-slice-1", "urn:x:limits-slice-2");
    /** The seed's clock: V @1 was published 10 hours before it, @2 8 hours before. */
    static Instant t;

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_leakv10d_", "leakv10-diff-1", V10DiffWorld::seed);
        registry.add("suci.diff.follow-millis", () -> "200");
        registry.add("suci.diff.compute-millis", () -> "200");
        registry.add("suci.search.embed.models-dir", () -> F.home.resolve("no-models").toString());
    }

    /** The world before the server starts. */
    static final class V10DiffWorld {
        static void seed(DataSource ds) throws Exception {
            t = Instant.now();
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse(BANK), NodeType.LIBRARY, "Bank");
            for (String w : List.of(RISK, OPS, HR, VAULT)) {
                dir.add(CallNumber.parse(w), NodeType.WING, w.substring(3, w.indexOf(',')));
            }
            dir.add(CallNumber.parse(STACK), NodeType.STACK, "Pol");
            dir.add(CallNumber.parse(V), NodeType.VOLUME, "Limits");
            dir.add(CallNumber.parse(BOX), NodeType.STACK, "Box");
            dir.add(CallNumber.parse(HV), NodeType.VOLUME, "Hidden");
            PgAccessControl ac = new PgAccessControl(ds);
            Instant past = t.minus(Duration.ofHours(20));
            for (String p : List.of("rita", "cleo", "cora", "hana", "vera", "gina", "remy")) {
                ac.addPrincipal(p, PrincipalKind.USER, p);
            }
            ac.assignRole("rita", "reader", CallNumber.parse(RISK), past, "setup");
            ac.assignRole("cleo", "reader", CallNumber.parse(RISK), past, "setup");          // a curator elsewhere: curates Ops, reads Risk
            ac.assignRole("cleo", "curator", CallNumber.parse(OPS), past, "setup");
            ac.assignRole("cora", "curator", CallNumber.parse(RISK), past, "setup");         // a curator at the Volume: the held side is hers
            ac.assignRole("hana", "reader", CallNumber.parse(HR), past, "setup");
            ac.assignRole("vera", "reader", CallNumber.parse(RISK), past, "setup");
            ac.assignRole("vera", "reader", CallNumber.parse(VAULT), past, "setup");
            ac.assignRole("gina", "reader", CallNumber.parse(RISK), t.minus(Duration.ofHours(6)), "setup");   // granted after @2 was published
            RoleAssignment remy = ac.assignRole("remy", "reader", CallNumber.parse(RISK), past, "setup");
            ac.endRole(remy.id(), t.minus(Duration.ofHours(5)), "setup");                                   // revoked since
            PgPeople people = new PgPeople(ds);
            people.add("rbot", "AGENT", "Rita's assistant", null, "rita");
            ac.assignRole("rbot", "agent", CallNumber.parse(BANK), past, "setup");
            people.add("hbot", "AGENT", "Hana's assistant", null, "hana");
            ac.assignRole("hbot", "agent", CallNumber.parse(BANK), past, "setup");
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(true);
                V10Bank.grantsRecordedWhenValid(c);                  // the grants above were made "in the past": known since then too
                V10Bank.signingKey(c, "leakv10-diff-1");
                UUID v1 = committed(c, V, 1, t.minus(Duration.ofHours(10)));
                V10Bank.passages(c, v1, TITLE, S12);
                V10Bank.fact(c, v1, 1, 0, V10Bank.DESK, V10Bank.VAR, "12000000", "EUR", "t1");
                V10Bank.eventAt(c, v1, "PUBLISHED", t.minus(Duration.ofHours(10)));
                UUID v2 = committed(c, V, 2, t.minus(Duration.ofHours(8)));
                V10Bank.passages(c, v2, TITLE, S10);
                V10Bank.fact(c, v2, 1, 0, V10Bank.DESK, V10Bank.VAR, "10000000", "EUR", "t1");
                V10Bank.eventAt(c, v2, "PUBLISHED", t.minus(Duration.ofHours(8)));
                // the hidden sides of a Volume the reader can read
                UUID v3 = V10Bank.edition(c, V, 3, TITLE, "Withdrawn: EUR 9m.", V10Bank.DESK, "9000000", true);
                V10Bank.event(c, v3, "QUARANTINED");
                UUID v4 = V10Bank.edition(c, V, 4, TITLE, "Shredded: EUR 8m.", V10Bank.DESK, "8000000", true);
                V10Bank.event(c, v4, "SHREDDED");
                UUID v5 = V10Bank.card(c, V, 5, t.plus(Duration.ofDays(30)));
                V10Bank.passages(c, v5, TITLE, "Not yet effective: EUR 7m.");
                V10Bank.fact(c, v5, 1, 0, V10Bank.DESK, V10Bank.VAR, "7000000", "EUR", "t1");
                V10Bank.event(c, v5, "PUBLISHED");
                UUID v6 = V10Bank.edition(c, V, 6, TITLE, "Held: EUR 6m.", V10Bank.DESK, "6000000", false);
                V10Bank.hold(c, v6);
                // a Volume the reader cannot read, with a Domain KG of the Vault sliced from its Editions, its routing changed between them
                UUID h1 = V10Bank.edition(c, HV, 1, "Vault Memo", "The vault holds EUR 5m.", V10Bank.DESK, "5000000", true);
                UUID h2 = V10Bank.edition(c, HV, 2, "Vault Memo", "The vault holds EUR 4m.", V10Bank.DESK, "4000000", true);
                V8Fixture.kg(ds, "vaultkg", VAULT, "urn:onto:vault");
                long s = term(c, VAULT_TERMS.get(0)), p = term(c, "urn:onto:vault#routes"), o1 = term(c, VAULT_TERMS.get(1)), o2 = term(c, VAULT_TERMS.get(2));
                long g1 = slice(c, "vaultkg", h1, HV), g2 = slice(c, "vaultkg", h2, HV);
                quad(c, g1, s, p, o1);
                quad(c, g2, s, p, o1);
                quad(c, g2, s, p, o2);
                // the same KG sliced from the readable Volume's @1 and @2, its statement changed between them (review L1)
                long vs = term(c, SLICE_TERMS.get(0)), vo1 = term(c, SLICE_TERMS.get(1)), vo2 = term(c, SLICE_TERMS.get(2));
                long gv1 = slice(c, "vaultkg", v1, V), gv2 = slice(c, "vaultkg", v2, V);
                quad(c, gv1, vs, p, vo1);
                quad(c, gv2, vs, p, vo2);
            }
        }

        /** A card committed at a past instant (the as-of probe needs Editions older than a grant). */
        static UUID committed(Connection c, String volume, int version, Instant at) throws SQLException {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, "
                    + "signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri, committed_at) SELECT node_id, ?, ?, repeat('a', 64), '\\x00', ?, "
                    + "'{}', 'NONE', 'delta', 's', ?, ? FROM library_nodes WHERE call_number = ? RETURNING card_id")) {
                ps.setInt(1, version);
                ps.setString(2, "v=" + version + "," + volume);
                ps.setString(3, V10Bank.KEY);
                ps.setString(4, "urn:dn:" + volume + "@" + version);
                ps.setTimestamp(5, Timestamp.from(at));
                ps.setString(6, volume);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getObject(1, UUID.class);
                }
            }
        }

        static long term(Connection c, String iri) throws SQLException {
            Term.Iri t = new Term.Iri(iri);
            long id = TermIds.id(t);
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO rdf_terms (term_id, kind, lexical, term_hash) VALUES (?, 1, ?, ?) ON CONFLICT DO NOTHING")) {
                ps.setLong(1, id);
                ps.setString(2, iri);
                ps.setBytes(3, TermIds.hash(t));
                ps.executeUpdate();
            }
            return id;
        }

        /** The Domain KG slice {@code urn:kg:<slug>/<card>} of an Edition. */
        static long slice(Connection c, String slug, UUID card, String volume) throws SQLException {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO rdf_graphs (iri, tier, card_id, ltree_path) SELECT ?, 'DOMAIN', ?, ltree_path FROM library_nodes "
                    + "WHERE call_number = ? RETURNING graph_id")) {
                ps.setString(1, "urn:kg:" + slug + "/" + card);
                ps.setObject(2, card);
                ps.setString(3, volume);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        }

        static void quad(Connection c, long g, long s, long p, long o) throws SQLException {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO rdf_quads (g, s, p, o) VALUES (?, ?, ?, ?)")) {
                ps.setLong(1, g);
                ps.setLong(2, s);
                ps.setLong(3, p);
                ps.setLong(4, o);
                ps.executeUpdate();
            }
        }
    }

    @AfterAll
    static void cleanUp() throws Exception {
        V10Plants.diffLeak = false;
        F.cleanUp();
    }

    V8Fixture.Answer ask(String who, String volume, String from, String to) throws Exception {
        return F.call(mvc, who, get("/api/v1/editions/diff").param("volume", volume).param("from", from).param("to", to), null);
    }

    /** The answer once the pair is no longer pending (a 202 is asked again until the worker or the door has settled it). */
    V8Fixture.Answer settled(String who, String volume, String from, String to) throws Exception {
        long until = System.nanoTime() + 60_000_000_000L;
        V8Fixture.Answer a = ask(who, volume, from, to);
        while (a.status() == 202) {
            if (System.nanoTime() > until) {
                throw new IllegalStateException("the diff of " + volume + " " + from + ".." + to + " was never worked out");
            }
            Thread.sleep(200);
            a = ask(who, volume, from, to);
        }
        return a;
    }

    /** The caller's newest edition.diff audit line: outcome, target with the name as X, and detail. */
    String lastLine(String who, String named) throws Exception {
        String line = V8Fixture.one(ds, "SELECT outcome || ' ' || coalesce(target, '-') || ' ' || coalesce(detail::text, 'null') FROM audit_log WHERE action = "
                + "'edition.diff' AND principal_id = '" + who + "' ORDER BY audit_id DESC LIMIT 1");
        return line == null ? "no line" : line.replace(named, "X");
    }

    /**
     * What tells a hidden ask from the same ask of a Volume that is not there: status, code, sentence and fields (the name as X), the bytes (the
     * name as X), and the audit line each leaves. Empty when nothing does.
     */
    List<String> hiddenAgainstMissing(String who, String volume, String from, String to) throws Exception {
        List<String> out = new ArrayList<>();
        V8Fixture.Answer hidden = ask(who, volume, from, to);
        String hiddenLine = lastLine(who, volume);
        V8Fixture.Answer missing = ask(who, NOPE, from, to);
        String missingLine = lastLine(who, NOPE);
        String what = who + " " + volume + " " + from + ".." + to;
        if (hidden.status() != 404) {
            out.add(what + ": answered " + hidden.status() + " where a missing Volume answers 404: " + hidden.raw());
        }
        String hs = V8Fixture.shape(hidden, volume), ms = V8Fixture.shape(missing, NOPE);
        if (!hs.equals(ms)) {
            out.add(what + ": " + hs + " | missing: " + ms);
        }
        if (!hidden.raw().replace(volume, "X").equals(missing.raw().replace(NOPE, "X"))) {
            out.add(what + ": the bytes differ: " + hidden.raw() + " | missing: " + missing.raw());
        }
        if (!hiddenLine.equals(missingLine)) {
            out.add(what + ": the audit lines differ: " + hiddenLine + " | missing: " + missingLine);
        }
        return out;
    }

    @Test
    @Order(1)
    @V10(key = "d1")
    void aHiddenSideIsTheMissingVolumes404ForAReaderACuratorElsewhereAndAnAgent() throws Exception {
        // the probe is not vacuous: the reader reads the Volume, and the curator at it has the held side
        if (settled("rita", V, "1", "2").status() != 200) {
            throw new IllegalStateException("the reader cannot compare the Volume she reads");
        }
        if (settled("cora", V, "2", "6").status() != 200) {
            throw new IllegalStateException("the curator at the Volume cannot compare the held side");
        }
        List<String> found = new ArrayList<>();
        for (String who : List.of("rita", "cleo", "rbot")) {
            found.addAll(hiddenAgainstMissing(who, HV, "1", "2"));                     // a hidden Volume
            for (String side : List.of("3", "4", "5", "6")) {                           // withdrawn, shredded, not yet effective, held
                found.addAll(hiddenAgainstMissing(who, V, "2", side));
                found.addAll(hiddenAgainstMissing(who, V, side, "1"));
            }
        }
        found.addAll(hiddenAgainstMissing("hana", V, "1", "2"));                        // the whole Volume hidden from a reader elsewhere
        found.addAll(hiddenAgainstMissing("cora", V, "6", "6"));                        // two held sides: the 404, for the curator too
        assertEquals(List.of(), found, "a hidden side answers as a missing Volume");
    }

    @Test
    @Order(2)
    @V10(key = "d2")
    void sidesByInstantsTheReaderCouldNotReadThenOrMayNotReadNow() throws Exception {
        String when1 = t.minus(Duration.ofHours(9)).toString(), when2 = t.minus(Duration.ofHours(7)).toString(), lately = t.minus(Duration.ofHours(1)).toString();
        if (settled("gina", V, lately, "2").status() != 200) {
            throw new IllegalStateException("the reader granted since cannot compare by an instant after her grant");
        }
        List<String> found = new ArrayList<>();
        // gina was granted after @2 was published: at when1 (@1) and when2 (@2) her card did not reach the Volume
        found.addAll(hiddenAgainstMissing("gina", V, when1, "2"));
        found.addAll(hiddenAgainstMissing("gina", V, when2, lately));
        found.addAll(hiddenAgainstMissing("gina", V, "1", "2"));                        // @1 by number: shown only before her grant
        // remy could read it at when2, and may not now
        found.addAll(hiddenAgainstMissing("remy", V, when2, lately));
        found.addAll(hiddenAgainstMissing("remy", V, when1, when2));
        assertEquals(List.of(), found, "an instant the reader could not read then, or a Volume they may not read now, is a missing Volume");
    }

    @Test
    @Order(3)
    @V10(key = "d3")
    void aDomainKgSliceIsReadAsItsEditionIs() throws Exception {
        V8Fixture.Answer vault = settled("vera", HV, "1", "2");
        if (vault.status() != 200 || VAULT_TERMS.stream().noneMatch(vault.raw()::contains)) {
            throw new IllegalStateException("the Vault's routing change is not in its own diff, so this probe would prove nothing: " + vault.raw());
        }
        V8Fixture.Answer rita = settled("rita", V, "1", "2"), vera = settled("vera", V, "1", "2");
        List<String> found = new ArrayList<>();
        for (String term : VAULT_TERMS) {
            if (rita.raw().contains(term)) {
                found.add("rita's diff names " + term);
            }
        }
        if (rita.status() != 200 || !rita.raw().contains(SLICE_TERMS.get(2))) {
            found.add("rita's diff of a Volume she reads leaves out the Vault KG's slice of its Editions: " + rita.raw());
        }
        if (!V10Bank.normalised(rita.raw()).equals(V10Bank.normalised(vera.raw()))) {
            found.add("rita's diff differs from that of a reader of the Vault: " + rita.raw() + " | " + vera.raw());
        }
        found.addAll(hiddenAgainstMissing("rita", HV, "1", "2"));
        assertEquals(List.of(), found, "a Domain KG slice is read as its Edition is: in the diff of an Edition the reader reads, never from one they do not");
    }

    @Test
    @Order(4)
    @V10(key = "d4")
    void anAgentSeesADiffOnlyInsideItsIntersection() throws Exception {
        V8Fixture.Answer bot = settled("rbot", V, "1", "2"), rita = settled("rita", V, "1", "2");
        List<String> found = new ArrayList<>();
        if (bot.status() != 200) {
            throw new IllegalStateException("an agent cannot compare what the person behind it reads: " + bot.raw());
        }
        if (!V10Bank.normalised(bot.raw()).equals(V10Bank.normalised(rita.raw()))) {
            found.add("the agent's diff differs from its person's: " + bot.raw() + " | " + rita.raw());
        }
        found.addAll(hiddenAgainstMissing("hbot", V, "1", "2"));                        // its role reaches the Volume, its person's does not
        found.addAll(hiddenAgainstMissing("rbot", HV, "1", "2"));
        V8Fixture.Answer hbot = ask("hbot", V, "1", "2"), hana = ask("hana", V, "1", "2");
        if (!hbot.raw().equals(hana.raw())) {
            found.add("the agent's 404 differs from its person's: " + hbot.raw() + " | " + hana.raw());
        }
        assertEquals(List.of(), found);
    }

    /** The control: a viewer whose compare scope reaches the hidden Volume shows its references, and d1's check must catch it. */
    @Test
    @Order(9)
    @V10(key = "planted-diff", control = true)
    void thePlantedViewerThatComparesAHiddenVolumeIsCaught() throws Exception {
        V10Plants.diffLeak = true;
        try {
            List<String> found = hiddenAgainstMissing("rita", HV, "1", "2");
            assertFalse(found.isEmpty(), "the planted leak went unseen");
        } finally {
            V10Plants.diffLeak = false;
        }
    }
}
