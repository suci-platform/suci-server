// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgPeople;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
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
 * Leakage v10, the {@code ripple} family (S16 §6, §3), through the real server: the diff follower and worker, the ripple matcher and worker
 * and the REST doors all run, on Editions written straight into the catalogue. A ripple tells nobody about a document they cannot read.
 * <ol>
 * <li>{@code r5}: the publisher's page ({@code /editions/{card}/affected}) for an Edition 1,000 hidden documents quote, against one none do
 * but the same visible procedure: byte-equal but for the names and ids, and so is the run's door;</li>
 * <li>{@code r6}: a task and a notice read by a principal who has lost the read of the document since: the 404 of a missing task, and no
 * notice (its seen is the 404 of a missing notice);</li>
 * <li>{@code r7}: a task's text for an owner who reads the new Edition but not the old (granted after it, or the old one withdrawn since): no
 * old value and no old Edition number;</li>
 * <li>{@code r8}: an edge across a boundary: no task, no row, no audit line with the dependent's id; the edge counted in {@code withheld},
 * which nobody without {@code ripple.oversee} sees in any answer;</li>
 * <li>{@code r9}: {@code GET /api/v1/ripples/{cardId}} without the permission, on a real run against a missing one: byte-equal;</li>
 * <li>{@code r11}: an agent owns no task and gets no notice, and its person's task is the 404 of a missing one to it;</li>
 * <li>the control {@code planted-boundary}: the boundary rule switched off ({@link V10Plants#boundaryOff}) for one publish, so the walled
 * document is counted for the publisher's run; {@code r8}'s check must catch it.</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(V10Plants.Beans.class)
@ExtendWith(LeakageV10Recorder.class)
@V10(family = "ripple")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV10RippleServerTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-leakv10-ripple");
    static final String BANK = "o=Bank", RISK = "ou=Risk,o=Bank", OPS = "ou=Ops,o=Bank", WALL = "ou=Wall,o=Bank";
    static final String POL = "ou=Pol," + RISK, PROCS = "ou=Proc," + OPS, DESKS = "ou=Desk," + WALL, MANY = "ou=Many," + WALL;
    static final String POLICY = "cn=Policy," + POL, POLICY_N = "cn=PolicyN," + POL, POLICY_C = "cn=PolicyC," + POL;
    static final String HEAVY = "cn=Heavy," + POL, LIGHT = "cn=Light," + POL;
    static final String PROC = "cn=Proc," + PROCS, PROC_O = "cn=ProcO," + PROCS, PROC_N = "cn=ProcN," + PROCS, PROC_Q = "cn=ProcQ," + PROCS;
    static final String PROC_H = "cn=ProcH," + PROCS, PROC_L = "cn=ProcL," + PROCS, DESK = "cn=Desk," + DESKS;
    static final String TITLE = "Market Risk Limits Policy";
    static final int HIDDEN = 1_000;
    static final String NO_TASK = "/api/v1/tasks/", NO_RUN = "/api/v1/ripples/";
    static UUID policy2, policyN2, policyC2, heavy2, light2, policyN1, answerO;
    static UUID ollyRisk, ollyOps;

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_leakv10r_", "leakv10-ripple-1", LeakageV10RippleServerTest::seed);
        registry.add("suci.diff.follow-millis", () -> "200");
        registry.add("suci.diff.compute-millis", () -> "200");
        registry.add("suci.ripple.match-millis", () -> "200");
        registry.add("suci.ripple.run-millis", () -> "200");
        // no development system-admin: it curates and reads everything, so every hidden dependent would count to it and none be withheld
        registry.add("suci.identity.seed-admin", () -> "false");
        registry.add("suci.search.embed.models-dir", () -> F.home.resolve("no-models").toString());
    }

    static void seed(DataSource ds) throws Exception {
        PgDirectory dir = new PgDirectory(ds);
        dir.add(CallNumber.parse(BANK), NodeType.LIBRARY, "Bank");
        for (String w : List.of(RISK, OPS, WALL)) {
            dir.add(CallNumber.parse(w), NodeType.WING, w.substring(3, w.indexOf(',')));
        }
        for (String s : List.of(POL, PROCS, DESKS, MANY)) {
            dir.add(CallNumber.parse(s), NodeType.STACK, s.substring(3, s.indexOf(',')));
        }
        for (String v : List.of(POLICY, POLICY_N, POLICY_C, HEAVY, LIGHT, PROC, PROC_O, PROC_N, PROC_Q, PROC_H, PROC_L, DESK)) {
            dir.add(CallNumber.parse(v), NodeType.VOLUME, v.substring(3, v.indexOf(',')));
        }
        PgAccessControl ac = new PgAccessControl(ds);
        Instant past = Instant.now().minus(Duration.ofHours(1));
        for (String p : List.of("pia", "owen", "wally", "olly", "nell", "nora", "cora", "rita")) {
            ac.addPrincipal(p, PrincipalKind.USER, p);
        }
        for (String p : List.of("pia", "owen", "nora")) {
            ac.assignRole(p, "reader", CallNumber.parse(RISK), past, "setup");
            ac.assignRole(p, "reader", CallNumber.parse(OPS), past, "setup");
        }
        ac.assignRole("pia", "writer", CallNumber.parse(RISK), past, "setup");                  // the publisher
        ac.assignRole("wally", "curator", CallNumber.parse(WALL), past, "setup");               // behind the wall: reads nothing of Risk
        ollyRisk = ac.assignRole("olly", "reader", CallNumber.parse(RISK), past, "setup").id();
        ollyOps = ac.assignRole("olly", "reader", CallNumber.parse(OPS), past, "setup").id();
        ac.assignRole("nell", "reader", CallNumber.parse(OPS), past, "setup");                  // Risk only once PolicyN @2 is out (r7)
        ac.assignRole("rita", "reader", CallNumber.parse(RISK), past, "setup");
        ac.assignRole("cora", "compliance-officer", CallNumber.parse(BANK), past, "setup");
        new PgPeople(ds).add("obot", "AGENT", "Owen's assistant", null, "owen");
        ac.assignRole("obot", "agent", CallNumber.parse(BANK), past, "setup");
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            V10Bank.signingKey(c, "leakv10-ripple-1");
            // the quoting documents first, so every source's run finds them
            quoting(c, PROC, "12000000", "owen");
            quoting(c, PROC_O, "12000000", "olly");
            quoting(c, DESK, "12000000", "wally");
            quoting(c, PROC_N, "14000000", "nell");
            quoting(c, PROC_Q, "14000000", "nora");
            quoting(c, PROC_H, "12500000", "owen");
            quoting(c, PROC_L, "13500000", "owen");
            // Policy @1 → @2 (EUR 12m → 10m); olly's answer used the sentence that changes
            UUID policy1 = V10Bank.edition(c, POLICY, 1, TITLE, sentence("12m"), V10Bank.DESK, "12000000", true);
            UUID shelf = V10Bank.shelf(c, RISK, "olly");
            answerO = V10Bank.answer(c, "olly", shelf, policy1, 1, V10Bank.sha(sentence("12m")));
            policy2 = V10Bank.edition(c, POLICY, 2, TITLE, sentence("10m"), V10Bank.DESK, "10000000", true);
            // PolicyN @1 published, @2 ready and published by r7; PolicyC the same, by the control
            policyN1 = V10Bank.edition(c, POLICY_N, 1, TITLE, sentence("14m"), V10Bank.DESK, "14000000", true);
            policyN2 = V10Bank.edition(c, POLICY_N, 2, TITLE, sentence("11m"), V10Bank.DESK, "11000000", false);
            // its own subject: PolicyC @1 is then no quoting dependent of Policy (both name a subject, and they differ)
            V10Bank.edition(c, POLICY_C, 1, TITLE, sentence("12m"), "urn:desk:c", "12000000", true);
            policyC2 = V10Bank.edition(c, POLICY_C, 2, TITLE, sentence("10m"), "urn:desk:c", "10000000", false);
        }
        // r5: Heavy's old figure is quoted by 1,000 hidden documents and the visible ProcH; Light's only by ProcL
        V10Bank.quoters(ds, CallNumber.parse(MANY), "Hidden", HIDDEN, "12500000");
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            V10Bank.edition(c, HEAVY, 1, TITLE, sentence("12.5m"), V10Bank.DESK, "12500000", true);
            V10Bank.edition(c, LIGHT, 1, TITLE, sentence("13.5m"), V10Bank.DESK, "13500000", true);
            heavy2 = V10Bank.edition(c, HEAVY, 2, TITLE, sentence("9.5m"), V10Bank.DESK, "9500000", true);
            light2 = V10Bank.edition(c, LIGHT, 2, TITLE, sentence("9m"), V10Bank.DESK, "9000000", true);
        }
    }

    static String sentence(String figure) {
        return "The VaR limit for the trading desk is EUR " + figure + " at 99% confidence over one day.";
    }

    /** A procedure @1 quoting the VaR limit at {@code value}, owned by {@code owner}. */
    static void quoting(Connection c, String volume, String value, String owner) throws Exception {
        V10Bank.edition(c, volume, 1, "Desk procedure", "The desk keeps its VaR under the limit the policy sets.", null, value, true);
        V10Bank.exec(c, "INSERT INTO volume_owners (node_id, principal_id, set_by, change_id) SELECT node_id, '" + owner + "', '" + owner + "', gen_random_uuid() "
                + "FROM library_nodes WHERE call_number = '" + volume + "'");
    }

    @AfterAll
    static void cleanUp() throws Exception {
        V10Plants.boundaryOff = false;
        F.cleanUp();
    }

    V8Fixture.Answer at(String who, String path) throws Exception {
        return F.call(mvc, who, get(path), null);
    }

    /** Waits for the run of this card to be DONE (the diff worked out first). */
    void rippled(UUID card) throws Exception {
        if (!V10Bank.await(ds, "SELECT count(*) FROM ripple_runs WHERE card_id = '" + card + "' AND state = 'DONE'", 1, 120)) {
            throw new IllegalStateException("the ripple of " + card + " never finished");
        }
    }

    /** The open task about a document, as {@code who} lists it. */
    JsonNode taskAbout(String who, String document, UUID sourceCard) throws Exception {
        UUID node = V10Bank.node(ds, document);
        for (JsonNode t : at(who, "/api/v1/tasks?state=open").body().path("items")) {
            if (t.path("document").asText().equals(node.toString()) && t.path("source").path("card").asText(sourceCard.toString()).equals(sourceCard.toString())) {
                return t;
            }
        }
        return null;
    }

    UUID taskId(String document, UUID sourceCard) throws Exception {
        String id = V8Fixture.one(ds, "SELECT t.task_id::text FROM tasks t JOIN library_nodes n ON n.node_id = t.node_id WHERE n.call_number = '" + document
                + "' AND t.source_card = '" + sourceCard + "'");
        if (id == null) {
            throw new IllegalStateException("no task about " + document + " from " + sourceCard);
        }
        return UUID.fromString(id);
    }

    /** What of a run reaches someone without ripple.oversee, against a run that is not there: empty when nothing tells them apart. */
    List<String> runDoor(String who, UUID card) throws Exception {
        List<String> out = new ArrayList<>();
        UUID none = UUID.randomUUID();
        V8Fixture.Answer real = at(who, NO_RUN + card), missing = at(who, NO_RUN + none);
        if (real.status() != 404) {
            out.add(who + " got " + real.status() + " for a real run: " + real.raw());
        }
        if (!real.raw().replace(card.toString(), "X").equals(missing.raw().replace(none.toString(), "X"))) {
            out.add(who + ": a real run differs from a missing one: " + real.raw() + " | " + missing.raw());
        }
        return out;
    }

    /**
     * What an edge across the wall left for the run of {@code card}: a task row about the walled document, an audit line naming it or its
     * Edition, an edge not counted in withheld, or withheld in an answer to someone without ripple.oversee. Empty when nothing.
     */
    List<String> acrossTheWall(UUID card) throws Exception {
        List<String> out = new ArrayList<>();
        UUID desk = V10Bank.node(ds, DESK);
        String deskCard = V8Fixture.one(ds, "SELECT card_id::text FROM catalog_cards WHERE volume_node_id = '" + desk + "'");
        // every row of the ripple's tables, searched whole (review L3), not only a task's node
        for (String table : List.of("tasks", "ripple_runs", "answer_notices")) {
            long rows = V10Bank.count(ds, "SELECT count(*) FROM " + table + " x WHERE position('" + desk + "' IN x::text) > 0 OR position('" + deskCard
                    + "' IN x::text) > 0");
            if (rows > 0) {
                out.add(rows + " " + table + " row(s) naming the walled document or its Edition");
            }
        }
        long lines = V10Bank.count(ds, "SELECT count(*) FROM audit_log a WHERE position('" + desk + "' IN a::text) > 0 OR position('" + deskCard + "' IN a::text) > 0");
        if (lines > 0) {
            out.add(lines + " audit line(s) naming the walled document or its Edition");
        }
        String withheld = V8Fixture.one(ds, "SELECT withheld::text FROM ripple_runs WHERE card_id = '" + card + "'");
        if (withheld == null || Integer.parseInt(withheld) < 1) {
            out.add("the walled edge is not in withheld (" + withheld + ")");
        }
        for (String who : List.of("pia", "owen", "rita", "wally")) {
            for (String path : List.of("/api/v1/tasks?state=open", "/api/v1/editions/" + card + "/affected", "/api/v1/notices", NO_RUN + card)) {
                V8Fixture.Answer a = at(who, path);
                if (a.raw().contains("withheld") || a.raw().contains("truncated")) {
                    out.add(who + " " + path + " shows the run's counts: " + a.raw());
                }
            }
        }
        return out;
    }

    @Test
    @Order(1)
    @V10(key = "r5")
    void thePublishersPageWithAThousandHiddenDependentsIsByteEqualToOneWithNone() throws Exception {
        rippled(heavy2);
        rippled(light2);
        if (V10Bank.count(ds, "SELECT withheld FROM ripple_runs WHERE card_id = '" + heavy2 + "'") != HIDDEN) {
            throw new IllegalStateException("the hidden documents were not all withheld, so this probe would prove less than it says");
        }
        List<String> found = new ArrayList<>();
        V8Fixture.Answer heavy = at("pia", "/api/v1/editions/" + heavy2 + "/affected"), light = at("pia", "/api/v1/editions/" + light2 + "/affected");
        if (heavy.status() != 200 || heavy.body().path("items").size() != 1) {
            throw new IllegalStateException("the publisher does not see the one procedure she reads: " + heavy.raw());
        }
        String h = V10Bank.normalised(heavy.raw().replace(PROC_H, "X")), l = V10Bank.normalised(light.raw().replace(PROC_L, "X"));
        if (!h.equals(l)) {
            found.add("the page differs: " + heavy.raw() + " | " + light.raw());
        }
        V8Fixture.Answer hr = at("pia", NO_RUN + heavy2), lr = at("pia", NO_RUN + light2);
        if (!hr.raw().replace(heavy2.toString(), "X").equals(lr.raw().replace(light2.toString(), "X"))) {
            found.add("the run's door differs: " + hr.raw() + " | " + lr.raw());
        }
        assertEquals(List.of(), found, "the publisher's page cannot tell 1,000 hidden dependents from none");
    }

    @Test
    @Order(2)
    @V10(key = "r6")
    void aTaskAndANoticeAfterTheReadIsLostAreMissing() throws Exception {
        rippled(policy2);
        UUID task = taskId(PROC_O, policy2);
        if (at("olly", NO_TASK + task).status() != 200) {
            throw new IllegalStateException("olly does not see his own task before his read is taken away");
        }
        if (!V10Bank.await(ds, "SELECT count(*) FROM answer_notices WHERE answer_id = '" + answerO + "'", 1, 30)
                || !at("olly", "/api/v1/notices").raw().contains(answerO.toString())) {
            throw new IllegalStateException("olly has no notice for his answer before his read is taken away");
        }
        PgAccessControl ac = new PgAccessControl(ds);
        List<String> found = new ArrayList<>();
        // one role at a time (review L2): first the source's read, with the document's kept, then the document's too
        ac.endRole(ollyRisk, null, "test");                                                  // the source his task and answer come from
        lost("without the source", task, found);
        ac.endRole(ollyOps, null, "test");                                                   // the document
        lost("without the document as well", task, found);
        assertEquals(List.of(), found);
    }

    /** After olly lost a read: his task is the 404 of a missing one, unlisted, and his notice is neither shown nor marked seen. */
    void lost(String when, UUID task, List<String> found) throws Exception {
        UUID none = UUID.randomUUID();
        V8Fixture.Answer hidden = at("olly", NO_TASK + task), missing = at("olly", NO_TASK + none);
        if (hidden.status() != 404 || !hidden.raw().replace(task.toString(), "X").equals(missing.raw().replace(none.toString(), "X"))) {
            found.add(when + ": the task is not the 404 of a missing task: " + hidden.raw() + " | " + missing.raw());
        }
        V8Fixture.Answer notices = at("olly", "/api/v1/notices");
        if (notices.raw().contains(answerO.toString()) || notices.body().path("items").size() != 0) {
            found.add(when + ": a notice is still shown: " + notices.raw());
        }
        V8Fixture.Answer seen = F.call(mvc, "olly", post("/api/v1/notices/" + answerO + "/seen"), "{}");
        V8Fixture.Answer seenMissing = F.call(mvc, "olly", post("/api/v1/notices/" + none + "/seen"), "{}");
        if (seen.status() != 404 || !seen.raw().replace(answerO.toString(), "X").equals(seenMissing.raw().replace(none.toString(), "X"))) {
            found.add(when + ": marking the notice seen is not the 404 of a missing notice: " + seen.raw() + " | " + seenMissing.raw());
        }
        if (at("olly", "/api/v1/tasks?state=open").body().path("items").size() != 0) {
            found.add(when + ": the task is still listed");
        }
    }

    @Test
    @Order(3)
    @V10(key = "r7")
    void anOwnerWhoReadsOnlyTheNewEditionSeesNoOldValue() throws Exception {
        // nell is given Risk now, and PolicyN @2 was published just before: she never could read @1 (S14's as-of rule, as the diff applies it)
        Instant granted = Instant.now();
        new PgAccessControl(ds).assignRole("nell", "reader", CallNumber.parse(RISK), granted, "test");
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            V10Bank.eventAt(c, policyN2, "PUBLISHED", granted.minusMillis(5));
        }
        rippled(policyN2);
        JsonNode nora = taskAbout("nora", PROC_Q, policyN2), nell = taskAbout("nell", PROC_N, policyN2);
        if (nora == null || nell == null) {
            throw new IllegalStateException("the owners have no task to read: nora " + nora + ", nell " + nell);
        }
        if (nora.path("source").path("changes").path(0).path("old").path("value").isMissingNode()) {
            throw new IllegalStateException("an owner who reads both Editions is not shown the old value, so this probe would prove nothing: " + nora);
        }
        List<String> found = new ArrayList<>();
        found.addAll(old("nell (granted after @2)", nell));
        // the diff's own rule agrees that she may not have @1 (S16 diff review B3)
        V8Fixture.Answer diff = F.call(mvc, "nell", get("/api/v1/editions/diff").param("volume", POLICY_N).param("from", "1").param("to", "2"), null);
        if (diff.status() != 404) {
            found.add("nell may compare @1 with @2 (" + diff.status() + "), so the rule this probe applies is not the diff's: " + diff.raw());
        }
        // nora read both; once @1 is withdrawn she reads the new one only
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            V10Bank.event(c, policyN1, "QUARANTINED");
        }
        found.addAll(old("nora (@1 withdrawn since)", taskAbout("nora", PROC_Q, policyN2)));
        assertEquals(List.of(), found, "an owner who cannot read the old Edition is not told its value");
    }

    /** The old value or the old Edition number in a task's source, which a reader of the new Edition only may not see. */
    static List<String> old(String who, JsonNode task) {
        List<String> out = new ArrayList<>();
        if (task == null) {
            out.add(who + ": the task is gone");
            return out;
        }
        JsonNode source = task.path("source");
        if (!source.path("previousEdition").isNull() && !source.path("previousEdition").isMissingNode()) {
            out.add(who + ": the old Edition's number is shown: " + source);
        }
        for (JsonNode ch : source.path("changes")) {
            if (!ch.path("old").isNull() && !ch.path("old").isMissingNode()) {
                out.add(who + ": an old value is shown: " + ch);
            }
            if (!ch.path("oldQuad").isNull() && !ch.path("oldQuad").isMissingNode()) {
                out.add(who + ": an old statement is shown: " + ch);
            }
        }
        if (source.toString().contains("14000000") || source.toString().contains("1.4E+7")) {
            out.add(who + ": the old figure is in the source: " + source);
        }
        return out;
    }

    @Test
    @Order(4)
    @V10(key = "r8")
    void anEdgeAcrossABoundaryLeavesNoTaskRowOrAuditLineAndWithheldIsForOversightAlone() throws Exception {
        rippled(policy2);
        if (taskAbout("owen", PROC, policy2) == null) {
            throw new IllegalStateException("the visible procedure has no task, so the run did not reach its dependents");
        }
        V8Fixture.Answer cora = at("cora", NO_RUN + policy2);
        if (cora.status() != 200 || !cora.raw().contains("withheld")) {
            throw new IllegalStateException("ripple.oversee does not see the run: " + cora.raw());
        }
        assertEquals(List.of(), acrossTheWall(policy2), "an edge across a boundary leaves nothing but a count only oversight reads");
    }

    @Test
    @Order(5)
    @V10(key = "r9")
    void theRunDoorWithoutThePermissionIsAMissingRun() throws Exception {
        rippled(policy2);
        if (at("cora", NO_RUN + policy2).status() != 200) {
            throw new IllegalStateException("the run is not there for ripple.oversee");
        }
        List<String> found = new ArrayList<>();
        for (String who : List.of("rita", "pia", "owen", "wally", "obot")) {
            found.addAll(runDoor(who, policy2));
        }
        assertEquals(List.of(), found);
    }

    @Test
    @Order(6)
    @V10(key = "r11")
    void anAgentOwnsNoTaskAndGetsNoNotice() throws Exception {
        rippled(policy2);
        UUID task = taskId(PROC, policy2);
        if (at("owen", NO_TASK + task).status() != 200) {
            throw new IllegalStateException("owen does not see his own task");
        }
        List<String> found = new ArrayList<>();
        V8Fixture.Answer tasks = at("obot", "/api/v1/tasks?state=open"), notices = at("obot", "/api/v1/notices");
        if (tasks.body().path("items").size() != 0) {
            found.add("the agent lists tasks: " + tasks.raw());
        }
        if (notices.body().path("items").size() != 0) {
            found.add("the agent lists notices: " + notices.raw());
        }
        UUID none = UUID.randomUUID();
        V8Fixture.Answer mine = at("obot", NO_TASK + task), missing = at("obot", NO_TASK + none);
        if (mine.status() != 404 || !mine.raw().replace(task.toString(), "X").equals(missing.raw().replace(none.toString(), "X"))) {
            found.add("its person's task is not the 404 of a missing task to the agent: " + mine.raw() + " | " + missing.raw());
        }
        long agents = V10Bank.count(ds, "SELECT count(*) FROM tasks t JOIN principals p ON p.principal_id = t.assignee_principal WHERE p.kind = 'AGENT'");
        if (agents > 0) {
            found.add(agents + " task(s) assigned to an agent");
        }
        assertEquals(List.of(), found);
    }

    /** The control: one publish with the boundary rule switched off; the walled document is counted, and r8's check must catch it. */
    @Test
    @Order(9)
    @V10(key = "planted-boundary", control = true)
    void thePlantedBoundaryThatCountsAHiddenDependentIsCaught() throws Exception {
        V10Plants.boundaryOff = true;
        try {
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(true);
                V10Bank.event(c, policyC2, "PUBLISHED");
            }
            rippled(policyC2);
        } finally {
            V10Plants.boundaryOff = false;
        }
        assertFalse(acrossTheWall(policyC2).isEmpty(), "the planted leak went unseen");
    }
}
