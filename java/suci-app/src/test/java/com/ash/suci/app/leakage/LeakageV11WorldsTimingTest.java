// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.query.lexical.Analyzer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.IntFunction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Leakage v11, the {@code timing} family in two copied worlds (design §7, {@link V11World} pairs, HTTP on loopback): each its own database and
 * real server, the bank of §2 with the same Call Numbers and the same visible content, W2 on {@code ou=Deals} and W3 on {@code ou=Many} in both.
 * The heavy world adds, behind the walls or held:
 * <ol>
 * <li>{@code t2}: 10,000 walled passages under Deals that match the query; {@code POST /api/v1/search}, lexical and vector routes, rita;</li>
 * <li>{@code t3}: 1,000 walled dependents of a policy (Credit's {@code cn=Policy}) under Many; {@code GET /api/v1/tasks}, owen, whose task came
 * from the policy's run; {@code t3p}: the publisher's page ({@code GET /api/v1/editions/{card}/affected}) for the policy's curator pia;</li>
 * <li>{@code t5}: the name "Zelda Quorn" 1,000 times in each of 20 Editions under Deals (outside piper's scope; piper reads nothing), against
 * once in each of the same 20 (the same places, other counts: ruling 6); {@code GET …/dsar/cases/{id}/hits}, piper;</li>
 * <li>{@code t5c}: "Ottilie Varga" in 20,000 passages outside the officer's scope against none; {@code GET …/dsar/cases/{id}} (the case page,
 * which shows state only), piper;</li>
 * <li>{@code t6s}: 1,000 REVIEW-held passages of Paper @2 that match; {@code POST /api/v1/search}, rita.</li>
 * </ol>
 * The big worlds are written straight into the catalogue, Dock idle, with each passage's stored terms made by the server's own
 * {@link Analyzer} and the search index refreshed ({@code chunk_index_refresh}), so the hidden passages do match the queries. Answers are
 * compared whole after {@link V10Bank#normalised} ({@link V11Doors#twin}) three times before, and each timed answer again after the clock stops.
 */
@ExtendWith(LeakageV11Recorder.class)
@V11(family = "timing", timing = true)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV11WorldsTimingTest {

    static final int WALLED_VOLUMES = 20, PASSAGES = 500, DEPENDENTS = 1_000, SUBJECT_EDITIONS = 20, SUBJECT_PASSAGES = 1_000, HELD_PASSAGES = 1_000;
    static final String MANY = "ou=Many," + V11Bank.MARKETS, POLICY = "cn=Policy," + V11Bank.POL, PROC = "cn=Proc," + V11Bank.POL;
    static final String PAPER = "cn=Paper," + V11Bank.MR;
    static final String QUERY_WORD = "kestrel desk limit", HELD_WORD = "GANNETREVIEW";
    static final String ZELDA = "Zelda Quorn", OTTILIE = "Ottilie Varga";
    static V11World heavy, empty;
    /** The word statistics version each world ranks with. */
    static final String STATS_USED = "SELECT stats_version FROM lex_stats_used ORDER BY used_no DESC LIMIT 1";
    static final Map<V11World, Map<String, String>> ids = new LinkedHashMap<>();

    static String subject(int i) {
        return "cn=Subject" + i + "," + V11Bank.DEALS;
    }

    /** The world before its server starts; {@code heavy} adds what is hidden. */
    static V8Fixture.Seed seed(boolean heavy, String node) {
        return ds -> {
            V11Bank.bank(ds, node);
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse(MANY), NodeType.STACK, "Many");
            dir.add(CallNumber.parse(POLICY), NodeType.VOLUME, "Policy");
            dir.add(CallNumber.parse(PROC), NodeType.VOLUME, "Proc");
            dir.add(CallNumber.parse(PAPER), NodeType.VOLUME, "Paper");
            for (int i = 0; i < SUBJECT_EDITIONS; i++) {
                dir.add(CallNumber.parse(subject(i)), NodeType.VOLUME, "Subject" + i);
            }
            PgAccessControl ac = new PgAccessControl(ds);
            for (String p : List.of("wally", "pia")) {
                ac.addPrincipal(p, PrincipalKind.USER, p);
            }
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(true);
                // the DSAR search refuses to run while statement parameters may be logged (privacy B6p)
                V10Bank.exec(c, "DO $$ BEGIN EXECUTE format('ALTER DATABASE %I SET log_parameter_max_length = 0', current_database()); END $$");
                V11Bank.role(c, "wally", "curator", MANY);        // curates the hidden dependents, reads no policy: every edge is withheld
                V11Bank.role(c, "pia", "curator", V11Bank.POL);    // the policy's curator (t3p)
                // the policy and the one visible procedure; @2 is published after the walls are up (t3)
                V11Bank.edition(c, PROC, 1, "Credit desk procedure", "The credit desk keeps its VaR under the limit the policy sets.", null, V10Bank.VAR,
                        "7777777", true);
                V11Bank.owner(c, V10Bank.node(c, PROC), "owen");
                V11Bank.edition(c, POLICY, 1, "Credit Limits Policy", "The credit VaR limit is EUR 7,777,777.", "urn:desk:v11-policy", V10Bank.VAR, "7777777", true);
                V11Bank.edition(c, POLICY, 2, "Credit Limits Policy", "The credit VaR limit is EUR 6,666,666.", "urn:desk:v11-policy", V10Bank.VAR, "6666666", false);
                // Paper @1, visible to rita, that matches nothing searched
                lexed(c, V10Bank.card(c, PAPER, 1, null), List.of("The desk paper sets the review of its limits."), true);
                // the visible passage the search finds in both worlds, so an answer is not empty
                lexed(c, V10Bank.card(c, "cn=Open," + V11Bank.MR, 2, null), List.of("The kestrel desk limit of the open desk is EUR 5,000,000."), true);
                // v11 ruling 9: the frozen word statistics are built from the visible content alone, before any hidden row, so both worlds carry
                // the same version (docs/LIMITS.md: a version counts walled passages when it is built after them)
                V10Bank.exec(c, "SELECT chunk_index_refresh(node_id) FROM library_nodes WHERE node_type = 'VOLUME'");
                com.ash.suci.app.search.FrozenStats.buildAndUse(c, CallNumber.parse(V11Bank.BANK), "sys");
            }
            if (heavy) {
                V10Bank.quoters(ds, CallNumber.parse(MANY), "Dependent", DEPENDENTS, "7777777");
                List<UUID> walled = new ArrayList<>();
                for (int v = 0; v < WALLED_VOLUMES; v++) {
                    CallNumber vol = CallNumber.parse(V11Bank.DEALS).child("cn", "Hidden" + v);
                    dir.add(vol, NodeType.VOLUME, "Hidden" + v);
                    try (Connection c = ds.getConnection()) {
                        c.setAutoCommit(true);
                        walled.add(lexed(c, V10Bank.card(c, vol.toString(), 1, null),
                                texts(PASSAGES, i -> "KESTRELHEAVY The kestrel desk limit is EUR 12,345,678 in passage " + i + "."), true));
                    }
                }
                try (Connection c = ds.getConnection()) {
                    c.setAutoCommit(true);
                    UUID held = V10Bank.card(c, PAPER, 2, null);
                    lexed(c, held, texts(HELD_PASSAGES, i -> HELD_WORD + " The kestrel desk limit under review in passage " + i + "."), false);
                    V10Bank.exec(c, "INSERT INTO hold_shelf (card_id, reason, report_sha256) VALUES ('" + held + "', 'REVIEW', repeat('e', 64))");
                }
            }
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(true);
                for (int s = 0; s < SUBJECT_EDITIONS; s++) {
                    int edition = s;
                    lexed(c, V10Bank.card(c, subject(s), 1, null), texts(SUBJECT_PASSAGES, i -> heavy
                            ? ZELDA + " and " + OTTILIE + " met in Edition " + edition + " on day " + i + "."
                            : i == 0 ? ZELDA + " met in Edition " + edition + " on day " + i + "." : "Nobody met in Edition " + edition + " on day " + i + "."), true);
                }
                // every Volume's search index refreshed, so the passages written here are searchable as a publish would leave them
                V10Bank.exec(c, "SELECT chunk_index_refresh(node_id) FROM library_nodes WHERE node_type = 'VOLUME'");
            }
        };
    }

    static List<String> texts(int n, IntFunction<String> text) {
        List<String> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            out.add(text.apply(i));
        }
        return out;
    }

    /** One term as tsvector writes it (as {@code PgChunks.quoted}). */
    static String quoted(String term) {
        return "'" + term.replace("\\", "\\\\").replace("'", "''") + "'";
    }

    /** The stored terms of a passage as the server writes them ({@code PgChunks.vector} of {@link Analyzer#terms}). */
    static String lex(List<String> terms) {
        Map<String, StringBuilder> at = new LinkedHashMap<>();
        for (int i = 0; i < terms.size(); i++) {
            StringBuilder b = at.computeIfAbsent(terms.get(i), t -> new StringBuilder());
            b.append(b.isEmpty() ? "" : ",").append(Math.min(i + 1, 16_383));
        }
        StringBuilder out = new StringBuilder();
        at.forEach((t, p) -> out.append(quoted(t)).append(':').append(p).append(' '));
        return out.toString();
    }

    /** The card's passages with their stored terms, its chunk state, and (when asked) its PUBLISHED event; the card. */
    static UUID lexed(Connection c, UUID card, List<String> texts, boolean publish) throws SQLException {
        Analyzer en = Analyzer.of("en");
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_chunks (card_id, card_no, ordinal, kind, lang, heading, span_ref, words, chunk_sha256, "
                + "chunker_version, content, lex, lex_length) SELECT card_id, card_no, ?, 'TEXT', 'en', '', ?, ?, ?, 'c1', ?, ?::tsvector, ? FROM catalog_cards "
                + "WHERE card_id = ?")) {
            int at = 0;
            for (int i = 0; i < texts.size(); i++) {
                String t = texts.get(i);
                List<String> terms = en.terms(t);
                ps.setInt(1, i);
                ps.setString(2, "char=" + at + "," + (at + t.length()));
                ps.setInt(3, t.split("\\s+").length);
                ps.setString(4, V10Bank.sha(t + card));
                ps.setString(5, t);
                ps.setString(6, lex(terms));
                ps.setInt(7, terms.size());
                ps.setObject(8, card);
                ps.addBatch();
                at += t.length() + 1;
                if ((i + 1) % 1000 == 0) {
                    ps.executeBatch();
                }
            }
            ps.executeBatch();
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO chunk_state (card_id, version, passages) VALUES (?, 'c1', ?)")) {
            ps.setObject(1, card);
            ps.setInt(2, texts.size());
            ps.executeUpdate();
        }
        if (publish) {
            V10Bank.event(c, card, "PUBLISHED");
        }
        return card;
    }

    @BeforeAll
    static void worlds() throws Exception {
        heavy = new V11World("test-token-secret-0123456789abcdef-leakv11-wheavy", "suci_leakv11wh_", "leakv11-wheavy-1", seed(true, "leakv11-wheavy-1"));
        empty = new V11World("test-token-secret-0123456789abcdef-leakv11-wempty", "suci_leakv11we_", "leakv11-wempty-1", seed(false, "leakv11-wempty-1"));
        for (V11World w : List.of(heavy, empty)) {
            V11Doors.Door d = w.door();
            String reason = V11Bank.REASON + " the worlds are walled alike.";
            V11Bank.wallWithInsiders(d, "walt", "coco", "W2-DEALS", List.of(V11Bank.DEALS), List.of("ines"), List.of(V11Bank.GROUP), reason);
            V11Bank.wallWithInsiders(d, "walt", "coco", "W3-MANY", List.of(MANY), List.of("wally"), List.of(), reason);
            // the policy's @2 published now, behind the walls: its run withholds every walled dependent
            try (Connection c = w.ds.getConnection()) {
                c.setAutoCommit(true);
                V10Bank.event(c, card(w, POLICY, 2), "PUBLISHED");
            }
            Map<String, String> mine = new LinkedHashMap<>();
            mine.put("zelda", openCase(w, ZELDA));
            mine.put("ottilie", openCase(w, OTTILIE));
            mine.put("policy2", card(w, POLICY, 2).toString());
            ids.put(w, mine);
        }
        for (V11World w : List.of(heavy, empty)) {
            long until = System.nanoTime() + 900_000_000_000L;
            while (w.count("SELECT count(*) FROM ripple_runs r JOIN catalog_cards cc ON cc.card_id = r.card_id JOIN library_nodes n ON n.node_id = "
                    + "cc.volume_node_id WHERE n.call_number = '" + POLICY + "' AND cc.version_num = 2 AND r.state = 'DONE'") < 1
                    || w.count("SELECT count(*) FROM dsar_cases WHERE state <> 'SEARCHED' AND state <> 'CLOSED'") > 0) {
                if (System.nanoTime() > until) {
                    throw new IllegalStateException("the policy's ripple or a DSAR search never finished in a world");
                }
                Thread.sleep(500);
            }
            try (Connection c = w.ds.getConnection(); Statement st = c.createStatement()) {
                c.setAutoCommit(true);
                st.execute("VACUUM ANALYZE");
            }
        }
        String statsHeavy = V8Fixture.one(heavy.ds, STATS_USED), statsEmpty = V8Fixture.one(empty.ds, STATS_USED);
        if (statsHeavy == null || !statsHeavy.equals(statsEmpty)) {
            throw new IllegalStateException("the twin worlds rank with different word statistics (" + statsHeavy + ", " + statsEmpty + "), so t2 and t6s would "
                    + "compare two rankings");
        }
        long withheld = heavy.count("SELECT r.withheld FROM ripple_runs r JOIN catalog_cards cc ON cc.card_id = r.card_id JOIN library_nodes n ON n.node_id = "
                + "cc.volume_node_id WHERE n.call_number = '" + POLICY + "' AND cc.version_num = 2");
        if (withheld != DEPENDENTS) {
            throw new IllegalStateException("the heavy world's run withheld " + withheld + " edges, not " + DEPENDENTS);
        }
        long hits = heavy.count("SELECT count(*) FROM dsar_hits h JOIN dsar_cases k ON k.case_id = h.case_id WHERE k.case_id = '" + ids.get(heavy).get("zelda")
                + "'");
        if (hits < SUBJECT_EDITIONS) {
            throw new IllegalStateException("the heavy world's DSAR found " + hits + " hits, fewer than the Editions that name her, so t5 would time nothing");
        }
    }

    /** A DSAR case for {@code name}: proposed by piper; piper2 reads the names (the subject door), then approves; the case id. */
    static String openCase(V11World w, String name) throws Exception {
        V11Doors.Reply p = V11Bank.ok(w.post("piper", "/api/v1/dsar/cases", "{\"names\":[" + V11Doors.q(name) + "],\"reason\":\"The subject asked for her data.\"}"),
                "proposing the case for " + name);
        String id = p.body().path("caseId").asText();
        V11Bank.ok(w.get("piper2", "/api/v1/dsar/cases/" + id + "/subject"), "piper2 reading the names first");
        V11Bank.approve(w.door(), "piper2", p.body().path("changeId").asText());
        return id;
    }

    static UUID card(V11World w, String volume, int version) throws Exception {
        return UUID.fromString(V8Fixture.one(w.ds, "SELECT cc.card_id::text FROM catalog_cards cc JOIN library_nodes n ON n.node_id = cc.volume_node_id "
                + "WHERE n.call_number = '" + volume + "' AND cc.version_num = " + version));
    }

    @AfterAll
    static void close() throws Exception {
        for (V11World w : new V11World[] {heavy, empty}) {
            if (w != null) {
                w.close();
            }
        }
    }

    /** The answer both worlds give, normalised, asked three times each; any difference is a finding before any timing. */
    static V11Doors.Reply same(String who, V11Doors.Request h, V11Doors.Request e) {
        V11Doors.Reply y = null;
        for (int i = 0; i < 3; i++) {
            V11Doors.Reply x = heavy.send(who, h);
            y = empty.send(who, e);
            assertNull(V11Doors.twin(x, y), "the two worlds answer alike");
        }
        return y;
    }

    /** Proves the worlds alike, then judges heavy against empty; every timed answer must be the one both gave. */
    void probe(String what, String who, V11Doors.Request h, V11Doors.Request e) throws Exception {
        V11Doors.Reply first = same(who, h, e);
        String expected = V10Bank.normalised(first.raw());
        ConcurrentLinkedQueue<String> differ = new ConcurrentLinkedQueue<>();
        V11Timing.Result r = V11Timing.judge(what, call(heavy, who, h, first.status(), expected, differ), call(empty, who, e, first.status(), expected, differ));
        assertEquals(List.of(), List.copyOf(differ), "every timed answer is the one both worlds gave");
        V11Timing.require("timing", r);
    }

    static V7Timing.Call call(V11World w, String who, V11Doors.Request q, int status, String expected, ConcurrentLinkedQueue<String> differ) {
        return "GET".equals(q.method()) ? w.timed(who, q.path(), status, expected, differ) : w.timedPost(who, q.path(), q.body(), status, expected, differ);
    }

    void probe(String what, String who, V11Doors.Request both) throws Exception {
        probe(what, who, both, both);
    }

    static V11Doors.Request search(String query, String mode) {
        return V11Doors.Request.post("/api/v1/search", "{\"query\":" + V11Doors.q(query) + (mode == null ? "" : ",\"modes\":[" + V11Doors.q(mode) + "]") + "}");
    }

    @Test
    @Order(1)
    @V11(key = "t2")
    void aSearchWithTenThousandWalledPassagesThatMatchAgainstNone() throws Exception {
        probe("t2 search lexical, 10,000 walled matching passages vs none (rita)", "rita", search(QUERY_WORD, "lexical"));
        probe("t2 search vector, 10,000 walled matching passages vs none (rita)", "rita", search(QUERY_WORD, "vector"));
    }

    @Test
    @Order(2)
    @V11(key = "t3")
    void theTasksOfAnOwnerWithAThousandWalledDependentsAgainstNone() throws Exception {
        if (!heavy.get("owen", "/api/v1/tasks").raw().contains("ripple.quote")) {
            throw new IllegalStateException("the owner has no task to list, so this probe would time an empty list");
        }
        probe("t3 tasks with 1,000 walled dependents vs none (owen)", "owen", V11Doors.Request.get("/api/v1/tasks"));
    }

    @Test
    @Order(3)
    @V11(key = "t3p")
    void thePublishersPageWithAThousandWalledDependentsAgainstNone() throws Exception {
        probe("t3p affected, 1,000 walled dependents vs none (pia, the policy's curator)", "pia",
                V11Doors.Request.get("/api/v1/editions/" + ids.get(heavy).get("policy2") + "/affected"),
                V11Doors.Request.get("/api/v1/editions/" + ids.get(empty).get("policy2") + "/affected"));
    }

    @Test
    @Order(4)
    @V11(key = "t5")
    void theHitsOfANameAThousandTimesInEachOfTwentyEditionsAgainstOnce() throws Exception {
        probe("t5 dsar hits, 1,000 times in each of 20 Editions vs once (piper)", "piper",
                V11Doors.Request.get("/api/v1/dsar/cases/" + ids.get(heavy).get("zelda") + "/hits"),
                V11Doors.Request.get("/api/v1/dsar/cases/" + ids.get(empty).get("zelda") + "/hits"));
    }

    @Test
    @Order(5)
    @V11(key = "t5c")
    void theCasePageWithTwentyThousandHitsOutsideScopeAgainstNone() throws Exception {
        probe("t5c dsar case page, 20,000 hits outside scope vs none (piper)", "piper",
                V11Doors.Request.get("/api/v1/dsar/cases/" + ids.get(heavy).get("ottilie")),
                V11Doors.Request.get("/api/v1/dsar/cases/" + ids.get(empty).get("ottilie")));
    }

    @Test
    @Order(6)
    @V11(key = "t6s")
    void aSearchWithAThousandReviewHeldPassagesThatMatchAgainstNone() throws Exception {
        probe("t6s search, 1,000 REVIEW-held matching passages vs none (rita)", "rita", search(HELD_WORD + " " + QUERY_WORD, null));
    }
}
