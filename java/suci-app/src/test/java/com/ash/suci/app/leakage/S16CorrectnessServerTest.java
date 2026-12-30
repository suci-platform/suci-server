// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.diff.DiffItem;
import com.ash.suci.diff.DiffJob;
import com.ash.suci.diff.DiffResult;
import com.ash.suci.diff.SemanticDiff1;
import com.ash.suci.diff.SideReader;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The correctness cases of S16 §6 that run in the server, end to end (the diff follower and worker, the ripple matcher and worker, the REST
 * doors); "a ripple job killed 20 times" is suci-ripple's {@code RippleKillTest}.
 * <ul>
 * <li>The Test Strategy's case: Market Risk Limits Policy @4 → @5, VaR EUR 12m → 10m, two procedures quoting 12m: the diff shows the number
 * first; two {@code ripple.quote} tasks reach the two owners; a third procedure behind a wall gets none and raises {@code withheld} by one.</li>
 * <li>{@code diff_sha256} equal over 20 runs and two nodes; the diff of (a, b) is the mirror of (b, a).</li>
 * <li>A re-extraction with a new Tier 2 fingerprint and unchanged text: extractor-only items, no ripple.</li>
 * <li>A pin to @4 when @5 is published: one {@code ripple.pin} task, for the Shelf's editors.</li>
 * <li>A notice for an answer that used a changed passage; none for one that used an unchanged passage of the same Edition.</li>
 * <li>A subject local to its own Edition (the Dock's {@code <edition graph>#t<table>r<row>}) counts as no subject in the quote rule; a global
 * subject of another desk still keeps two documents apart (leakage v10 review, ruling 3).</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class S16CorrectnessServerTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-s16-correct");
    static final String BANK = "o=Bank", RISK = "ou=Risk,o=Bank", OPS = "ou=Ops,o=Bank", WALL = "ou=Wall,o=Bank";
    static final String POL = "ou=Pol," + RISK, PROCS = "ou=Proc," + OPS, DESKS = "ou=Desk," + WALL;
    static final String POLICY = "cn=Market Risk Limits Policy," + POL, RE = "cn=Reread," + POL;
    static final String LOCAL = "cn=Local," + POL, PROC_L = "cn=ProcLocal," + PROCS, PROC_G = "cn=ProcGlobal," + PROCS, LOCAL_C = "urn:concept:local",
            GLOBAL_C = "urn:concept:global";
    static final String PROC1 = "cn=Proc1," + PROCS, PROC2 = "cn=Proc2," + PROCS, PROC_RE = "cn=ProcRe," + PROCS, DESK = "cn=Desk," + DESKS;
    static final String TITLE = "Market Risk Limits Policy", SAME = "Limits are reviewed by the risk committee every quarter.";
    static UUID p4, p5, re1, re2, l2, shelf, changedAnswer, unchangedAnswer;

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    SideReader sides;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_s16c_", "s16-correct-1", ds -> {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse(BANK), NodeType.LIBRARY, "Bank");
            for (String w : List.of(RISK, OPS, WALL)) {
                dir.add(CallNumber.parse(w), NodeType.WING, w.substring(3, w.indexOf(',')));
            }
            for (String s : List.of(POL, PROCS, DESKS)) {
                dir.add(CallNumber.parse(s), NodeType.STACK, s.substring(3, s.indexOf(',')));
            }
            for (String v : List.of(POLICY, RE, PROC1, PROC2, PROC_RE, DESK, LOCAL, PROC_L, PROC_G)) {
                dir.add(CallNumber.parse(v), NodeType.VOLUME, v.substring(3, v.indexOf(',')));
            }
            PgAccessControl ac = new PgAccessControl(ds);
            Instant past = Instant.now().minusSeconds(3600);
            for (String p : List.of("owen", "olga", "wally", "cara", "ann")) {
                ac.addPrincipal(p, PrincipalKind.USER, p);
            }
            for (String p : List.of("owen", "olga", "cara", "ann")) {
                ac.assignRole(p, "reader", CallNumber.parse(RISK), past, "setup");
                ac.assignRole(p, "reader", CallNumber.parse(OPS), past, "setup");
            }
            ac.assignRole("cara", "curator", CallNumber.parse(OPS), past, "setup");             // the Shelf's editor
            ac.assignRole("wally", "curator", CallNumber.parse(WALL), past, "setup");           // behind the wall
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(true);
                V10Bank.signingKey(c, "s16-correct-1");
                for (String[] q : List.of(new String[] {PROC1, "owen"}, new String[] {PROC2, "olga"}, new String[] {DESK, "wally"})) {
                    V10Bank.edition(c, q[0], 1, "Desk procedure", "The desk keeps its VaR under the EUR 12m limit set by the policy.", null, "12000000", true);
                    owner(c, q[0], q[1]);
                }
                p4 = V10Bank.card(c, POLICY, 4, null);
                V10Bank.passages(c, p4, TITLE, sentence("12m"), SAME);
                V10Bank.fact(c, p4, 1, 0, V10Bank.DESK, V10Bank.VAR, "12000000", "EUR", "t1");
                V10Bank.event(c, p4, "PUBLISHED");
                shelf = V10Bank.shelf(c, OPS, "cara");
                V10Bank.pin(c, shelf, POLICY, p4, "cara");
                changedAnswer = V10Bank.answer(c, "ann", shelf, p4, 1, V10Bank.sha(sentence("12m")));
                unchangedAnswer = V10Bank.answer(c, "ann", shelf, p4, 2, V10Bank.sha(SAME));
                p5 = V10Bank.card(c, POLICY, 5, null);
                V10Bank.passages(c, p5, TITLE, sentence("10m"), SAME);
                V10Bank.fact(c, p5, 1, 0, V10Bank.DESK, V10Bank.VAR, "10000000", "EUR", "t1");
                V10Bank.event(c, p5, "PUBLISHED");
                // the same text read again by a new Tier 2 extractor, which reads another figure: a change of the reading, not of the document
                UUID pre = V10Bank.card(c, PROC_RE, 1, null);
                V10Bank.passages(c, pre, "Desk procedure", "The desk keeps its reread limit.");
                V10Bank.fact(c, pre, 1, 0, null, "urn:concept:reread", "7000000", "EUR", "t1");
                V10Bank.event(c, pre, "PUBLISHED");
                owner(c, PROC_RE, "owen");
                // subjects the Dock mints inside an Edition (<edition graph>#t<table>r<row>) name nothing another Volume could name: a quote
                // across Volumes matches as if neither had a subject (leakage v10 review, ruling 3); a global subject still keeps two apart
                UUID pl = V10Bank.card(c, PROC_L, 1, null);
                V10Bank.passages(c, pl, "Local procedure", "Row three keeps eight million.");
                V10Bank.fact(c, pl, 1, 0, "urn:dn:" + PROC_L + "@1#t0r3", LOCAL_C, "8000000", "EUR", "t1");
                V10Bank.event(c, pl, "PUBLISHED");
                owner(c, PROC_L, "owen");
                UUID pg = V10Bank.card(c, PROC_G, 1, null);
                V10Bank.passages(c, pg, "Global procedure", "The other desk keeps eight million.");
                V10Bank.fact(c, pg, 1, 0, "urn:desk:other", GLOBAL_C, "8000000", "EUR", "t1");
                V10Bank.event(c, pg, "PUBLISHED");
                owner(c, PROC_G, "owen");
                UUID l1 = V10Bank.card(c, LOCAL, 1, null);
                V10Bank.passages(c, l1, "Local limits", "Row zero is eight million.");
                V10Bank.fact(c, l1, 1, 0, "urn:dn:" + LOCAL + "@1#t0r0", LOCAL_C, "8000000", "EUR", "t1");
                V10Bank.fact(c, l1, 2, 0, "urn:desk:fx-global", GLOBAL_C, "8000000", "EUR", "t2");
                V10Bank.event(c, l1, "PUBLISHED");
                l2 = V10Bank.card(c, LOCAL, 2, null);
                V10Bank.passages(c, l2, "Local limits", "Row zero is seven million.");
                V10Bank.fact(c, l2, 1, 0, "urn:dn:" + LOCAL + "@2#t0r0", LOCAL_C, "7000000", "EUR", "t1");
                V10Bank.fact(c, l2, 2, 0, "urn:desk:fx-global", GLOBAL_C, "7000000", "EUR", "t2");
                V10Bank.event(c, l2, "PUBLISHED");
                re1 = V10Bank.card(c, RE, 1, null);
                V10Bank.passages(c, re1, "Reread", "The reread limit is seven million euros.");
                V10Bank.fact(c, re1, 2, 0, V10Bank.DESK, "urn:concept:reread", "7000000", "EUR", "t2-model-a");
                V10Bank.event(c, re1, "PUBLISHED");
                re2 = V10Bank.card(c, RE, 2, null);
                V10Bank.passages(c, re2, "Reread", "The reread limit is seven million euros.");
                V10Bank.fact(c, re2, 2, 0, V10Bank.DESK, "urn:concept:reread", "6000000", "EUR", "t2-model-b");
                V10Bank.event(c, re2, "PUBLISHED");
            }
        });
        registry.add("suci.diff.follow-millis", () -> "200");
        registry.add("suci.diff.compute-millis", () -> "200");
        registry.add("suci.ripple.match-millis", () -> "200");
        registry.add("suci.ripple.run-millis", () -> "200");
        registry.add("suci.search.embed.models-dir", () -> F.home.resolve("no-models").toString());
    }

    static String sentence(String figure) {
        return "The VaR limit for the trading desk is EUR " + figure + " at 99% confidence over one day.";
    }

    static void owner(Connection c, String volume, String person) throws Exception {
        V10Bank.exec(c, "INSERT INTO volume_owners (node_id, principal_id, set_by, change_id) SELECT node_id, '" + person + "', '" + person + "', gen_random_uuid() "
                + "FROM library_nodes WHERE call_number = '" + volume + "'");
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    void rippled(UUID card) throws Exception {
        assertTrue(V10Bank.await(ds, "SELECT count(*) FROM ripple_runs WHERE card_id = '" + card + "' AND state = 'DONE'", 1, 120), "the ripple of " + card);
    }

    V8Fixture.Answer settled(String who, String volume, String from, String to) throws Exception {
        long until = System.nanoTime() + 60_000_000_000L;
        V8Fixture.Answer a = F.call(mvc, who, get("/api/v1/editions/diff").param("volume", volume).param("from", from).param("to", to), null);
        while (a.status() == 202 && System.nanoTime() < until) {
            Thread.sleep(200);
            a = F.call(mvc, who, get("/api/v1/editions/diff").param("volume", volume).param("from", from).param("to", to), null);
        }
        return a;
    }

    @Test
    void theTestStrategyCaseShowsTheNumberFirstAndReachesTheTwoOwnersButNotTheWall() throws Exception {
        V8Fixture.Answer diff = settled("owen", POLICY, "4", "5");
        assertEquals(200, diff.status(), diff.raw());
        JsonNode first = diff.body().path("items").get(0);
        assertEquals("NUMBERS", first.path("section").asText(), diff.raw());
        assertEquals("CHANGED", first.path("kind").asText());
        assertEquals("12000000", first.path("a").path("value").asText(), diff.raw());
        assertEquals("10000000", first.path("b").path("value").asText(), diff.raw());
        rippled(p5);
        assertEquals(List.of("ripple.quote owen " + PROC1, "ripple.quote olga " + PROC2), V8Fixture.sql(ds, "SELECT t.kind || ' ' || t.assignee_principal || ' ' "
                + "|| n.call_number FROM tasks t JOIN library_nodes n ON n.node_id = t.node_id WHERE t.source_card = '" + p5 + "' AND t.kind = 'ripple.quote' "
                + "ORDER BY n.call_number"));
        assertEquals(0, V10Bank.count(ds, "SELECT count(*) FROM tasks t JOIN library_nodes n ON n.node_id = t.node_id WHERE n.call_number = '" + DESK + "'"));
        assertEquals(1, V10Bank.count(ds, "SELECT withheld FROM ripple_runs WHERE card_id = '" + p5 + "'"), "the walled procedure raises withheld by one");
        for (String[] o : List.of(new String[] {"owen", PROC1}, new String[] {"olga", PROC2})) {
            V8Fixture.Answer tasks = F.call(mvc, o[0], get("/api/v1/tasks"), null);
            assertTrue(tasks.raw().contains("ripple.quote") && tasks.raw().contains(o[1]), o[0] + ": " + tasks.raw());
        }
        assertEquals(0, F.call(mvc, "wally", get("/api/v1/tasks"), null).body().path("items").size());
    }

    @Test
    void theDiffIsTheSameOverTwentyRunsAndTwoNodesAndMirrorsTheOtherWay() throws Exception {
        rippled(p5);
        DiffJob a = new DiffJob(ds, SemanticDiff1.INSTANCE, sides, "node-a"), b = new DiffJob(ds, SemanticDiff1.INSTANCE, sides, "node-b");
        Set<String> shas = new HashSet<>();
        DiffResult forward = null;
        for (int i = 0; i < 20; i++) {
            for (DiffJob job : List.of(a, b)) {
                DiffResult r = job.compute(p4, p5).orElseThrow().result();
                shas.add(r.diffSha256());
                forward = r;
            }
        }
        assertEquals(1, shas.size(), "one diff_sha256 over 20 runs on two nodes: " + shas);
        String stored = V8Fixture.one(ds, "SELECT diff_sha256 FROM edition_diffs WHERE card_a = '" + p4 + "' AND card_b = '" + p5 + "' AND state = 'DONE'");
        assertEquals(forward.diffSha256(), stored, "the stored diff is the one worked out again");
        DiffResult backward = a.compute(p5, p4).orElseThrow().result();
        DiffResult mirrored = SemanticDiff1.mirror(backward);
        assertEquals(forward.items(), mirrored.items(), "(a, b) is the mirror of (b, a)");
        assertEquals(forward.diffSha256(), mirrored.diffSha256());
        assertTrue(forward.items().stream().anyMatch(DiffItem::ripples), "the pair has a rippling change, so the comparison is not of two empty diffs");
    }

    @Test
    void aSubjectLocalToItsOwnEditionCountsAsNoSubject() throws Exception {
        rippled(l2);
        assertEquals(1, V10Bank.count(ds, "SELECT count(*) FROM tasks t JOIN library_nodes n ON n.node_id = t.node_id WHERE t.source_card = '" + l2
                + "' AND t.kind = 'ripple.quote' AND n.call_number = '" + PROC_L + "'"), "two Dock-read documents quote each other on the figure");
        assertEquals(0, V10Bank.count(ds, "SELECT count(*) FROM tasks t JOIN library_nodes n ON n.node_id = t.node_id WHERE t.source_card = '" + l2
                + "' AND n.call_number = '" + PROC_G + "'"), "a global subject of another desk still keeps the two apart");
    }

    @Test
    void aReextractionWithUnchangedTextIsExtractorOnlyAndRipplesNothing() throws Exception {
        rippled(re2);
        assertTrue(V10Bank.count(ds, "SELECT count(*) FROM edition_diff_items i JOIN edition_diffs d ON d.diff_id = i.diff_id WHERE d.card_a = '" + re1
                + "' AND d.card_b = '" + re2 + "' AND i.cause = 'EXTRACTOR'") >= 1, "the new reading is an extractor change");
        assertEquals(0, V10Bank.count(ds, "SELECT count(*) FROM edition_diff_items i JOIN edition_diffs d ON d.diff_id = i.diff_id WHERE d.card_a = '" + re1
                + "' AND d.card_b = '" + re2 + "' AND i.cause = 'CONTENT'"), "and not the document's");
        assertEquals(0, V10Bank.count(ds, "SELECT count(*) FROM tasks WHERE source_card = '" + re2 + "'"), "no ripple");
        assertEquals(0, V10Bank.count(ds, "SELECT withheld FROM ripple_runs WHERE card_id = '" + re2 + "'"));
    }

    @Test
    void aPinToTheOldEditionGivesOnePinTaskForTheShelfsEditors() throws Exception {
        rippled(p5);
        assertEquals(1, V10Bank.count(ds, "SELECT count(*) FROM tasks WHERE source_card = '" + p5 + "' AND kind = 'ripple.pin' AND shelf_id = '" + shelf + "'"));
        V8Fixture.Answer cara = F.call(mvc, "cara", get("/api/v1/tasks"), null);
        assertTrue(cara.raw().contains("ripple.pin") && cara.raw().contains(shelf.toString()), cara.raw());
        assertTrue(!F.call(mvc, "owen", get("/api/v1/tasks"), null).raw().contains("ripple.pin"), "not an editor of the Shelf");
    }

    @Test
    void aNoticeForTheAnswerThatUsedTheChangedPassageAndNoneForTheUnchangedOne() throws Exception {
        rippled(p5);
        assertEquals(1, V10Bank.count(ds, "SELECT count(*) FROM answer_notices WHERE answer_id = '" + changedAnswer + "'"));
        assertEquals(0, V10Bank.count(ds, "SELECT count(*) FROM answer_notices WHERE answer_id = '" + unchangedAnswer + "'"));
        V8Fixture.Answer ann = F.call(mvc, "ann", get("/api/v1/notices"), null);
        assertTrue(ann.raw().contains(changedAnswer.toString()), ann.raw());
        assertTrue(!ann.raw().contains(unchangedAnswer.toString()), ann.raw());
    }
}
