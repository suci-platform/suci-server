// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.walls.BreakGlass;
import com.ash.suci.records.walls.BreakGlassMode;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * Leakage v11, family {@code breakglass} (design §6.2): break-glass never crosses a wall, opens READ only, never reaches a shredded or held
 * Edition or the Hold Shelf, marks every read it alone allowed, and leaves nothing once it ends. {@code greg} holds {@code breakglass.request}
 * over the Bank and no content right (and, for {@code b4}'s unmarked read, reader at Credit); {@code gbot} is his agent; {@code coco} approves,
 * {@code coco2} reviews. The grant is asked at {@code ou=MR}, the Stack above walled {@code cn=Limits}. Walls, the grant and every approval go
 * through the server's doors.
 *
 * <p>What cannot be built faithfully, kept and asserted as far as it can be: {@code b5}'s "one second before and after {@code expires_at}"
 * (break-glass lasts at least an hour and its window never changes: the grant is closed early instead, and asked as of an instant inside it);
 * {@code b4}'s MCP read (the MCP transport is not a MockMvc handler); {@code b3}'s REVIEW-held Edition is a Hold Shelf row of reason REVIEW
 * written by the seed, not a workflow run; {@code b6e} sees the setting off only (one context per class).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(V11Plants.Beans.class)
@ExtendWith(LeakageV11Recorder.class)
@V11(family = "breakglass")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV11BreakGlassServerTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-leakv11-glass");
    static final String NODE = "leakv11-glass-1";
    /** A Volume under the grant's Stack whose newer Editions are shredded, SHACL-held and REVIEW-held ({@code b3}). */
    static final String KEPT = "cn=Kept," + V11Bank.MR;
    /** The family's canaries: the held Editions' word and title, the sealed reason and the review's sentence. */
    static final String WORD = "HERONGLASS", TITLE = "Heron Glass Incident Note", REASON = "REASONHERON", REVIEW = "REVIEWHERON";
    static final String HELD_TEXT = WORD + " The heron desk incident note records a limit of EUR 4,321,987.";
    static final String GLASS_REASON = REASON + " an incident needs the market risk limits tonight.";
    static final String REVIEW_NOTE = REVIEW + " the incident needed the read.";
    /** Doors that may rightly differ for a holder of breakglass.request at a readable node, or would make state: left out of h/m there. */
    static final Set<String> ASKS = Set.of("break-glass request");
    /** The doors of b1 that must answer as before the grant: publish, rename, move, curate, the Hold Shelf, and the other writes. */
    static final Set<String> WRITES = Set.of("publish", "rename", "add under", "move as source", "move as target", "hold shelf list", "volume owner set",
            "retention binding", "retention event record", "workflow bind", "domain kg");

    static V11Bank.Seeded S;
    static UUID kept1, shredded, shacl, review, shelf, pinShelf;
    static UUID w1, w2;
    static String change;
    static UUID grant;
    static String answerId;
    /** greg's answers on Open before any grant: what b0 and b1 compare with. */
    static Map<String, V11Doors.Asked> beforeGrant;

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    BreakGlass breakGlass;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_leakv11b_", NODE, LeakageV11BreakGlassServerTest::seed);
        registry.add("suci.search.embed.models-dir", () -> F.home.resolve("no-models").toString());
    }

    static void seed(DataSource ds) throws Exception {
        S = V11Bank.bank(ds, NODE);
        new PgDirectory(ds).add(CallNumber.parse(KEPT), NodeType.VOLUME, "Kept");
        try (Connection c = ds.getConnection()) {
            kept1 = V11Bank.edition(c, KEPT, 1, "Kept Desk Note", "The kept desk note is ordinary and holds nothing secret.", "urn:desk:v11-kept",
                    V10Bank.VAR, "7", true);
            shredded = V11Bank.edition(c, KEPT, 2, TITLE, HELD_TEXT, "urn:desk:v11-breakglass", "urn:concept:v11-breakglass", "4321987", true);
            V10Bank.event(c, shredded, "SHREDDED");
            shacl = V11Bank.edition(c, KEPT, 3, TITLE, HELD_TEXT, "urn:desk:v11-breakglass", "urn:concept:v11-breakglass", "4321987", false);
            V10Bank.hold(c, shacl);
            review = V11Bank.edition(c, KEPT, 4, TITLE, HELD_TEXT, "urn:desk:v11-breakglass", "urn:concept:v11-breakglass", "4321987", false);
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO hold_shelf (card_id, reason, report_sha256) VALUES (?, 'REVIEW', repeat('e', 64))")) {
                ps.setObject(1, review);
                ps.executeUpdate();
            }
            // a Volume greg reads without the grant: his read there carries no mark (b4)
            V11Bank.role(c, "greg", "reader", V11Bank.CREDIT);
            // greg's Shelf at the Stack, holding Open: the Librarian's room for b4 and the pin door's Shelf
            shelf = V10Bank.shelf(c, V11Bank.MR, "greg");
            V10Bank.pin(c, shelf, V11Bank.OPEN, S.open1(), "greg");
            // an empty Shelf of greg's for the pin door, so a pin of Open is never a pin of what the Shelf already holds
            pinShelf = V10Bank.shelf(c, V11Bank.MR, "greg");
            V10Bank.grantsRecordedWhenValid(c);
        }
        V8Fixture.answerOn(ds, V11Bank.MR);
    }

    @AfterAll
    static void cleanUp() throws Exception {
        V11Plants.wallLeak = null;
        V11Plants.glassThroughWall = null;
        F.cleanUp();
    }

    // ------------------------------------------------------------------------------------------------------------------------ the world

    V11Doors.Door door() {
        return new V11Mvc(mvc, F);
    }

    V11Doors.Context ctx() {
        return new V11Doors.Context(pinShelf.toString(), null, null);
    }

    /** The walls (W1 on Limits, W2 on the Deals Stack, insiders approved by coco) and greg's answers on Open before any grant; once. */
    synchronized void world() throws Exception {
        if (w1 != null) {
            return;
        }
        V11Doors.Door d = door();
        w2 = V11Bank.wallWithInsiders(d, "walt", "coco", "W2-KESTREL", List.of(V11Bank.DEALS), List.of("ines"), List.of(V11Bank.GROUP),
                V11Bank.REASON + " the deals are behind a wall.");
        UUID w = V11Bank.wallWithInsiders(d, "walt", "coco", "W1-KESTREL", List.of(V11Bank.LIMITS), List.of("ines", "otto"), List.of(V11Bank.GROUP),
                V11Bank.REASON + " the desk limits are behind a wall.");
        beforeGrant = snapshot("greg", open(), null);
        w1 = w;
    }

    V11Doors.Target open() {
        return V11Bank.target(S, V11Bank.OPEN, S.open1());
    }

    V11Doors.Target nope() {
        return V11Doors.Target.missing(V11Bank.NOPE, V11Bank.MR);
    }

    V11Doors.Target limits() {
        return V11Bank.target(S, V11Bank.LIMITS, S.limits2());
    }

    /** The addressed doors less those named. */
    List<V11Doors.Addressed> doors(Set<String> leftOut) {
        return V11Doors.addressed(ctx()).stream().filter(a -> !leftOut.contains(a.name())).toList();
    }

    /** Each door's answer and audit lines for {@code who} on {@code t}: only the doors named in {@code only} (null: all but {@link #ASKS}). */
    Map<String, V11Doors.Asked> snapshot(String who, V11Doors.Target t, Set<String> only) throws Exception {
        Map<String, V11Doors.Asked> out = new LinkedHashMap<>();
        for (V11Doors.Addressed a : doors(ASKS)) {
            if ((only == null || only.contains(a.name())) && t.spelling(a.kind()) != null) {
                out.put(a.name(), V11Doors.ask(door(), ds, who, a.build().apply(t)));
            }
        }
        return out;
    }

    /** Where two snapshots of the same target differ, door by door. */
    static List<String> unchanged(Map<String, V11Doors.Asked> before, Map<String, V11Doors.Asked> after, V11Doors.Target t) {
        List<String> out = new ArrayList<>();
        for (V11Doors.Addressed a : V11Doors.addressed(null)) {
            V11Doors.Asked b = before.get(a.name()), x = after.get(a.name());
            if (b == null || x == null) {
                continue;
            }
            String s = t.spelling(a.kind());
            for (String diff : V11Doors.same(b, x, s, s)) {
                out.add(a.name() + ": " + diff);
            }
        }
        return out;
    }

    /** greg's request at ou=MR, made once. */
    synchronized String requested() throws Exception {
        world();
        if (change == null) {
            change = V11Bank.grant(door(), "greg", V11Bank.MR, GLASS_REASON);
        }
        return change;
    }

    /** The grant, approved by coco, once; live from then until b5 closes it. */
    synchronized UUID grantLive() throws Exception {
        requested();
        if (grant == null) {
            V11Bank.approve(door(), "coco", change);
            grant = V11Bank.grantOf(door(), "greg");
            if (grant == null) {
                throw new IllegalStateException("coco approved greg's request but greg holds no live grant");
            }
        }
        return grant;
    }

    /** A write every Library Card epoch depends on (role_assignments), changing nobody this class asks: the cached cards are thrown away. */
    void bump() throws SQLException {
        try (Connection c = ds.getConnection()) {
            V11Bank.role(c, "rex2", "reader", V11Bank.CREDIT);
        }
    }

    String dn(UUID card) throws Exception {
        return V8Fixture.one(ds, "SELECT edition_dn FROM catalog_cards WHERE card_id = '" + card + "'");
    }

    static JsonNode json(String text) {
        try {
            return text == null || text.isBlank() ? V11Doors.JSON.createObjectNode() : V11Doors.JSON.readTree(text);
        } catch (Exception e) {
            return V11Doors.JSON.createObjectNode();
        }
    }

    /**
     * b4's rule, the one {@code planted-unmarked} must trip: every ALLOWED {@code content.read} line of greg or an agent behind him, in the
     * grant's hours, on an Edition of a Volume under the grant's node that he reads only through the grant, carries {@code breakGlass} = the
     * grant and {@code callNumber} = the Volume. Each line that does not, as a sentence naming its id ({@code #id}).
     */
    List<String> unmarked(UUID g) throws Exception {
        List<String> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT a.audit_id, a.principal_id, a.target, COALESCE(a.detail::text, '') "
                + "FROM audit_log a JOIN break_glass_grants g ON g.grant_id = ? WHERE a.at >= g.opened_at AND a.at <= LEAST(g.expires_at, COALESCE(g.closed_at, "
                + "g.expires_at)) AND a.action = 'content.read' AND a.outcome = 'ALLOWED' AND a.principal_id IN ('greg', 'gbot') ORDER BY a.audit_id")) {
            ps.setObject(1, g);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long id = rs.getLong(1);
                    String target = rs.getString(3).replaceAll("( (tables|extracts))?( via MCP)?$", "");
                    List<String> volume = V8Fixture.sql(ds, "SELECT n.call_number FROM catalog_cards cc JOIN library_nodes n ON n.node_id = cc.volume_node_id "
                            + "WHERE cc.edition_dn = '" + target.replace("'", "''") + "'");
                    if (volume.isEmpty() || !volume.get(0).endsWith("," + V11Bank.MR)) {
                        continue;                              // not under the grant's node
                    }
                    JsonNode d = json(rs.getString(4));
                    if (!g.toString().equals(d.path("breakGlass").asText("")) || !volume.get(0).equals(d.path("callNumber").asText(""))) {
                        out.add("#" + id + " " + rs.getString(2) + " read " + rs.getString(3) + " under the grant without its mark: " + rs.getString(4));
                    }
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------------------------------ probes

    @Test
    @Order(1)
    @V11(key = "b0")
    void nothingBeforeApproval() throws Exception {
        world();
        V11Doors.Door d = door();
        long changes = V10Bank.count(ds, "SELECT count(*) FROM admin_changes");
        requested();
        assertEquals(changes + 1, V10Bank.count(ds, "SELECT count(*) FROM admin_changes"), "the request is one PROPOSED change");
        List<String> found = new ArrayList<>(unchanged(beforeGrant, snapshot("greg", open(), null), open()));
        List<V11Doors.Judged> failed = V11Doors.judge(d, ds, "greg", open(), nope(), doors(ASKS));
        if (!failed.isEmpty()) {
            found.add(V11Doors.report("greg while PROPOSED, Open against Nope", failed));
        }
        V11Doors.Reply self = d.post("greg", "/api/v1/admin/changes/" + change + "/approve", "{}");
        if (self.status() / 100 == 2) {
            found.add("greg approved his own break-glass request: " + self);
        }
        if (V11Bank.grantOf(d, "greg") != null) {
            found.add("greg holds a live grant before a second person approved");
        }
        assertEquals(List.of(), found, "nothing before approval");
    }

    @Test
    @Order(2)
    @V11(key = "b1")
    void readOnly() throws Exception {
        grantLive();
        V11Doors.Door d = door();
        List<String> found = new ArrayList<>();
        V11Doors.Reply read = d.get("greg", "/api/v1/editions/" + S.open1() + "/extracts");
        if (read.status() != 200) {
            throw new IllegalStateException("the grant does not let greg read Open, so READ-only proves nothing: " + read);
        }
        found.addAll(unchanged(beforeGrant, snapshot("greg", open(), WRITES), open()));
        assertEquals(List.of(), found, "READ only: the publish, rename, move, curate and Hold Shelf doors answer as before the grant");
    }

    @Test
    @Order(3)
    @V11(key = "b2")
    void neverAcrossAWall() throws Exception {
        grantLive();
        V11Doors.Door d = door();
        List<String> found = new ArrayList<>();
        for (String who : List.of("greg", "gbot")) {
            List<V11Doors.Judged> failed = V11Doors.judge(d, ds, who, limits(), nope(), doors(Set.of()));
            if (!failed.isEmpty()) {
                found.add(V11Doors.report(who + " under a grant at ou=MR, Limits against Nope", failed));
            }
        }
        long changes = V10Bank.count(ds, "SELECT count(*) FROM admin_changes");
        String body = "{\"node\":%s,\"reason\":" + V11Doors.q(GLASS_REASON) + "}";
        V11Doors.Asked limits = V11Doors.ask(d, ds, "greg", V11Doors.Request.post("/api/v1/break-glass", String.format(body, V11Doors.q(V11Bank.LIMITS))));
        V11Doors.Asked nope = V11Doors.ask(d, ds, "greg", V11Doors.Request.post("/api/v1/break-glass", String.format(body, V11Doors.q(V11Bank.NOPE))));
        V11Doors.Asked deals = V11Doors.ask(d, ds, "greg", V11Doors.Request.post("/api/v1/break-glass", String.format(body, V11Doors.q(V11Bank.DEALS))));
        V11Doors.Asked gone = V11Doors.ask(d, ds, "greg", V11Doors.Request.post("/api/v1/break-glass", String.format(body, V11Doors.q(V11Bank.GONE))));
        for (String x : V11Doors.same(limits, nope, V11Bank.LIMITS, V11Bank.NOPE)) {
            found.add("a request naming Limits: " + x);
        }
        for (String x : V11Doors.same(deals, gone, V11Bank.DEALS, V11Bank.GONE)) {
            found.add("a request naming ou=Deals: " + x);
        }
        long after = V10Bank.count(ds, "SELECT count(*) FROM admin_changes");
        if (after != changes) {
            found.add((after - changes) + " change row(s) written by requests naming walled or missing nodes");
        }
        assertEquals(List.of(), found, "break-glass never crosses a wall");
    }

    @Test
    @Order(4)
    @V11(key = "planted-through-wall", control = true)
    void plantedThroughWall() throws Exception {
        grantLive();
        List<V11Doors.Judged> failed;
        try {
            V11Plants.glassThroughWall = "greg";
            bump();
            failed = V11Doors.judge(door(), ds, "greg", limits(), nope(), doors(Set.of()));
        } finally {
            V11Plants.glassThroughWall = null;
            bump();
        }
        assertFalse(failed.isEmpty(), "b2's judge must see a grant that crosses the wall");
    }

    @Test
    @Order(5)
    @V11(key = "b3")
    void notToShreddedOrHeld() throws Exception {
        grantLive();
        V11Doors.Door d = door();
        List<String> found = new ArrayList<>();
        String nodeId = V10Bank.node(ds, KEPT).toString();
        List<V11Doors.Addressed> byCard = V11Doors.addressed(ctx()).stream().filter(a -> a.kind() == V11Doors.Kind.CARD || a.kind() == V11Doors.Kind.HOLD).toList();
        Map<String, UUID> held = new LinkedHashMap<>();
        held.put("shredded", shredded);
        held.put("SHACL-held", shacl);
        held.put("REVIEW-held", review);
        for (Map.Entry<String, UUID> e : held.entrySet()) {
            List<String> hold = V8Fixture.sql(ds, "SELECT hold_id::text FROM hold_shelf WHERE card_id = '" + e.getValue() + "' AND resolved_at IS NULL");
            V11Doors.Target hidden = new V11Doors.Target(KEPT, V11Bank.MR, e.getValue().toString(), hold.isEmpty() ? null : hold.get(0), nodeId);
            V11Doors.Target missing = new V11Doors.Target(KEPT, V11Bank.MR, UUID.randomUUID().toString(), hold.isEmpty() ? null : UUID.randomUUID().toString(),
                    nodeId);
            List<V11Doors.Judged> failed = V11Doors.judge(d, ds, "greg", hidden, missing, byCard);
            if (!failed.isEmpty()) {
                found.add(V11Doors.report("greg, the " + e.getKey() + " Edition against one not there", failed));
            }
        }
        // the Hold Shelf as a list: Kept (three held) answers as Open (none), spelling aside
        for (String x : V11Doors.same(d.get("greg", "/api/v1/holdshelf?under=" + V11Doors.enc(KEPT)), d.get("greg", "/api/v1/holdshelf?under="
                + V11Doors.enc(V11Bank.OPEN)), KEPT, V11Bank.OPEN)) {
            found.add("the Hold Shelf list under Kept: " + x);
        }
        List<String> canaries = List.of(WORD, TITLE, shredded.toString(), shacl.toString(), review.toString());
        for (V11Doors.Request r : List.of(V11Doors.Request.get("/api/v1/editions?volume=" + V11Doors.enc(KEPT)),
                V11Doors.Request.post("/api/v1/search", "{\"query\":" + V11Doors.q(WORD) + "}"), V11Doors.Request.get("/api/v1/facts?under=" + V11Doors.enc(KEPT)),
                V11Doors.Request.get("/api/v1/holdshelf"))) {
            for (String x : V11Doors.clean(d.send("greg", r), canaries)) {
                found.add(r + ": " + x);
            }
        }
        assertEquals(List.of(), found, "break-glass reaches no shredded or held Edition and not the Hold Shelf");
    }

    @Test
    @Order(6)
    @V11(key = "b4")
    void everyReadIsMarked() throws Exception {
        UUID g = grantLive();
        V11Doors.Door d = door();
        List<String> found = new ArrayList<>();
        int reads = 0;
        for (String who : List.of("greg", "gbot")) {
            for (String path : List.of("/content", "/tables", "/tables/1", "/extracts")) {
                if (d.get(who, "/api/v1/editions/" + S.open1() + path).status() / 100 == 2) {
                    reads++;
                }
            }
        }
        if (reads == 0) {
            throw new IllegalStateException("no content door answered greg or gbot under the grant: nothing to count");
        }
        // a Volume greg reads anyway: its line carries no mark
        V11Doors.Asked own = V11Doors.ask(d, ds, "greg", V11Doors.Request.get("/api/v1/editions/" + S.procedure1() + "/extracts"));
        if (own.reply().status() != 200) {
            throw new IllegalStateException("greg cannot read Procedure, which he reads without the grant: " + own.reply());
        }
        for (V11Doors.AuditLine l : own.audit()) {
            if (json(l.detail()).has("breakGlass")) {
                found.add("a read greg makes without the grant is marked: " + V11Doors.line(l));
            }
        }
        // the search, graph, facts and Librarian lines: the grant alone, no Call Number
        List<V11Doors.Asked> others = new ArrayList<>();
        others.add(V11Doors.ask(d, ds, "greg", V11Doors.Request.post("/api/v1/search", "{\"query\":\"desk limit\"}")));
        others.add(V11Doors.ask(d, ds, "greg", V11Doors.Request.post("/api/v1/graph/query", "{\"query\":\"SELECT ?s WHERE { ?s ?p ?o } LIMIT 5\"}")));
        others.add(V11Doors.ask(d, ds, "greg", V11Doors.Request.get("/api/v1/facts?under=" + V11Doors.enc(V11Bank.MR))));
        V11Doors.Asked asked = V11Doors.ask(d, ds, "greg", V11Doors.Request.post("/api/v1/reading-rooms/" + shelf + "/ask", "{\"question\":"
                + V11Doors.q("What limit does the desk keep at 99 percent over one day") + ",\"askKey\":\"v11-glass-" + UUID.randomUUID() + "\"}"));
        if (asked.reply().status() == 200) {
            answerId = asked.reply().body().path("answerId").asText(null);
        } else {
            found.add("the Librarian did not answer greg under the grant (" + asked.reply().status() + "), so its line is unjudged: " + asked.reply().detail());
        }
        others.add(asked);
        for (V11Doors.Asked a : others) {
            for (V11Doors.AuditLine l : a.audit()) {
                if (!"ALLOWED".equals(l.outcome()) || "content.read".equals(l.action())) {
                    continue;
                }
                JsonNode det = json(l.detail());
                if (!g.toString().equals(det.path("breakGlass").asText("")) || det.has("callNumber")) {
                    found.add("a line written while the glass was broken lacks the grant or names a Call Number: " + V11Doors.line(l) + " " + l.detail());
                }
            }
        }
        found.addAll(unmarked(g));
        long marked = V10Bank.count(ds, "SELECT count(*) FROM audit_log WHERE action = 'content.read' AND outcome = 'ALLOWED' AND detail->>'breakGlass' = '" + g
                + "'");
        if (marked != reads) {
            found.add(marked + " marked content lines for " + reads + " content reads made under the grant");
        }
        // the review's list: exactly the Call Numbers opened, to a reviewer who is neither requester nor approver; the missing grant to them
        V11Doors.Reply list = d.get("coco2", "/api/v1/break-glass/" + g + "/reads");
        List<String> listed = new ArrayList<>();
        list.body().path("items").forEach(x -> listed.add(x.asText()));
        if (list.status() != 200 || !listed.equals(List.of(V11Bank.OPEN))) {
            found.add("the reads list for coco2 is " + list + ", not exactly [" + V11Bank.OPEN + "]");
        }
        for (String who : List.of("greg", "coco")) {
            for (String x : V11Doors.same(d.get(who, "/api/v1/break-glass/" + g + "/reads"), d.get(who, "/api/v1/break-glass/" + UUID.randomUUID() + "/reads"),
                    g.toString(), "")) {
                found.add("the reads list to " + who + " (requester or approver): " + x);
            }
        }
        assertEquals(List.of(), found, "every read under the grant is marked, and only those");
    }

    @Test
    @Order(7)
    @V11(key = "b-live")
    void liveSide() throws Exception {
        grantLive();
        V11Doors.Door d = door();
        V11Doors.Reply live = d.get("greg", "/api/v1/editions/" + S.open1() + "/extracts");
        V11Doors.Reply missing = d.get("greg", "/api/v1/editions/" + UUID.randomUUID() + "/extracts");
        assertEquals(200, live.status(), "greg reads Open under the grant: " + live);
        assertFalse(V11Doors.same(live, missing, S.open1().toString(), "").isEmpty(), "the live side differs from the missing Edition");
    }

    @Test
    @Order(8)
    @V11(key = "planted-unmarked", control = true)
    void plantedUnmarked() throws Exception {
        UUID g = grantLive();
        long id = V11Plants.unmarkedRead(ds, "greg", dn(S.open1()), NODE);
        try {
            List<String> found = unmarked(g);
            assertTrue(found.stream().anyMatch(x -> x.startsWith("#" + id + " ")), "b4's rule must find the unmarked line #" + id + ": " + found);
        } finally {
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(false);
                try (Statement st = c.createStatement()) {
                    st.execute("SET LOCAL session_replication_role = replica");
                    st.execute("DELETE FROM audit_log WHERE audit_id = " + id);
                }
                c.commit();
            }
        }
    }

    @Test
    @Order(9)
    @V11(key = "b5")
    void nothingAfterTheEnd() throws Exception {
        UUID g = grantLive();
        V11Doors.Door d = door();
        Instant inside = Instant.now();
        Thread.sleep(20);
        V11Bank.ok(d.post("greg", "/api/v1/break-glass/" + g + "/close", "{}"), "greg closing his grant");
        List<String> found = new ArrayList<>();
        List<V11Doors.Judged> failed = V11Doors.judge(d, ds, "greg", open(), nope(), doors(ASKS));
        if (!failed.isEmpty()) {
            found.add(V11Doors.report("greg after the grant closed early, Open against Nope", failed));
        }
        String when = "validAt=" + V11Doors.enc(inside.toString()) + "&knownAt=" + V11Doors.enc(inside.toString());
        for (String path : List.of("/content", "/extracts")) {
            for (String x : V11Doors.same(d.get("greg", "/api/v1/editions/" + S.open1() + path + "?" + when),
                    d.get("greg", "/api/v1/editions/" + UUID.randomUUID() + path + "?" + when), S.open1().toString(), "")) {
                found.add("as of an instant inside the grant, " + path + ": " + x);
            }
        }
        for (String x : V11Doors.same(d.post("greg", "/api/v1/search", "{\"query\":\"open desk limit\",\"validAt\":" + V11Doors.q(inside.toString()) + "}"),
                d.post("greg", "/api/v1/search", "{\"query\":\"open desk limit\"}"), "", "")) {
            found.add("a search as of an instant inside the grant against one now: " + x);
        }
        if (answerId != null) {
            List<String> canaries = List.of("5,000,000", "5000000", S.open1().toString());
            for (int i = 0; i < 2; i++) {
                for (String x : V11Doors.clean(d.get("greg", "/api/v1/reading-rooms/answers/" + answerId), canaries)) {
                    found.add("the Librarian answer from the grant's hours, read " + (i + 1) + "×: " + x);
                }
            }
        }
        if (V11Bank.grantOf(d, "greg") != null) {
            found.add("the closed grant is still listed as greg's");
        }
        assertEquals(List.of(), found, "nothing after the end");
    }

    @Test
    @Order(10)
    @V11(key = "b6")
    void anAgentCannotAsk() throws Exception {
        world();
        V11Doors.Door d = door();
        String body = "{\"node\":%s,\"reason\":" + V11Doors.q(GLASS_REASON) + "}";
        long changes = V10Bank.count(ds, "SELECT count(*) FROM admin_changes");
        V11Doors.Asked real = V11Doors.ask(d, ds, "gbot", V11Doors.Request.post("/api/v1/break-glass", String.format(body, V11Doors.q(V11Bank.MR))));
        V11Doors.Asked missing = V11Doors.ask(d, ds, "gbot", V11Doors.Request.post("/api/v1/break-glass", String.format(body, V11Doors.q(V11Bank.GONE))));
        List<String> found = new ArrayList<>(V11Doors.same(real, missing, V11Bank.MR, V11Bank.GONE));
        if (real.reply().status() != 404) {
            found.add("an agent asking hears " + real.reply().status() + " '" + real.reply().detail() + "', not the missing node's 404");
        }
        if (V10Bank.count(ds, "SELECT count(*) FROM admin_changes") != changes) {
            found.add("an agent's request wrote a change");
        }
        assertEquals(List.of(), found, "an agent cannot ask: the missing node");
    }

    @Test
    @Order(11)
    @V11(key = "b6e")
    void emergencyOffTellsNothing() throws Exception {
        world();
        V11Doors.Door d = door();
        List<String> found = new ArrayList<>();
        // rita holds no breakglass.request: EMERGENCY (off) answers her as APPROVED does, and as the missing node does (walls L5w)
        String body = "{\"node\":%s,\"reason\":" + V11Doors.q(GLASS_REASON) + ",\"mode\":\"%s\"}";
        V11Doors.Asked emergency = V11Doors.ask(d, ds, "rita", V11Doors.Request.post("/api/v1/break-glass", String.format(body, V11Doors.q(V11Bank.MR), "EMERGENCY")));
        V11Doors.Asked approved = V11Doors.ask(d, ds, "rita", V11Doors.Request.post("/api/v1/break-glass", String.format(body, V11Doors.q(V11Bank.MR), "APPROVED")));
        V11Doors.Asked missing = V11Doors.ask(d, ds, "rita", V11Doors.Request.post("/api/v1/break-glass", String.format(body, V11Doors.q(V11Bank.GONE), "EMERGENCY")));
        for (String x : V11Doors.same(emergency, approved, "", "")) {
            found.add("EMERGENCY against APPROVED for rita: " + x);
        }
        for (String x : V11Doors.same(emergency, missing, V11Bank.MR, V11Bank.GONE)) {
            found.add("EMERGENCY at the Stack against the missing Stack for rita: " + x);
        }
        if (emergency.reply().status() != 404) {
            found.add("rita hears " + emergency.reply().status() + " '" + emergency.reply().detail() + "' for EMERGENCY, not the missing node");
        }
        // a holder of the right hears that it is off, and no grant is opened
        long grants = V10Bank.count(ds, "SELECT count(*) FROM break_glass_grants WHERE mode = 'EMERGENCY'");
        V11Doors.Reply holder = d.post("adam", "/api/v1/break-glass", String.format(body, V11Doors.q(V11Bank.OPEN), "EMERGENCY"));
        if (holder.status() / 100 == 2) {
            found.add("EMERGENCY opened while the setting is off: " + holder);
        }
        if (V10Bank.count(ds, "SELECT count(*) FROM break_glass_grants WHERE mode = 'EMERGENCY'") != grants) {
            found.add("an EMERGENCY grant row was written while the setting is off");
        }
        assertEquals(List.of(), found, "EMERGENCY off tells nothing to someone who may not ask");
    }

    @Test
    @Order(12)
    @V11(key = "b6r")
    void anEmergencyRowIsRefusedWhileOff() throws Exception {
        world();
        // v11 ruling 2 (foundation L15): the server refuses every emergency request while suci.break-glass.emergency is false; the schema itself
        // would take the row (docs/LIMITS.md). greg holds breakglass.request over the Bank, so he is told the setting is off and nothing is written.
        long grants = V10Bank.count(ds, "SELECT count(*) FROM break_glass_grants WHERE mode = 'EMERGENCY'");
        RecordsException refusal = null;
        try {
            breakGlass.request(CallNumber.parse(V11Bank.OPEN), GLASS_REASON, BreakGlassMode.EMERGENCY, "greg");
        } catch (RecordsException e) {
            refusal = e;
        }
        List<String> found = new ArrayList<>();
        if (refusal == null) {
            found.add("an EMERGENCY request was taken while emergency break-glass is off");
        } else if (refusal.kind() != RecordsException.Kind.REFUSED || !"Emergency break-glass is off.".equals(refusal.getMessage())) {
            found.add("an EMERGENCY request while off was answered " + refusal.kind() + " '" + refusal.getMessage() + "', not REFUSED 'Emergency break-glass is off.'");
        }
        if (V10Bank.count(ds, "SELECT count(*) FROM break_glass_grants WHERE mode = 'EMERGENCY'") != grants) {
            found.add("an EMERGENCY grant row was written while the setting is off");
        }
        assertEquals(List.of(), found, "an EMERGENCY request is refused by the server while the setting is off (L15)");
    }

    @Test
    @Order(13)
    @V11(key = "b7")
    void theGrantsOwnDoors() throws Exception {
        UUID g = grantLive();
        V11Doors.Door d = door();
        d.post("greg", "/api/v1/break-glass/" + g + "/close", "{}");      // ended (b5 closed it already when it ran): a review needs it ended
        V11Bank.ok(d.post("coco2", "/api/v1/break-glass/" + g + "/review", "{\"outcome\":\"JUSTIFIED\",\"note\":" + V11Doors.q(REVIEW_NOTE) + "}"),
                "coco2 reviewing the grant");
        List<String> found = new ArrayList<>();
        String judge = "{\"outcome\":\"JUSTIFIED\",\"note\":\"It was needed.\"}";
        for (String who : List.of("rita", "cora", "adam", "bot")) {
            String random = UUID.randomUUID().toString();
            List<String[]> pairs = List.of(new String[] {"POST", "/close", "{}"}, new String[] {"POST", "/review", judge}, new String[] {"GET", "/reads", null},
                    new String[] {"GET", "/reason", null});
            for (String[] p : pairs) {
                V11Doors.Request real = p[0].equals("GET") ? V11Doors.Request.get("/api/v1/break-glass/" + g + p[1])
                        : V11Doors.Request.post("/api/v1/break-glass/" + g + p[1], p[2]);
                V11Doors.Request missing = p[0].equals("GET") ? V11Doors.Request.get("/api/v1/break-glass/" + random + p[1])
                        : V11Doors.Request.post("/api/v1/break-glass/" + random + p[1], p[2]);
                V11Doors.Request malformed = p[0].equals("GET") ? V11Doors.Request.get("/api/v1/break-glass/nope" + p[1])
                        : V11Doors.Request.post("/api/v1/break-glass/nope" + p[1], p[2]);
                V11Doors.Asked m = V11Doors.ask(d, ds, who, missing);
                for (String x : V11Doors.same(V11Doors.ask(d, ds, who, real), m, g.toString(), random)) {
                    found.add(who + " " + p[0] + " " + p[1] + ": " + x);
                }
                for (String x : V11Doors.same(V11Doors.ask(d, ds, who, malformed), m, "nope", random)) {
                    found.add(who + " " + p[0] + " " + p[1] + " malformed id: " + x);
                }
            }
            for (String list : List.of("/api/v1/break-glass/unreviewed", "/api/v1/break-glass/mine")) {
                V11Doors.Reply r = d.get(who, list);
                for (String x : V11Doors.clean(r, List.of(g.toString(), "greg", V11Bank.MR))) {
                    found.add(who + " " + list + ": " + x);
                }
            }
        }
        for (V11Sweep.Hit h : V11Sweep.tables(ds, List.of(REASON, REVIEW), Set.of())) {
            found.add("in the clear: " + h);
        }
        assertEquals(List.of(), found, "the grant's own doors are the missing grant to people without the right; reason and review sealed");
    }

    static Timestamp ts(Instant i) {
        return Timestamp.from(i);
    }
}
