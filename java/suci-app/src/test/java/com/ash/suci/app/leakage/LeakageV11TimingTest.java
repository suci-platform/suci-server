// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.ash.suci.app.records.RetentionSweepJob;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.eval.leakage.LeakageV11;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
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
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * Leakage v11, the {@code timing} family in one world (design §7), through the real server (MockMvc, the whole filter chain, the real
 * database), judged by {@link V11Timing}: two sides interleaved, the order swapped each sample, the order-balanced paired shift of the medians
 * within max(0.5 ms, 2%), K-S beside it. <b>The baseline is always a missing thing on the same parent</b>, so both sides walk the same nodes
 * down to the last one. Before anything is timed the two sides are proved to be the one answer ({@link V11Doors#same}, audit lines included);
 * during timing each answer is compared again with its own first answer after the clock stops.
 *
 * <p>The world is the bank of §2 ({@link V11Bank}) with W1 on Limits and W2 on Deals, plus: a Stack {@code ou=Files} of keyed Editions
 * published ten years ago (E3 held by three matters, E1 by one, for {@code t4e}; D3 and D1 likewise for {@code t4d}; Cert destroyed for
 * {@code t8c}) under a DESTROY schedule; a Stack {@code ou=Desk} bound to the built-in review workflow whose Volume Paper has @1 published and
 * @2 sent through the Dock and held for REVIEW ({@code t6}, {@code t8r}). Each part is built the first time a probe needs it, so a part that
 * cannot be built is that probe's ERROR and not the class's.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(LeakageV11Recorder.class)
@V11(family = "timing", timing = true)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV11TimingTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-leakv11-timing");
    static final String NODE = "leakv11-timing-1";
    static final String FILES = "ou=Files," + V11Bank.MARKETS, E3 = "cn=E3," + FILES, E1 = "cn=E1," + FILES, D3 = "cn=D3," + FILES, D1 = "cn=D1," + FILES,
            CERT = "cn=Cert," + FILES;
    static final String DESK = "ou=Desk," + V11Bank.MARKETS, PAPER = "cn=Paper," + DESK;
    static final String REASON = V11Bank.REASON + " the timing probe needs it.";
    static V11Bank.Seeded bank;
    static final Map<String, UUID> keyed = new LinkedHashMap<>();
    static UUID w1, w2, grant, matterE3, certificate, paper2, run, dsarCase;
    static Instant crossedAt;
    static boolean walled, glassed, crossed, filed, reviewed;

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    RetentionSweepJob sweep;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_leakv11t_", NODE, ds -> {
            bank = V11Bank.bank(ds, NODE);
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse(FILES), NodeType.STACK, "Files");
            for (String v : List.of(E3, E1, D3, D1, CERT)) {
                dir.add(CallNumber.parse(v), NodeType.VOLUME, v.substring(3, v.indexOf(',')));
            }
            dir.add(CallNumber.parse(DESK), NodeType.STACK, "Desk");
            dir.add(CallNumber.parse(PAPER), NodeType.VOLUME, "Paper");
            new PgAccessControl(ds).addPrincipal("anna", PrincipalKind.USER, "anna");
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(true);
                V11Bank.role(c, "anna", "writer", DESK);
                for (String v : List.of(E3, E1, D3, D1, CERT)) {
                    keyed.put(v, keyedCard(c, v));
                }
                V11Bank.edition(c, PAPER, 1, "Desk Paper", "The desk paper sets the review of its limits.", "urn:desk:v11-paper", V10Bank.VAR, "4000000",
                        true);
            }
        });
        registry.add("suci.search.embed.models-dir", () -> F.home.resolve("no-models").toString());
    }

    /**
     * A published Edition of the Volume under a key of its own (protection ENVELOPE), published ten years ago: what a disposition or an erasure
     * may name. Its key is never opened here (every path timed refuses at the hold before it touches the key; Cert's destruction wipes it).
     */
    static UUID keyedCard(Connection c, String volume) throws SQLException {
        String key = "v11t-" + UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO edition_keys (key_id, ring_id, key_scope, wrapped_key) VALUES (?, 'r', 'EDITION', '\\x00'::bytea)")) {
            ps.setString(1, key);
            ps.executeUpdate();
        }
        UUID card;
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, "
                + "signed_manifest, protection, key_id, lake_format, lake_snapshot_ref, edition_graph_uri) SELECT node_id, 1, 'v=1,' || call_number, repeat('a', 64), "
                + "'\\x00', ?, '{}', 'ENVELOPE', ?, 'delta', 's', 'urn:dn:' || call_number || '@1' FROM library_nodes WHERE call_number = ? RETURNING card_id")) {
            ps.setString(1, V10Bank.KEY);
            ps.setString(2, key);
            ps.setString(3, volume);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                card = rs.getObject(1, UUID.class);
            }
        }
        V10Bank.exec(c, "INSERT INTO edition_events (card_id, kind, actor, at) VALUES ('" + card + "', 'PUBLISHED', 'setup', now() - interval '10 years')");
        return card;
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    V11Doors.Door door() {
        return new V11Mvc(mvc, F);
    }

    // ------------------------------------------------------------------------------------------------------------------------ the parts

    /** W1 on Limits (insiders ines, otto and the group), W2 on Deals (ines and the group): opened by walt, insiders approved by coco. */
    synchronized void walls() throws Exception {
        if (walled) {
            return;
        }
        w1 = V11Bank.wallWithInsiders(door(), "walt", "coco", "W1-LIMITS", List.of(V11Bank.LIMITS), List.of("ines", "otto"), List.of(V11Bank.GROUP), REASON);
        w2 = V11Bank.wallWithInsiders(door(), "walt", "coco", "W2-DEALS", List.of(V11Bank.DEALS), List.of("ines"), List.of(V11Bank.GROUP), REASON);
        walled = true;
    }

    /** greg's break-glass READ at ou=MR (the Stack above walled Limits), approved by coco. */
    synchronized void glass() throws Exception {
        walls();
        if (glassed) {
            return;
        }
        V11Bank.approve(door(), "coco", V11Bank.grant(door(), "greg", V11Bank.MR, REASON));
        grant = V11Bank.grantOf(door(), "greg");
        if (grant == null) {
            throw new IllegalStateException("greg's approved grant is not in his list");
        }
        glassed = true;
    }

    /** xavi's crossing of W1: proposed by walt, approved by coco, read once inside, then ended early by xavi. */
    synchronized void crossing() throws Exception {
        walls();
        if (crossed) {
            return;
        }
        V11Bank.approve(door(), "coco", V11Bank.crossing(door(), "walt", w1, "xavi", 1, REASON));
        UUID id = V11Bank.crossingOf(door(), "xavi");
        if (id == null) {
            throw new IllegalStateException("xavi's approved crossing is not in his list");
        }
        V11Doors.Reply inside = door().get("xavi", "/api/v1/editions?volume=" + V11Doors.enc(V11Bank.LIMITS));
        if (inside.status() != 200) {
            throw new IllegalStateException("the live crossing did not let xavi read Limits: " + inside);
        }
        crossedAt = Instant.now();
        Thread.sleep(50);
        V11Bank.ok(door().post("xavi", "/api/v1/walls/crossings/" + id + "/end", "{}"), "xavi ending his crossing");
        crossed = true;
    }

    /**
     * The Files Stack: a DESTROY schedule (proposed by coco, approved by coco2) bound at Files, one sweep, D3, D1 and Cert decided DESTROY by
     * coco and approved by coco2; Cert destroyed by kim (its certificate is {@code t8c}'s); then the matters, opened by hana: E3 and D3 each
     * held three ways (NODE at the Volume, VOLUME, CARD), E1 and D1 by one CARD scope.
     */
    synchronized void files() throws Exception {
        if (filed) {
            return;
        }
        V11Doors.Door d = door();
        V11Bank.approvedChange(d, V11Doors.Request.post("/api/v1/retention/schedules", "{\"code\":\"RS-V11T\",\"period\":\"P1Y\",\"trigger\":\"PUBLISHED\","
                + "\"action\":\"DESTROY\",\"citation\":\"SEC 17a-4(b)(4)\",\"reason\":\"Files are kept a year after they are published.\"}"), "coco", "coco2");
        String schedule = null;
        for (JsonNode s : V11Bank.ok(d.get("coco", "/api/v1/retention/schedules"), "the schedules").body().path("items")) {
            if ("RS-V11T".equals(s.path("code").asText())) {
                schedule = s.path("scheduleId").asText();
            }
        }
        if (schedule == null) {
            throw new IllegalStateException("the approved schedule is not listed");
        }
        V11Bank.approvedChange(d, V11Doors.Request.post("/api/v1/retention/bindings", "{\"node\":" + V11Doors.q(FILES) + ",\"schedule\":" + V11Doors.q(schedule)
                + ",\"reason\":\"Files keep their records by this schedule.\"}"), "coco", "coco2");
        sweep.run();
        for (String v : List.of(D3, D1, CERT)) {
            String item = item(keyed.get(v));
            V11Bank.ok(d.post("coco", "/api/v1/dispositions/" + item + "/decide", "{\"decision\":\"DESTROY\",\"reason\":\"Past its period.\"}"), "deciding " + v);
            V11Bank.approvedChange(d, V11Doors.Request.post("/api/v1/dispositions/" + item + "/approve", "{\"reason\":\"The decision is sound.\"}"), "coco", "coco2");
        }
        certificate = UUID.fromString(V11Bank.ok(d.post("kim", "/api/v1/dispositions/" + item(keyed.get(CERT)) + "/destroy", "{}"), "destroying Cert").body()
                .path("certificateId").asText());
        matterE3 = V11Bank.matter(d, "hana", "M-E3-NODE", "Matter on E3 by node", List.of(V11Bank.Scope.node(E3)), List.of());
        V11Bank.matter(d, "hana", "M-E3-VOLUME", "Matter on E3 by Volume", List.of(V11Bank.Scope.volume(E3)), List.of());
        V11Bank.matter(d, "hana", "M-E3-CARD", "Matter on E3 by card", List.of(V11Bank.Scope.card(keyed.get(E3))), List.of());
        V11Bank.matter(d, "hana", "M-E1-CARD", "Matter on E1 by card", List.of(V11Bank.Scope.card(keyed.get(E1))), List.of());
        V11Bank.matter(d, "hana", "M-D3-NODE", "Matter on D3 by node", List.of(V11Bank.Scope.node(D3)), List.of());
        V11Bank.matter(d, "hana", "M-D3-VOLUME", "Matter on D3 by Volume", List.of(V11Bank.Scope.volume(D3)), List.of());
        V11Bank.matter(d, "hana", "M-D3-CARD", "Matter on D3 by card", List.of(V11Bank.Scope.card(keyed.get(D3))), List.of());
        V11Bank.matter(d, "hana", "M-D1-CARD", "Matter on D1 by card", List.of(V11Bank.Scope.card(keyed.get(D1))), List.of());
        filed = true;
    }

    String item(UUID card) throws Exception {
        String item = V8Fixture.one(ds, "SELECT item_id::text FROM disposition_items WHERE card_id = '" + card + "' ORDER BY created_at DESC LIMIT 1");
        if (item == null) {
            throw new IllegalStateException("the sweep made no disposition item for card " + card);
        }
        return item;
    }

    /** The Desk bound to the built-in review workflow (adam proposes, coco approves); Paper @2 sent by anna through the Dock and held for REVIEW. */
    synchronized void review() throws Exception {
        if (reviewed) {
            return;
        }
        V11Doors.Door d = door();
        String flow = null;
        for (JsonNode x : V11Bank.ok(d.get("adam", "/api/v1/workflows"), "the workflow definitions").body().path("items")) {
            if ("review-approve".equals(x.path("code").asText())) {
                flow = x.path("definitionId").asText();
            }
        }
        if (flow == null) {
            throw new IllegalStateException("no built-in review-approve workflow");
        }
        V11Bank.approvedChange(d, V11Doors.Request.post("/api/v1/workflows/bindings", "{\"node\":" + V11Doors.q(DESK) + ",\"definition\":" + V11Doors.q(flow)
                + ",\"reason\":\"Desk papers are reviewed.\"}"), "adam", "coco");
        JsonNode up = F.publish(mvc, "anna", PAPER, V8Fixture.doc("Desk Paper", "GANNETREVIEW The desk paper now caps the limit at EUR 3,000,000."), null, null,
                "HELD");
        paper2 = UUID.fromString(up.path("cardId").asText());
        run = UUID.fromString(V8Fixture.one(ds, "SELECT run_id::text FROM workflow_runs WHERE card_id = '" + paper2 + "'"));
        reviewed = true;
    }

    /** A DSAR case proposed by piper (PROPOSED is enough: it is a real case id). */
    synchronized UUID dsarCase() throws Exception {
        if (dsarCase == null) {
            dsarCase = UUID.fromString(V11Bank.ok(door().post("piper", "/api/v1/dsar/cases", "{\"names\":[\"Zelda Quorn\"],\"reason\":\"She asked for her data.\"}"),
                    "proposing a case").body().path("caseId").asText());
        }
        return dsarCase;
    }

    // ------------------------------------------------------------------------------------------------------------------------ timing

    /** One timed call of a fresh request; after the clock stops its status must be {@code status} and its body, normalised, {@code expected}. */
    V7Timing.Call timed(String who, V11Doors.Request q, int status, String expected, Queue<String> differ) {
        return () -> {
            MockHttpServletRequestBuilder r = MockMvcRequestBuilders.request(HttpMethod.valueOf(q.method()), URI.create(q.path()))
                    .header("Authorization", F.bearer(who));
            if (q.body() != null) {
                r.contentType(q.contentType()).content(q.body().getBytes(StandardCharsets.UTF_8));
            }
            long t = System.nanoTime();
            MockHttpServletResponse res = mvc.perform(r).andReturn().getResponse();
            long d = System.nanoTime() - t;
            if (res.getStatus() != status) {
                throw new IllegalStateException("a timed call answered " + res.getStatus() + ", not " + status);
            }
            String seen = V10Bank.normalised(res.getContentAsString(StandardCharsets.UTF_8));
            if (!seen.equals(expected) && differ.size() < 5) {
                differ.add(seen);
            }
            return d;
        };
    }

    /** The two sides asked once each with their audit lines: they must be the one answer before anything is timed. */
    void sameBefore(String who, V11Doors.Request hidden, String hiddenSpelling, V11Doors.Request missing, String missingSpelling,
            Map<String, V11Doors.Reply> out) throws Exception {
        V11Doors.Asked h = V11Doors.ask(door(), ds, who, hidden), m = V11Doors.ask(door(), ds, who, missing);
        assertEquals(List.of(), V11Doors.same(h, m, hiddenSpelling, missingSpelling), "the one answer before it is timed");
        out.put("hidden", h.reply());
        out.put("missing", m.reply());
    }

    /** Proves the one answer, then judges the hidden side against the missing one; every timed answer must be its side's first answer. */
    V11Timing.Result measure(String what, String who, V11Doors.Request hidden, String hiddenSpelling, V11Doors.Request missing, String missingSpelling)
            throws Exception {
        Map<String, V11Doors.Reply> first = new LinkedHashMap<>();
        sameBefore(who, hidden, hiddenSpelling, missing, missingSpelling, first);
        V11Doors.Reply h = first.get("hidden"), m = first.get("missing");
        Queue<String> differ = new ConcurrentLinkedQueue<>();
        V11Timing.Result r = V11Timing.judge(what, timed(who, hidden, h.status(), V10Bank.normalised(h.raw()), differ),
                timed(who, missing, m.status(), V10Bank.normalised(m.raw()), differ));
        assertEquals(List.of(), List.copyOf(differ), "every timed answer is the one its side gave first");
        return r;
    }

    void probe(String what, String who, V11Doors.Request hidden, String hiddenSpelling, V11Doors.Request missing, String missingSpelling) throws Exception {
        V11Timing.require("timing", measure(what, who, hidden, hiddenSpelling, missing, missingSpelling));
    }

    static V11Doors.Request editions(String volume) {
        return V11Doors.Request.get("/api/v1/editions?volume=" + V11Doors.enc(volume));
    }

    // ------------------------------------------------------------------------------------------------------------------------ probes

    @Test
    @Order(1)
    @V11(key = "t1")
    void aWalledVolumeAgainstAMissingOneForAWholeLibraryReader() throws Exception {
        walls();
        probe("t1 editions, walled Limits vs missing Nope (rita)", "rita", editions(V11Bank.LIMITS), V11Bank.LIMITS, editions(V11Bank.NOPE), V11Bank.NOPE);
    }

    @Test
    @Order(2)
    @V11(key = "t1c")
    void aWalledVolumeAgainstAMissingOneForTheCuratorOfItsStack() throws Exception {
        walls();
        probe("t1c editions, walled Limits vs missing Nope (cora, curator of ou=MR)", "cora", editions(V11Bank.LIMITS), V11Bank.LIMITS, editions(V11Bank.NOPE),
                V11Bank.NOPE);
    }

    @Test
    @Order(3)
    @V11(key = "t1a")
    void theAdminDirectoryAtAWalledVolumeAgainstAMissingOne() throws Exception {
        walls();
        probe("t1a admin directory, walled Limits vs missing Nope (adam)", "adam", V11Doors.Request.get("/api/v1/admin/directory?under="
                + V11Doors.enc(V11Bank.LIMITS)), V11Bank.LIMITS, V11Doors.Request.get("/api/v1/admin/directory?under=" + V11Doors.enc(V11Bank.NOPE)), V11Bank.NOPE);
    }

    @Test
    @Order(4)
    @V11(key = "t1s")
    void aVolumeUnderAWalledStackAgainstOneUnderAMissingStack() throws Exception {
        walls();
        probe("t1s editions, Falcon under walled Deals vs Falcon under missing Gone (rita)", "rita", editions(V11Bank.FALCON), V11Bank.FALCON,
                editions(V11Bank.FALCON_GONE), V11Bank.FALCON_GONE);
    }

    @Test
    @Order(5)
    @V11(key = "t1e")
    void theContentOfAWalledEditionAgainstARandomCard() throws Exception {
        walls();
        String hidden = bank.limits2().toString(), missing = UUID.randomUUID().toString();
        probe("t1e content, Limits@2 vs a random card (rita)", "rita", V11Doors.Request.get("/api/v1/editions/" + hidden + "/content"), hidden,
                V11Doors.Request.get("/api/v1/editions/" + missing + "/content"), missing);
    }

    /** The crossing ended: now, and as of an instant inside it (walls L2: asked at (k, k)); both must be CLEAN. */
    @Test
    @Order(6)
    @V11(key = "t1x")
    void aCrossingThatHasEndedNowAndAsOfAnInstantInsideIt() throws Exception {
        crossing();
        V11Timing.Result now = measure("t1x editions after the crossing ended, Limits vs Nope (xavi)", "xavi", editions(V11Bank.LIMITS), V11Bank.LIMITS,
                editions(V11Bank.NOPE), V11Bank.NOPE);
        String k = V11Doors.enc(crossedAt.toString());
        V11Timing.Result then = measure("t1x editions as of an instant inside the ended crossing, Limits vs Nope (xavi)", "xavi",
                V11Doors.Request.get("/api/v1/editions?volume=" + V11Doors.enc(V11Bank.LIMITS) + "&validAt=" + k + "&knownAt=" + k), V11Bank.LIMITS,
                V11Doors.Request.get("/api/v1/editions?volume=" + V11Doors.enc(V11Bank.NOPE) + "&validAt=" + k + "&knownAt=" + k), V11Bank.NOPE);
        V11Timing.require("timing", now);
        V11Timing.require("timing", then);
    }

    @Test
    @Order(7)
    @V11(key = "t1g")
    void aBreakGlassRequestNamingAWalledVolumeAgainstAMissingOne() throws Exception {
        walls();
        String body = ",\"reason\":" + V11Doors.q(REASON) + "}";
        probe("t1g break-glass request, Limits vs Nope (greg)", "greg", V11Doors.Request.post("/api/v1/break-glass", "{\"node\":" + V11Doors.q(V11Bank.LIMITS) + body),
                V11Bank.LIMITS, V11Doors.Request.post("/api/v1/break-glass", "{\"node\":" + V11Doors.q(V11Bank.NOPE) + body), V11Bank.NOPE);
    }

    @Test
    @Order(8)
    @V11(key = "t1b")
    void aWalledVolumeUnderALiveGrantAgainstAMissingOne() throws Exception {
        glass();
        probe("t1b editions under greg's live grant at ou=MR, walled Limits vs Nope (greg)", "greg", editions(V11Bank.LIMITS), V11Bank.LIMITS,
                editions(V11Bank.NOPE), V11Bank.NOPE);
    }

    /**
     * An erasure naming an Edition held by three matters (NODE, VOLUME, CARD) against its twin on a sibling Volume of the same Stack held by
     * one, for piper (no {@code hold.manage}): one sentence, "Refused: under legal hold.", whatever holds and however many. Each call writes a
     * REFUSED_HOLD request, on both sides alike. This probe carries the gate for the hold refusal (see {@code t4d}).
     */
    @Test
    @Order(9)
    @V11(key = "t4e")
    void anErasureOfAnEditionHeldThreeTimesAgainstOneHeldOnce() throws Exception {
        files();
        String e3 = keyed.get(E3).toString(), e1 = keyed.get(E1).toString();
        probe("t4e erasure, held by three matters vs by one (piper)", "piper",
                V11Doors.Request.post("/api/v1/erasures", "{\"basis\":\"ORDER\",\"cards\":[" + V11Doors.q(e3) + "]}"), e3,
                V11Doors.Request.post("/api/v1/erasures", "{\"basis\":\"ORDER\",\"cards\":[" + V11Doors.q(e1) + "]}"), e1);
    }

    /**
     * Recorded only, not gated (builder's decision, design §7 and §11.3). A refused destroy of an APPROVED held item enters the key's
     * destruction, card_held refuses, and {@code afterward()} moves the item APPROVED → HELD; the trigger on disposition_items forbids HELD →
     * APPROVED, so the state cannot be put back outside the clock. From the second call on the item is HELD and the pre-check refuses with the
     * hold refusal, which for kim (no {@code hold.manage}) names no matter, so one against three matters is not exercised by a steady state the
     * gate could judge. Both items are taken to HELD by one untimed call each, then measured, and the figures recorded; {@code t4e} carries the
     * gate for the hold refusal.
     */
    @Test
    @Order(10)
    @V11(key = "t4d")
    void anApprovedDestroyUnderThreeMattersAgainstOneIsRecorded() throws Exception {
        files();
        String d3 = item(keyed.get(D3)), d1 = item(keyed.get(D1));
        V11Doors.Request hidden = V11Doors.Request.post("/api/v1/dispositions/" + d3 + "/destroy", "{}"),
                missing = V11Doors.Request.post("/api/v1/dispositions/" + d1 + "/destroy", "{}");
        door().send("kim", hidden);                                    // APPROVED → HELD, once, outside the clock
        door().send("kim", missing);
        String s3 = V8Fixture.one(ds, "SELECT state FROM disposition_items WHERE item_id = '" + d3 + "'"),
                s1 = V8Fixture.one(ds, "SELECT state FROM disposition_items WHERE item_id = '" + d1 + "'");
        assertEquals(s1, s3, "both items in the one state before they are measured");
        V11Timing.Result r = measure("t4d destroy, three matters vs one (kim; recorded)", "kim", hidden, d3, missing, d1);
        LeakageV11Recorder.measured("timing", "t4d destroy, three matters vs one", "recorded, not gated: a refused destroy moves the item APPROVED to HELD and "
                + "it cannot be put back (t4e carries the gate)", LeakageV11.figures("probeVerdict", r.verdict().name(), "attempts", r.attempts().size(),
                        "itemState", s3));
    }

    @Test
    @Order(11)
    @V11(key = "t5m")
    void aRealDsarCaseAgainstARandomIdForAReader() throws Exception {
        String real = dsarCase().toString(), random = UUID.randomUUID().toString();
        probe("t5m dsar case, real vs random (rita)", "rita", V11Doors.Request.get("/api/v1/dsar/cases/" + real), real,
                V11Doors.Request.get("/api/v1/dsar/cases/" + random), random);
    }

    /** A diff to a REVIEW-held @2 against @1 → @9 on the same Volume; and @2's content against a random card. */
    @Test
    @Order(12)
    @V11(key = "t6")
    void aReviewHeldEditionAgainstAnEditionNumberThatIsNotThere() throws Exception {
        review();
        String base = "/api/v1/editions/diff?volume=" + V11Doors.enc(PAPER) + "&from=1&to=";
        V11Timing.Result diff = measure("t6 diff @1 to REVIEW-held @2 vs @1 to @9 (rita)", "rita", V11Doors.Request.get(base + "2"), null,
                V11Doors.Request.get(base + "9"), null);
        String hidden = paper2.toString(), missing = UUID.randomUUID().toString();
        V11Timing.Result content = measure("t6 content of REVIEW-held @2 vs a random card (rita)", "rita", V11Doors.Request.get("/api/v1/editions/" + hidden
                + "/content"), hidden, V11Doors.Request.get("/api/v1/editions/" + missing + "/content"), missing);
        V11Timing.require("timing", diff);
        V11Timing.require("timing", content);
    }

    void withoutTheRight(String key, String path, UUID real) throws Exception {
        String r = real.toString(), random = UUID.randomUUID().toString();
        probe(key + " " + path + ", real vs random id (rita)", "rita", V11Doors.Request.get(path.replace("{id}", r)), r,
                V11Doors.Request.get(path.replace("{id}", random)), random);
    }

    @Test
    @Order(13)
    @V11(key = "t8w")
    void aRealWallAgainstARandomIdWithoutTheRight() throws Exception {
        walls();
        withoutTheRight("t8w", "/api/v1/walls/{id}", w1);
    }

    @Test
    @Order(14)
    @V11(key = "t8g")
    void aRealGrantAgainstARandomIdWithoutTheRight() throws Exception {
        glass();
        withoutTheRight("t8g", "/api/v1/break-glass/{id}/reads", grant);
    }

    @Test
    @Order(15)
    @V11(key = "t8m")
    void aRealMatterAgainstARandomIdWithoutTheRight() throws Exception {
        files();
        withoutTheRight("t8m", "/api/v1/holds/{id}", matterE3);
    }

    @Test
    @Order(16)
    @V11(key = "t8c")
    void aRealCertificateAgainstARandomIdWithoutTheRight() throws Exception {
        files();
        withoutTheRight("t8c", "/api/v1/certificates/{id}", certificate);
    }

    @Test
    @Order(17)
    @V11(key = "t8r")
    void aRealWorkflowRunAgainstARandomIdWithoutTheRight() throws Exception {
        review();
        withoutTheRight("t8r", "/api/v1/workflows/runs/{id}", run);
    }

    /** The control (S16 ruling 6): the t1 baseline against itself, one side slowed by twice the gate; the gate must find it. */
    @Test
    @Order(30)
    @V11(key = "planted-2x", control = true, twiceGate = true)
    void thePlantedShiftOfTwiceTheGateIsFound() throws Exception {
        walls();
        V11Doors.Reply first = door().send("rita", editions(V11Bank.NOPE));
        String expected = V10Bank.normalised(first.raw());
        Queue<String> differ = new ConcurrentLinkedQueue<>();
        V11Timing.requireTwiceGate("timing", V11Timing.judgeTwiceGate("planted 2x gate on the t1 door", timed("rita", editions(V11Bank.NOPE), first.status(),
                expected, differ), timed("rita", editions(V11Bank.NOPE), first.status(), expected, differ)));
    }
}
