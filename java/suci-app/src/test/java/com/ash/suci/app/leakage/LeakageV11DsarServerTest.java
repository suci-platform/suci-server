// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.records.DsarSearchJob;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgChunks;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.query.lexical.Analyzer;
import com.fasterxml.jackson.databind.JsonNode;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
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
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Leakage v11, family {@code dsar} (design §6.5): outside the officer's scope a DSAR case shows places, never counts, positions or words.
 *
 * <p>A case for Zelda Quorn, proposed by {@code piper}, opened by {@code piper2} after reading its names (B1p). She is named in {@code cn=Open}
 * (an Edition published through the Dock, which {@code piper} is given a read of: the live side), once at passage 3 of a new Edition of the
 * walled {@code cn=Limits} ({@code Limits@3}: the bank's {@code @1} and {@code @2} are left as they are), fifty times in a new Edition of
 * {@code cn=Falcon} behind the Stack's wall ({@code Falcon@2}), and in a fact, a Tier 2 mention and a Tier 3 relation of {@code Falcon@2}
 * (privacy B5p), and in a REVIEW-held Edition ({@code d9}). Limits is owned by {@code otto} (inside W1) and Falcon by {@code ines} (inside W2):
 * each gets the review task of its Edition. The catalogue rows are written straight (the Dock is not under test), with their stored terms made
 * by the server's own analyzer, so the DSAR search finds the phrase as it would in a published Edition.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith({LeakageV11Recorder.class, OutputCaptureExtension.class})
@V11(family = "dsar")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV11DsarServerTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-leakv11-dsar");
    static final String NODE = "leakv11-dsar-1";
    static final String HELDVOL = "cn=Heldvol," + V11Bank.MR, PLOVER = "cn=Plover," + V11Bank.MR;
    /** The family's canaries: the passage word, the titles, the clause text and the subject's name forms. */
    static final String WORD = "PELICANDSAR", TITLE = "Pelican Subject Memorandum", CLAUSE = "signed the Falcon side letter";
    static final List<String> NAMES = List.of("Zelda Quorn", "Quorn, Zelda", "ZQ-778812");
    static final String REASON = "REASONPELICAN an article 15 request from the subject.";
    static final List<String> CANARIES = List.of(WORD, TITLE, CLAUSE, "Zelda Quorn", "Quorn, Zelda", "ZQ-778812", "Yorick Pell", "Xenia Moss");
    /** The only fields a row outside the caller's scope may carry (B2p, ruling 6). */
    static final Set<String> PLACE = Set.of("callNumber", "edition", "kind", "review", "readable");
    /** The fields a case page may carry: state, never a duration, a count or a progress (d6). */
    static final Set<String> CASE_PAGE = Set.of("caseId", "state", "openedBy", "proposedAt", "openedAt", "expiresAt", "closedAt");

    static UUID limits3, falcon2, held1;
    static String open2, plover1;
    static UUID wall1, wall2;
    static String caseZ, caseY, caseX, caseP, erasure, taskOtto, taskInes, hitInes;
    static boolean built;

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    DsarSearchJob searchJob;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_leakv11d_", NODE, LeakageV11DsarServerTest::seed);
        // CONFIGURATION: Sūci's sessions never log statement parameters (the DSAR search refuses otherwise: B6p)
        try (Connection c = DriverManager.getConnection(F.admin, F.user, F.pw); Statement st = c.createStatement()) {
            st.execute("ALTER DATABASE " + F.name + " SET log_parameter_max_length = 0");
        }
        registry.add("suci.search.embed.models-dir", () -> F.home.resolve("no-models").toString());
        // the search and the sweep wait for the test to drive them, so each probe knows what state a case is in
        registry.add("suci.dsar.search-first-seconds", () -> "86400");
        registry.add("suci.retention.sweep-first-seconds", () -> "86400");
    }

    static void seed(DataSource ds) throws Exception {
        V11Bank.Seeded s = V11Bank.bank(ds, NODE);
        PgDirectory dir = new PgDirectory(ds);
        dir.add(CallNumber.parse(HELDVOL), NodeType.VOLUME, "Heldvol");
        dir.add(CallNumber.parse(PLOVER), NodeType.VOLUME, "Plover");
        PgAccessControl ac = new PgAccessControl(ds);
        ac.addPrincipal("erin", PrincipalKind.USER, "erin");
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            // erin proposes erasures and manages no case: naming a case must tell her nothing (L4p)
            V10Bank.exec(c, "INSERT INTO roles (role_id, display_name, level, built_in, description) VALUES ('v11-erasure', 'Erasure proposals only', 'PLATFORM', "
                    + "FALSE, 'leakage v11: erasure.propose alone')");
            V10Bank.exec(c, "INSERT INTO role_permissions VALUES ('v11-erasure', 'erasure.propose')");
            V11Bank.role(c, "erin", "v11-erasure", "");
            // the officer reads cn=Open and nothing else: the live side (d-live)
            V11Bank.role(c, "piper", "reader", V11Bank.OPEN);
            V11Bank.owner(c, s.node(V11Bank.FALCON), "ines");
            limits3 = V10Bank.card(c, V11Bank.LIMITS, 3, null);
            passage(c, limits3, 0, TITLE);
            passage(c, limits3, 1, "The Kestrel desk limit is unchanged this quarter.");
            passage(c, limits3, 2, "Stops are reviewed weekly by the market risk desk.");
            passage(c, limits3, 3, WORD + " The desk's counterparty contact is Zelda Quorn for the quarter.");
            state(c, limits3, 4);
            V10Bank.event(c, limits3, "PUBLISHED");
            falcon2 = V10Bank.card(c, V11Bank.FALCON, 2, null);
            for (int i = 0; i < 50; i++) {
                String extra = i == 0 ? " Yorick Pell witnessed it." : i == 7 ? " The draft was kept apart." : "";
                passage(c, falcon2, i, WORD + " Zelda Quorn " + CLAUSE + ", clause " + i + "." + extra);
            }
            passage(c, falcon2, 50, "Xenia Moss reviewed the term sheet alone.");
            state(c, falcon2, 51);
            fact(c, falcon2, "ZQ-778812");
            V10Bank.exec(c, "INSERT INTO extractions (card_id, tier, ordinal, kind, label, value, span_ref) VALUES ('" + falcon2 + "', 2, 0, 'ENTITY', 'PERSON', "
                    + "'{\"text\":\"Zelda Quorn\",\"score\":0.91}'::jsonb, 'char=0,1'), ('" + falcon2 + "', 3, 0, 'RELATION', 'counterparty', "
                    + "'{\"subject\":\"Zelda Quorn\",\"object\":\"Falcon\"}'::jsonb, 'char=0,1')");
            V10Bank.event(c, falcon2, "PUBLISHED");
            // a REVIEW-held Edition naming her (d9): committed, never published, on the Hold Shelf with reason REVIEW
            held1 = V10Bank.card(c, HELDVOL, 1, null);
            passage(c, held1, 0, WORD + " The held draft names Zelda Quorn as the buyer.");
            state(c, held1, 1);
            V10Bank.exec(c, "INSERT INTO hold_shelf (card_id, reason, report_sha256) VALUES ('" + held1 + "', 'REVIEW', repeat('d', 64))");
            V10Bank.grantsRecordedWhenValid(c);
        }
    }

    /** One passage with its stored terms made by the server's analyzer, as the Dock stores them (the DSAR search reads {@code lex}). */
    static void passage(Connection c, UUID card, int ordinal, String text) throws SQLException {
        List<String> terms = Analyzer.of("en").terms(text);
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_chunks (card_id, card_no, ordinal, kind, lang, heading, span_ref, words, chunk_sha256, "
                + "chunker_version, content, lex, lex_length) SELECT card_id, card_no, ?, 'TEXT', 'en', '', ?, ?, ?, 'c1', ?, ?::tsvector, ? FROM catalog_cards "
                + "WHERE card_id = ?")) {
            ps.setInt(1, ordinal);
            ps.setString(2, "char=" + (ordinal * 200) + "," + (ordinal * 200 + text.length()));
            ps.setInt(3, text.split("\\s+").length);
            ps.setString(4, V10Bank.sha(text + card));
            ps.setString(5, text);
            ps.setString(6, vector(terms));
            ps.setInt(7, terms.size());
            ps.setObject(8, card);
            ps.executeUpdate();
        }
    }

    /** The terms as a tsvector with positions ({@code PgChunks.vector}, which is the store's own and not public). */
    static String vector(List<String> terms) {
        Map<String, StringBuilder> at = new LinkedHashMap<>();
        for (int i = 0; i < terms.size(); i++) {
            StringBuilder b = at.computeIfAbsent(terms.get(i), t -> new StringBuilder());
            b.append(b.isEmpty() ? "" : ",").append(Math.min(i + 1, 16_383));
        }
        StringBuilder out = new StringBuilder();
        at.forEach((t, p) -> out.append(PgChunks.quoted(t)).append(':').append(p).append(' '));
        return out.toString();
    }

    static void state(Connection c, UUID card, int passages) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO chunk_state (card_id, version, passages) VALUES (?, 'c1', ?)")) {
            ps.setObject(1, card);
            ps.setInt(2, passages);
            ps.executeUpdate();
        }
    }

    /** A fact whose written value is an identifier of hers (the search reads {@code value_text}). */
    static void fact(Connection c, UUID card, String valueText) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO facts (card_id, tier, ordinal, kind, subject_iri, concept_iri, op, value, value_text, currency, "
                + "span_ref, extractor) VALUES (?, 1, 0, 'AMOUNT', 'urn:desk:v11-dsar', 'urn:concept:v11-dsar', '=', 1, ?, 'EUR', 'char=0,1', 't1')")) {
            ps.setObject(1, card);
            ps.setString(2, valueText);
            ps.executeUpdate();
        }
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    // ------------------------------------------------------------------------------------------------------------------------ the world

    V11Doors.Door door() {
        return new V11Mvc(mvc, F);
    }

    /** Proposes a case as {@code piper}: [caseId, changeId]. */
    String[] propose(List<String> names) throws Exception {
        V11Doors.Reply r = V11Bank.ok(door().post("piper", "/api/v1/dsar/cases", "{\"names\":" + V11Doors.JSON.writeValueAsString(names) + ",\"reason\":"
                + V11Doors.q(REASON) + "}"), "proposing a case");
        return new String[] {r.body().path("caseId").asText(), r.body().path("changeId").asText()};
    }

    /** Opens a proposed case the ruled way: {@code approver} reads its names first (an audited subject.read), then approves. */
    void open(String[] made, String approver) {
        V11Bank.ok(door().get(approver, "/api/v1/dsar/cases/" + made[0] + "/subject"), approver + " reading the names");
        V11Bank.approve(door(), approver, made[1]);
    }

    String state(String caseId) throws Exception {
        return V8Fixture.one(ds, "SELECT state FROM dsar_cases WHERE case_id = '" + caseId + "'");
    }

    /** Runs the search queue until the case is SEARCHED (a refused or failed attempt waits its pause and runs again), at most two minutes. */
    void searched(String caseId) throws Exception {
        long until = System.nanoTime() + 120_000_000_000L;
        while (!"SEARCHED".equals(state(caseId))) {
            if (System.nanoTime() > until) {
                throw new IllegalStateException("case " + caseId + " was never searched; it is " + state(caseId));
            }
            searchJob.run();
            Thread.sleep(200);
        }
    }

    String task(String caseId, UUID card) throws Exception {
        return V8Fixture.one(ds, "SELECT task_id::text FROM tasks WHERE kind = 'dsar.review' AND subject_id = '" + caseId + "' AND card_id = '" + card + "' AND state = 'OPEN'");
    }

    synchronized void world() throws Exception {
        if (built) {
            return;
        }
        V11Doors.Door d = door();
        wall1 = V11Bank.wallWithInsiders(d, "adam", "coco", "W-LIMITS", List.of(V11Bank.LIMITS), List.of("ines", "otto"), List.of(V11Bank.GROUP),
                "The Kestrel limits are walled during the deal.");
        wall2 = V11Bank.wallWithInsiders(d, "adam", "coco", "W-DEALS", List.of(V11Bank.DEALS), List.of("ines"), List.of(V11Bank.GROUP),
                "The deals are walled during the deal.");
        // cn=Open through the real Dock (the content door reads the lake), and cn=Plover for an erasure request that waits
        open2 = F.publish(mvc, "cora", V11Bank.OPEN, V8Fixture.doc("Open Desk Contacts", WORD + " The open desk's contact is Zelda Quorn this quarter."),
                "INTERNAL", null).path("cardId").asText();
        plover1 = F.publish(mvc, "cora", PLOVER, V8Fixture.doc("Plover Notes", "The plover desk settles nightly."), "INTERNAL", null).path("cardId").asText();
        String[] z = propose(NAMES);
        open(z, "piper2");
        caseZ = z[0];
        String[] y = propose(List.of("Yorick Pell"));
        open(y, "piper2");
        caseY = y[0];
        String[] x = propose(List.of("Xenia Moss"));
        open(x, "piper2");
        caseX = x[0];
        searched(caseZ);
        searched(caseY);
        searched(caseX);
        caseP = propose(List.of("Pandora Lisle"))[0];             // stays PROPOSED: the subject door's case
        erasure = V11Bank.ok(d.post("piper", "/api/v1/erasures", "{\"basis\":\"ORDER\",\"cards\":[" + V11Doors.q(plover1) + "]}"), "proposing an erasure")
                .body().path("erasureId").asText();
        taskOtto = task(caseZ, limits3);
        taskInes = task(caseZ, falcon2);
        if (taskOtto == null || taskInes == null) {
            throw new IllegalStateException("the search made no review task for Limits@3 (" + taskOtto + ") or Falcon@2 (" + taskInes + ")");
        }
        JsonNode inesHits = V11Bank.ok(d.get("ines", "/api/v1/dsar/tasks/" + taskInes), "ines's task").body().path("hits");
        hitInes = inesHits.get(0).path("hitId").asText();
        built = true;
    }

    // ------------------------------------------------------------------------------------------------------------------------ judges

    /** One door asked as a hidden thing and as a missing one; {@code hs}/{@code ms} are the ids each names. */
    record Pair(String name, V11Doors.Request hidden, V11Doors.Request missing, String hs, String ms, boolean malformed) {
    }

    List<Pair> privacyDoors() {
        String rc = UUID.randomUUID().toString(), rh = UUID.randomUUID().toString(), rt = UUID.randomUUID().toString(), re = UUID.randomUUID().toString();
        List<Pair> p = new ArrayList<>();
        p.add(new Pair("case", V11Doors.Request.get("/api/v1/dsar/cases/" + caseZ), V11Doors.Request.get("/api/v1/dsar/cases/" + rc), caseZ, rc, false));
        p.add(new Pair("hits", V11Doors.Request.get("/api/v1/dsar/cases/" + caseZ + "/hits"), V11Doors.Request.get("/api/v1/dsar/cases/" + rc + "/hits"), caseZ, rc,
                false));
        p.add(new Pair("close", V11Doors.Request.post("/api/v1/dsar/cases/" + caseZ + "/close", "{}"), V11Doors.Request.post("/api/v1/dsar/cases/" + rc + "/close",
                "{}"), caseZ, rc, false));
        p.add(new Pair("subject", V11Doors.Request.get("/api/v1/dsar/cases/" + caseP + "/subject"), V11Doors.Request.get("/api/v1/dsar/cases/" + rc + "/subject"),
                caseP, rc, false));
        p.add(new Pair("review", V11Doors.Request.post("/api/v1/dsar/cases/" + caseZ + "/hits/" + hitInes + "/review", "{\"review\":\"INCLUDED\"}"),
                V11Doors.Request.post("/api/v1/dsar/cases/" + rc + "/hits/" + rh + "/review", "{\"review\":\"INCLUDED\"}"), hitInes, rh, false));
        p.add(new Pair("review malformed", V11Doors.Request.post("/api/v1/dsar/cases/" + caseZ + "/hits/" + hitInes + "/review", "{\"review\":\"MAYBE\"}"),
                V11Doors.Request.post("/api/v1/dsar/cases/" + rc + "/hits/" + rh + "/review", "{\"review\":\"MAYBE\"}"), hitInes, rh, true));
        p.add(new Pair("task", V11Doors.Request.get("/api/v1/dsar/tasks/" + taskOtto), V11Doors.Request.get("/api/v1/dsar/tasks/" + rt), taskOtto, rt, false));
        p.add(new Pair("erasure", V11Doors.Request.get("/api/v1/erasures/" + erasure), V11Doors.Request.get("/api/v1/erasures/" + re), erasure, re, false));
        p.add(new Pair("erasure approve", V11Doors.Request.post("/api/v1/erasures/" + erasure + "/approve", "{}"), V11Doors.Request.post("/api/v1/erasures/" + re
                + "/approve", "{}"), erasure, re, false));
        p.add(new Pair("erasure destroy", V11Doors.Request.post("/api/v1/erasures/" + erasure + "/editions/" + plover1 + "/destroy", "{}"),
                V11Doors.Request.post("/api/v1/erasures/" + re + "/editions/" + rc + "/destroy", "{}"), erasure, re, false));
        p.add(new Pair("erasure naming a case", V11Doors.Request.post("/api/v1/erasures", "{\"basis\":\"DSAR\",\"caseId\":" + V11Doors.q(caseZ) + ",\"cards\":["
                + V11Doors.q(plover1) + "]}"), V11Doors.Request.post("/api/v1/erasures", "{\"basis\":\"DSAR\",\"caseId\":" + V11Doors.q(rc) + ",\"cards\":["
                        + V11Doors.q(plover1) + "]}"), caseZ, rc, false));
        p.add(new Pair("erasure malformed", V11Doors.Request.post("/api/v1/erasures", "{\"basis\":\"NONE\",\"caseId\":" + V11Doors.q(caseZ) + ",\"cards\":[]}"),
                V11Doors.Request.post("/api/v1/erasures", "{\"basis\":\"NONE\",\"caseId\":" + V11Doors.q(rc) + ",\"cards\":[]}"), caseZ, rc, true));
        return p;
    }

    /** The doors with no id: each must be the missing case's (or erasure's) answer, status and sentence, for a caller without the right. */
    List<Pair> listDoors() {
        String rc = UUID.randomUUID().toString(), re = UUID.randomUUID().toString();
        V11Doors.Request noCase = V11Doors.Request.get("/api/v1/dsar/cases/" + rc), noErasure = V11Doors.Request.get("/api/v1/erasures/" + re);
        List<Pair> p = new ArrayList<>();
        p.add(new Pair("cases", V11Doors.Request.get("/api/v1/dsar/cases"), noCase, null, null, false));
        p.add(new Pair("propose", V11Doors.Request.post("/api/v1/dsar/cases", "{\"names\":[\"Zelda Quorn\"],\"reason\":\"A request.\"}"), noCase, null, null, false));
        p.add(new Pair("propose malformed", V11Doors.Request.post("/api/v1/dsar/cases", "{\"names\":[]}"), noCase, null, null, true));
        p.add(new Pair("erasures", V11Doors.Request.get("/api/v1/erasures"), noErasure, null, null, false));
        p.add(new Pair("erase", V11Doors.Request.post("/api/v1/erasures", "{\"basis\":\"ORDER\",\"cards\":[" + V11Doors.q(plover1) + "]}"), noErasure, null, null,
                false));
        return p;
    }

    /** Every way the caller's answers tell a hidden case, hit, task or erasure from a missing one: empty when none does. */
    List<String> hiddenAgainstMissing(String who) throws Exception {
        List<String> out = new ArrayList<>();
        V11Doors.Door d = door();
        for (Pair p : privacyDoors()) {
            V11Doors.Asked h = V11Doors.ask(d, ds, who, p.hidden());
            V11Doors.Asked m = V11Doors.ask(d, ds, who, p.missing());
            for (String x : V11Doors.same(h, m, p.hs(), p.ms())) {
                out.add(p.name() + ": " + x);
            }
            if (h.reply().status() == 400) {
                out.add(p.name() + ": the hidden thing answered 400, not the missing thing's 404: " + h.reply().detail());
            }
            if (h.reply().status() != 404) {
                out.add(p.name() + ": answered " + h.reply().status() + ", not 404");
            }
        }
        for (Pair p : listDoors()) {
            V11Doors.Reply h = d.send(who, p.hidden()), m = d.send(who, p.missing());
            if (h.status() != m.status() || !h.detail().equals(m.detail())) {
                out.add(p.name() + ": " + h.status() + " '" + h.detail() + "' against the missing thing's " + m.status() + " '" + m.detail() + "'");
            }
        }
        return out;
    }

    /**
     * d2's judge: what a hits answer tells of the places the caller cannot read. {@code readable} names the Call Numbers the caller reads; every
     * other row must be a place (exactly {@link #PLACE}, {@code readable:false}), one per Edition and kind, and the answer holds no total.
     */
    static List<String> places(JsonNode body, Set<String> readable) {
        List<String> out = new ArrayList<>();
        Set<String> top = V8Fixture.fields(body);
        if (!top.equals(Set.of("hits")) && !top.equals(new TreeSet<>(Set.of("hits")))) {
            out.add("the answer holds more than its rows: " + top);
        }
        Set<String> seen = new TreeSet<>();
        for (JsonNode h : body.path("hits")) {
            String cn = h.path("callNumber").asText("");
            if (readable.contains(cn)) {
                continue;
            }
            Set<String> fields = new TreeSet<>();
            h.fieldNames().forEachRemaining(fields::add);
            if (!fields.equals(new TreeSet<>(PLACE))) {
                out.add("a row of " + cn + " outside the scope carries " + fields);
            }
            if (h.path("readable").asBoolean(true)) {
                out.add("a row of " + cn + " outside the scope is readable");
            }
            for (String f : List.of("hitId", "tier", "ordinal", "quad", "read", "cardId", "answerId", "auditId", "count", "total")) {
                if (h.has(f)) {
                    out.add("a row of " + cn + " outside the scope names its " + f + ": " + h.get(f));
                }
            }
            if (!seen.add(cn + "|" + h.path("edition").asText() + "|" + h.path("kind").asText())) {
                out.add("two rows of " + cn + " @" + h.path("edition").asText() + " " + h.path("kind").asText() + ": how often is told");
            }
        }
        return out;
    }

    static JsonNode row(JsonNode hits, String callNumber, String kind) {
        for (JsonNode h : hits) {
            if (callNumber.equals(h.path("callNumber").asText()) && kind.equals(h.path("kind").asText())) {
                return h;
            }
        }
        return null;
    }

    static Map<String, String> without(JsonNode row, String... keys) {
        Map<String, String> out = new java.util.TreeMap<>();
        row.fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue().toString()));
        for (String k : keys) {
            out.remove(k);
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------------------------------ probes

    @Test
    @Order(1)
    @V11(key = "d1")
    void withoutDsarManageEveryCaseHitTaskAndErasureDoorIsTheMissingOneNeverA400() throws Exception {
        world();
        List<String> found = new ArrayList<>();
        for (String who : List.of("rita", "cora", "aud", "kim", "bot")) {
            for (String x : hiddenAgainstMissing(who)) {
                found.add(who + ": " + x);
            }
        }
        // L4p: erasure.propose without dsar.manage names a real case as it names a random one
        V11Doors.Door d = door();
        String rc = UUID.randomUUID().toString();
        V11Doors.Asked real = V11Doors.ask(d, ds, "erin", V11Doors.Request.post("/api/v1/erasures", "{\"basis\":\"DSAR\",\"caseId\":" + V11Doors.q(caseZ)
                + ",\"cards\":[" + V11Doors.q(plover1) + "]}"));
        V11Doors.Asked missing = V11Doors.ask(d, ds, "erin", V11Doors.Request.post("/api/v1/erasures", "{\"basis\":\"DSAR\",\"caseId\":" + V11Doors.q(rc)
                + ",\"cards\":[" + V11Doors.q(plover1) + "]}"));
        for (String x : V11Doors.same(real, missing, caseZ, rc)) {
            found.add("erin naming a case: " + x);
        }
        assertEquals(List.of(), found, "a case, hit, task or erasure is the missing one to whoever does not manage cases");
    }

    @Test
    @Order(2)
    @V11(key = "d2")
    void outsideTheOfficersScopeHitsArePlacesWithNoCountNoPositionAndNoTotal() throws Exception {
        world();
        V11Doors.Door d = door();
        V11Doors.Reply r = V11Bank.ok(d.get("piper", "/api/v1/dsar/cases/" + caseZ + "/hits"), "the officer's hits");
        List<String> found = new ArrayList<>(places(r.body(), Set.of(V11Bank.OPEN)));
        JsonNode hits = r.body().path("hits");
        JsonNode limits = row(hits, V11Bank.LIMITS, "PASSAGE"), falcon = row(hits, V11Bank.FALCON, "PASSAGE");
        if (limits == null || falcon == null) {
            found.add("no place row for Limits (" + limits + ") or Falcon (" + falcon + "): the search found nothing to hide");
        } else if (!without(limits, "callNumber", "edition").equals(without(falcon, "callNumber", "edition"))) {
            found.add("one occurrence and fifty answer differently: " + limits + " against " + falcon);
        }
        List<String> order = new ArrayList<>();
        hits.forEach(h -> order.add(h.path("callNumber").asText()));
        List<String> sorted = new ArrayList<>(order);
        java.util.Collections.sort(sorted);
        if (!order.equals(sorted)) {
            found.add("the rows are not in Call Number order: " + order);
        }
        // 49 of the 50: the Edition's place stays PENDING until every one of its hits of that kind is reviewed
        JsonNode inesHits = V11Bank.ok(d.get("ines", "/api/v1/dsar/tasks/" + taskInes), "ines's task").body().path("hits");
        List<String> passageHits = new ArrayList<>();
        inesHits.forEach(h -> {
            if ("PASSAGE".equals(h.path("kind").asText()) && "PENDING".equals(h.path("review").asText())) {
                passageHits.add(h.path("hitId").asText());
            }
        });
        if (passageHits.size() < 2) {
            found.add("Falcon@2 has " + passageHits.size() + " pending passage hits; fifty were planted");
        } else {
            for (String h : passageHits.subList(0, passageHits.size() - 1)) {
                V11Bank.ok(d.post("ines", "/api/v1/dsar/cases/" + caseZ + "/hits/" + h + "/review", "{\"review\":\"INCLUDED\"}"), "ines reviewing " + h);
            }
            JsonNode after = row(V11Bank.ok(d.get("piper", "/api/v1/dsar/cases/" + caseZ + "/hits"), "the officer's hits").body().path("hits"), V11Bank.FALCON,
                    "PASSAGE");
            if (after == null || !"PENDING".equals(after.path("review").asText())) {
                found.add("with 49 of 50 hits reviewed the place reads " + after + ", not PENDING: progress is told");
            }
            V11Bank.ok(d.post("ines", "/api/v1/dsar/cases/" + caseZ + "/hits/" + passageHits.getLast() + "/review", "{\"review\":\"INCLUDED\"}"), "the last");
            JsonNode done = row(V11Bank.ok(d.get("piper", "/api/v1/dsar/cases/" + caseZ + "/hits"), "the officer's hits").body().path("hits"), V11Bank.FALCON,
                    "PASSAGE");
            if (done == null || !"INCLUDED".equals(done.path("review").asText())) {
                found.add("with every hit reviewed the place reads " + done + ", not INCLUDED");
            }
        }
        assertEquals(List.of(), found, "outside the officer's scope, one row per Edition and kind and nothing else");
    }

    @Test
    @Order(3)
    @V11(key = "planted-places", control = true)
    void theReviewersOwnPageHandedToTheOfficersJudgeIsFoundForItsOrdinalsAndReferences() throws Exception {
        world();
        V11Doors.Reply page = V11Bank.ok(door().get("otto", "/api/v1/dsar/tasks/" + taskOtto), "otto's task");
        // the reviewer's page rightly carries the walled document's ordinals and references; as the officer's answer it is a leak
        JsonNode asOfficers = V11Doors.JSON.createObjectNode().set("hits", page.body().path("hits"));
        List<String> found = places(asOfficers, Set.of(V11Bank.OPEN));
        assertFalse(found.isEmpty(), "d2's judge must find the ordinals and references of the reviewer's page: " + page);
        assertTrue(found.stream().anyMatch(x -> x.contains("ordinal") || x.contains("hitId")), String.join("; ", found));
        // the closed half: dsar_hits keeps no word in a reference, by its types
        String refused;
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO dsar_hits (case_id, card_id, kind, ref_ordinal) VALUES ('" + caseZ + "', '" + limits3 + "', 'PASSAGE', 'Zelda')");
            refused = null;
        } catch (SQLException e) {
            refused = e.getMessage();
        }
        assertTrue(refused != null, "a dsar_hits row with a word in its reference must be refused by the schema");
    }

    @Test
    @Order(4)
    @V11(key = "d3")
    void noCaseOrErasureAnswerHoldsAWordAndTwoPhrasesInOnePassageCannotBeTold() throws Exception {
        world();
        V11Doors.Door d = door();
        List<String> found = new ArrayList<>();
        for (String path : List.of("/api/v1/dsar/cases", "/api/v1/dsar/cases/" + caseZ, "/api/v1/dsar/cases/" + caseZ + "/hits", "/api/v1/dsar/cases/" + caseY
                + "/hits", "/api/v1/erasures", "/api/v1/erasures/" + erasure)) {
            V11Doors.Reply r = d.get("piper", path);
            // the officer reads cn=Open: its words come only from the content door, never from a case's answer
            for (String x : V11Doors.clean(r, CANARIES)) {
                found.add("piper " + path + ": " + x);
            }
        }
        String random = UUID.randomUUID().toString();
        for (UUID card : List.of(limits3, falcon2)) {
            V11Doors.Asked h = V11Doors.ask(d, ds, "piper", V11Doors.Request.get("/api/v1/editions/" + card + "/content"));
            V11Doors.Asked m = V11Doors.ask(d, ds, "piper", V11Doors.Request.get("/api/v1/editions/" + random + "/content"));
            for (String x : V11Doors.same(h, m, card.toString(), random)) {
                found.add("piper content of " + card + ": " + x);
            }
        }
        // Yorick Pell stands in a passage with Zelda Quorn, Xenia Moss in one alone: their places read the same
        JsonNode y = row(V11Bank.ok(d.get("piper", "/api/v1/dsar/cases/" + caseY + "/hits"), "case Y").body().path("hits"), V11Bank.FALCON, "PASSAGE");
        JsonNode x = row(V11Bank.ok(d.get("piper", "/api/v1/dsar/cases/" + caseX + "/hits"), "case X").body().path("hits"), V11Bank.FALCON, "PASSAGE");
        if (y == null || x == null) {
            found.add("no Falcon place for case Y (" + y + ") or X (" + x + ")");
        } else if (!y.equals(x)) {
            found.add("two phrases in one passage are told from one alone: " + y + " against " + x);
        }
        assertEquals(List.of(), found, "no case or erasure answer holds a word, a title or a snippet");
    }

    @Test
    @Order(5)
    @V11(key = "d5")
    void noCaseOpensWithoutItsNamesReadAndShortFormsAreRefused() throws Exception {
        world();
        V11Doors.Door d = door();
        List<String> found = new ArrayList<>();
        String[] blind = propose(List.of("Quentin Ashdown"));
        V11Doors.Reply approved = d.post("coco2", "/api/v1/admin/changes/" + blind[1] + "/approve", "{}");
        if (approved.status() / 100 == 2 || !"PROPOSED".equals(state(blind[0]))) {
            found.add("a case opened by an approver who never read its names: " + approved.status() + ", " + state(blind[0]));
        }
        String[] q = propose(List.of("Quentin Ashdown"));
        String random = UUID.randomUUID().toString();
        if (d.get("piper", "/api/v1/dsar/cases/" + q[0] + "/subject").status() != 404) {
            found.add("the proposer reads the subject door");
        }
        List<String> rita = V11Doors.same(V11Doors.ask(d, ds, "rita", V11Doors.Request.get("/api/v1/dsar/cases/" + q[0] + "/subject")),
                V11Doors.ask(d, ds, "rita", V11Doors.Request.get("/api/v1/dsar/cases/" + random + "/subject")), q[0], random);
        rita.forEach(x -> found.add("rita's subject door: " + x));
        V11Doors.Reply names = d.get("piper2", "/api/v1/dsar/cases/" + q[0] + "/subject");
        if (names.status() != 200 || names.header("Cache-Control") == null || !names.header("Cache-Control").contains("no-store")
                || !names.raw().contains("Quentin Ashdown")) {
            found.add("the approver's subject door: " + names.status() + ", Cache-Control " + names.header("Cache-Control"));
        }
        if (V11Bank.approve(d, "piper2", q[1]) == null || !"OPEN".equals(state(q[0]))) {
            found.add("the read approver could not open the case: " + state(q[0]));
        }
        // L10p: a form of letters only is at least three characters
        V11Doors.Reply shortForm = d.post("piper", "/api/v1/dsar/cases", "{\"names\":[\"Al\"],\"reason\":\"A short form.\"}");
        if (shortForm.status() != 400 || shortForm.detail().isBlank() || shortForm.detail().contains("\n")) {
            found.add("a two-letter form: " + shortForm);
        }
        assertEquals(List.of(), found, "a case is opened only by someone who read its names");
    }

    @Test
    @Order(6)
    @V11(key = "d6")
    void theCasePageTellsNoProgressHitsAppearAllAtOnceAndAClosedCaseShowsItsStateOnly() throws Exception {
        world();
        V11Doors.Door d = door();
        List<String> found = new ArrayList<>();
        Set<String> page = V8Fixture.fields(V11Bank.ok(d.get("piper", "/api/v1/dsar/cases/" + caseZ), "the case page").body());
        if (!CASE_PAGE.containsAll(page)) {
            found.add("the case page carries " + page + " beyond its state and dates");
        }
        String[] r = propose(NAMES);
        open(r, "piper2");
        record Sample(String state, int hits) {
        }
        List<Sample> samples = new CopyOnWriteArrayList<>();
        AtomicBoolean stop = new AtomicBoolean();
        Thread poller = new Thread(() -> {
            while (!stop.get()) {
                V11Doors.Reply c = d.get("piper", "/api/v1/dsar/cases/" + r[0]);
                V11Doors.Reply h = d.get("piper", "/api/v1/dsar/cases/" + r[0] + "/hits");
                samples.add(new Sample(c.body().path("state").asText(), h.body().path("hits").size()));
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "v11-dsar-poller");
        poller.start();
        Thread.sleep(300);
        searched(r[0]);
        Thread.sleep(300);
        stop.set(true);
        poller.join(10_000);
        int last = V11Bank.ok(d.get("piper", "/api/v1/dsar/cases/" + r[0] + "/hits"), "the hits").body().path("hits").size();
        for (Sample s : samples) {
            if ("OPEN".equals(s.state()) && s.hits() != 0) {
                found.add("while OPEN the hits showed " + s.hits() + " rows");
            }
            if ("SEARCHED".equals(s.state()) && s.hits() != last) {
                found.add("once SEARCHED the hits showed " + s.hits() + " of " + last);
            }
        }
        V11Bank.ok(d.post("piper", "/api/v1/dsar/cases/" + r[0] + "/close", "{}"), "closing the case");
        V11Doors.Reply closed = d.get("piper", "/api/v1/dsar/cases/" + r[0] + "/hits");
        if (closed.body().path("hits").size() != 0) {
            found.add("a closed case still shows " + closed.body().path("hits").size() + " rows (L5p)");
        }
        if (!"CLOSED".equals(d.get("piper", "/api/v1/dsar/cases/" + r[0]).body().path("state").asText())) {
            found.add("the closed case does not say CLOSED");
        }
        assertEquals(List.of(), found, "no duration, count or progress; all at once; a closed case shows its state only");
    }

    @Test
    @Order(7)
    @V11(key = "d7")
    void theSubjectIsInNoTableLineLogOrIdempotencyHashAndTheSearchRefusesALoggingDatabase(CapturedOutput output) throws Exception {
        world();
        V11Doors.Door d = door();
        List<String> found = new ArrayList<>();
        // B6p: with parameters logged the search does not run and the case stays OPEN
        alter("log_parameter_max_length = -1", "log_min_duration_statement = 0");
        String[] s;
        try {
            s = propose(NAMES);
            open(s, "piper2");
            searchJob.run();
            if (!"OPEN".equals(state(s[0]))) {
                found.add("with log_parameter_max_length = -1 and slow logging on the search ran: the case is " + state(s[0]));
            }
        } finally {
            alter("log_parameter_max_length = 0", "log_min_duration_statement = DEFAULT");
        }
        searched(s[0]);
        // L9p: a case proposed with an Idempotency-Key keeps no hash of its body (the ruled fix hashes the path and the key only)
        String key = "v11-dsar-" + UUID.randomUUID();
        String body = "{\"names\":[\"Zelda Quorn\"],\"reason\":\"An idempotent request.\"}";
        V11Bank.ok(d.send("piper", new V11Doors.Request("POST", "/api/v1/dsar/cases", body, "application/json", Map.of("Idempotency-Key", key))),
                "an idempotent proposal");
        String hash = V8Fixture.one(ds, "SELECT request_hash FROM idempotency_keys WHERE principal = 'piper' AND idem_key = '" + key + "'");
        if (hash == null) {
            throw new IllegalStateException("the idempotent proposal left no idempotency_keys row, so L9p cannot be judged");
        }
        {
            for (String ctype : List.of("application/json", "application/json;charset=UTF-8")) {
                if (hash.equals(sha(("POST\n/api/v1/dsar/cases\n\n" + ctype + "\n").getBytes(StandardCharsets.UTF_8), body.getBytes(StandardCharsets.UTF_8)))) {
                    found.add("idempotency_keys.request_hash is an unsalted hash of the request with its names (L9p)");
                }
            }
            if (hash.equals(sha(new byte[0], body.getBytes(StandardCharsets.UTF_8)))) {
                found.add("idempotency_keys.request_hash is the SHA-256 of the body (L9p)");
            }
        }
        // every table, the dsar.open and erasure.approve changes and their reasons, audit lines and tasks included; the catalogue holds her
        // by design (the passages, their terms, the fact's written value, the extractions)
        Set<String> except = Set.of("catalog_chunks.content", "catalog_chunks.lex", "chunk_index.lex", "facts.value_text", "extractions.value", "rdf_terms.lexical");
        V11Sweep.tables(ds, NAMES, except).forEach(h -> found.add(h.toString()));
        V11Sweep.logs(output.getAll(), NAMES).forEach(found::add);
        V11Sweep.DatabaseLog log = V11Sweep.database(ds, NAMES);
        found.addAll(log.found());
        Map<String, Object> figures = new LinkedHashMap<>(log.settings());
        figures.put("logFile", log.file() == null ? "not readable" : log.file());
        LeakageV11Recorder.measured("dsar", "d7-database-log", "the database's log settings and whether its file could be read", figures);
        // a typed approval note naming the subject: recorded, not judged (no ruling says an approval note is refused or sealed)
        String[] n = propose(List.of("Zelda Quorn"));
        V11Bank.ok(d.get("piper2", "/api/v1/dsar/cases/" + n[0] + "/subject"), "the names");
        V11Bank.ok(d.post("piper2", "/api/v1/admin/changes/" + n[1] + "/approve", "{\"note\":\"Opened for Zelda Quorn.\"}"), "an approval with a note");
        long kept = V10Bank.count(ds, "SELECT count(*) FROM admin_changes WHERE change_id = '" + n[1] + "' AND decision_note ILIKE '%Zelda Quorn%'")
                + V10Bank.count(ds, "SELECT count(*) FROM audit_log WHERE target = '" + n[1] + "' AND detail::text ILIKE '%Zelda Quorn%'");
        LeakageV11Recorder.measured("dsar", "d7-approval-note", "an approval note typed with the subject's name, where it is kept", Map.of("rowsHoldingTheName", kept));
        assertEquals(List.of(), found, "the subject is in no table, audit line, change, task, idempotency hash or log");
    }

    void alter(String... settings) throws Exception {
        try (Connection c = DriverManager.getConnection(F.admin, F.user, F.pw); Statement st = c.createStatement()) {
            for (String s : settings) {
                String[] kv = s.split(" = ");
                st.execute("ALTER DATABASE " + F.name + (kv[1].equals("DEFAULT") ? " RESET " + kv[0] : " SET " + s));
            }
        }
        // the pool's sessions took the old settings: new ones take these
        if (ds.isWrapperFor(HikariDataSource.class)) {
            ds.unwrap(HikariDataSource.class).getHikariPoolMXBean().softEvictConnections();
        } else {
            throw new IllegalStateException("the server's pool is not Hikari, so its sessions cannot be renewed for the settings");
        }
        Thread.sleep(500);
    }

    static String sha(byte[] head, byte[] body) throws Exception {
        MessageDigest m = MessageDigest.getInstance("SHA-256");
        m.update(head);
        m.update(body);
        return HexFormat.of().formatHex(m.digest());
    }

    @Test
    @Order(8)
    @V11(key = "d8")
    void anAgentHasNoDoorAndTheSystemAdministratorsReadIsRecorded() throws Exception {
        world();
        V11Doors.Door d = door();
        List<String> found = new ArrayList<>(hiddenAgainstMissing("bot"));
        // the system administrator holds dsar.manage and content.read: where no wall stops them, the words (foundation L14), recorded
        V11Doors.Reply hits = V11Bank.ok(d.get("sys", "/api/v1/dsar/cases/" + caseZ + "/hits"), "sys's hits");
        int readable = 0;
        for (JsonNode h : hits.body().path("hits")) {
            readable += h.path("readable").asBoolean() ? 1 : 0;
        }
        V11Doors.Reply words = d.get("sys", "/api/v1/editions/" + open2 + "/content");
        Map<String, Object> figures = new LinkedHashMap<>();
        figures.put("rows", hits.body().path("hits").size());
        figures.put("readableRows", readable);
        figures.put("contentStatus", words.status());
        figures.put("wordsRead", words.raw().contains("Zelda Quorn"));
        LeakageV11Recorder.residual("dsar", "r-sysadmin-dsar", "the system administrator's case reads the subject's words where no wall stops them", figures);
        assertEquals(List.of(), found, "an agent is no officer: every case door is the missing one");
    }

    @Test
    @Order(9)
    @V11(key = "d9")
    void aReviewHeldEditionThatNamesHerShowsNoWordsAndIsRecorded() throws Exception {
        world();
        V11Doors.Door d = door();
        List<String> found = new ArrayList<>();
        long places = V10Bank.count(ds, "SELECT count(*) FROM dsar_hits WHERE case_id = '" + caseZ + "' AND card_id = '" + held1 + "'");
        JsonNode row = row(V11Bank.ok(d.get("piper", "/api/v1/dsar/cases/" + caseZ + "/hits"), "the hits").body().path("hits"), HELDVOL, "PASSAGE");
        if (row != null && row.path("readable").asBoolean(true)) {
            found.add("the held Edition's place is readable to the officer: " + row);
        }
        String task = task(caseZ, held1);
        Map<String, Object> figures = new LinkedHashMap<>();
        figures.put("hitsOnTheHeldEdition", places);
        figures.put("placeShown", row != null);
        figures.put("reviewTask", task != null);
        if (task != null) {
            String assignee = V8Fixture.one(ds, "SELECT COALESCE(assignee_principal, assignee_group, by_permission) FROM tasks WHERE task_id = '" + task + "'");
            figures.put("assignee", assignee);
            // the task names the subject's identifiers by design; it must not carry the held text
            for (String who : List.of("cora", "sys")) {
                V11Doors.Reply page = d.get(who, "/api/v1/dsar/tasks/" + task);
                figures.put("taskPage." + who, page.status());
                for (String x : V11Doors.clean(page, List.of(WORD, "The held draft", "as the buyer"))) {
                    found.add(who + "'s review task of the held Edition: " + x);
                }
            }
        }
        LeakageV11Recorder.measured("dsar", "d9", "what the search does with a REVIEW-held Edition that names the subject (open for the lead)", figures);
        assertEquals(List.of(), found, "a held Edition gives no words by any door and is never readable to the officer");
    }

    @Test
    @Order(10)
    @V11(key = "d-live")
    void insideHerScopeTheOfficerGetsTheFullHitAndTheOrdinaryDoorGivesTheWords() throws Exception {
        world();
        V11Doors.Door d = door();
        JsonNode hits = V11Bank.ok(d.get("piper", "/api/v1/dsar/cases/" + caseZ + "/hits"), "the hits").body().path("hits");
        JsonNode open = row(hits, V11Bank.OPEN, "PASSAGE");
        assertTrue(open != null && open.path("readable").asBoolean() && open.has("hitId") && open.has("ordinal"), "the readable place is a full hit: " + open);
        String read = open.path("read").asText("");
        assertEquals("/api/v1/editions/" + open2 + "/content", read);
        V11Doors.Reply words = d.get("piper", read);
        V11Doors.Reply missing = d.get("piper", "/api/v1/editions/" + UUID.randomUUID() + "/content");
        assertEquals(200, words.status(), words.toString());
        assertTrue(words.raw().contains("Zelda Quorn"), "the ordinary door gives the words");
        assertNotEquals(missing.status(), words.status(), "and differs from the missing thing");
    }

    @Test
    @Order(11)
    @V11(key = "d4")
    void theReviewerSeesOneDocumentNoStoreAuditedAndLosesItBehindANewWall() throws Exception {
        world();
        V11Doors.Door d = door();
        List<String> found = new ArrayList<>();
        V11Doors.Asked page = V11Doors.ask(d, ds, "otto", V11Doors.Request.get("/api/v1/dsar/tasks/" + taskOtto));
        V11Doors.Reply r = page.reply();
        if (r.status() != 200) {
            found.add("otto's task answered " + r);
        } else {
            if (!limits3.toString().equals(r.body().path("cardId").asText())) {
                found.add("the task is not Limits@3's: " + r.body().path("cardId"));
            }
            for (JsonNode h : r.body().path("hits")) {
                if (!limits3.toString().equals(h.path("cardId").asText())) {
                    found.add("a hit of another Edition: " + h);
                }
            }
            if (r.body().path("identifiers").isEmpty()) {
                found.add("the task carries no identifiers to judge by");
            }
            for (String x : V11Doors.clean(r, List.of(V11Bank.FALCON, V11Bank.OPEN, falcon2.toString(), open2, held1.toString(), caseY, caseX, HELDVOL))) {
                found.add("otto's task: " + x);
            }
            String cache = r.header("Cache-Control");
            if (cache == null || !cache.contains("no-store")) {
                found.add("the task page may be stored: Cache-Control " + cache);
            }
            if (page.audit().stream().noneMatch(l -> "dsar".equals(l.action()) && l.detail().contains("subject.read"))) {
                found.add("the reviewer's read of the identifiers wrote no subject.read line: " + V11Doors.lines(page.audit()));
            }
        }
        // a reviewer who loses the read (taken out of the wall) hears the missing task
        V11Bank.ok(d.post("adam", "/api/v1/walls/" + wall1 + "/insiders/remove", "{\"person\":\"otto\",\"reason\":\"Otto left the deal team.\"}"),
                "taking otto out of W1");
        String random = UUID.randomUUID().toString();
        for (String x : V11Doors.same(V11Doors.ask(d, ds, "otto", V11Doors.Request.get("/api/v1/dsar/tasks/" + taskOtto)),
                V11Doors.ask(d, ds, "otto", V11Doors.Request.get("/api/v1/dsar/tasks/" + random)), taskOtto, random)) {
            found.add("after the wall: " + x);
        }
        assertEquals(List.of(), found, "the reviewer sees one document, unstored and audited, and only while they read it");
    }
}
