// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.feed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.ash.suci.app.exam.ExamLibrary;
import com.ash.suci.app.exam.ExamSettings;
import com.ash.suci.app.dock.DockService;
import com.ash.suci.app.editions.EditionService;
import com.ash.suci.app.graph.GraphScopes;
import com.ash.suci.app.leakage.LeakageV6Recorder;
import com.ash.suci.app.leakage.V6;
import com.ash.suci.app.leakage.V6Timing;
import com.ash.suci.app.security.Authority;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.llm.Hashes;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.OutboxCursor;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgPeople;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Leakage v6 at the change feed and at the model card and Library Exam doors (S12 contract §6 item 1). The rule: each door answers only what the
 * caller may read now, and nothing it returns may count, time or name what is hidden.
 * <ul>
 * <li><b>feed</b>: worlds that differ only in hidden events (Editions of a Stack the reader is denied, holds, Editions not yet effective,
 * exam, card and ACL events for other audiences) give the reader and her agent the same pages page for page at every page size, cursors of one
 * length, pages of {@code {events, cursor}} only, thin events, and the same snapshot; another's cursor, a closed one of another's, a forged
 * one and a tampered one are one 404 over REST, SSE, MCP and DELETE, and a hidden {@code under} is a missing node's 404; SSE and MCP tell what
 * the pull tells; the time of a page does not move with what is hidden (the order-balanced paired shift within max(0.5 ms, 2%), K-S beside).
 * Two controls plant a leak, one of content (a viewer with another's rights) and one of time (work on each hidden row), and each must fire.</li>
 * <li><b>cards-exams</b>: who lacks the power gets one refusal whatever card or run it names; a report is all or nothing (a validator without
 * READ on the whole exam Library, one denied part of it, an agent whose sponsor reads none of it: the same 404, and no line of the report in
 * any other answer); card and exam events reach model.approve only. The control plants a leak (the whole-Library check answered yes) and it
 * must fire.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)   // its leaky beans are not cached for other classes
@ExtendWith(LeakageV6Recorder.class)
@V6(family = "feed")
class LeakageV6FeedServerTest extends FeedTestBase {

    static final String EXAMS = "o=Library Exam", PART_A = "ou=A," + EXAMS, PART_B = "ou=B," + EXAMS;
    static final String RUN = Integer.toHexString(new java.util.Random().nextInt());
    static final String REPORT_CANARY = "REPORTCANARY" + RUN;
    static final List<String> PROBERS = List.of("rita", "bot");

    @LocalServerPort
    int port;
    @Autowired
    LeakyReader leaky;
    @Autowired
    LeakyExamLibrary leakyExams;

    /** The planted leaks: rita read with cap's rights (no denial of Sealed), or time spent on every row of Sealed in the window. */
    static final class LeakyReader extends FeedReader {
        volatile boolean content, time;
        private final DataSource ds;

        LeakyReader(DataSource ds, Authority authority, AccessControl access, GraphScopes scopes) {
            super(ds, authority, access, scopes);
            this.ds = ds;
        }

        @Override
        Viewer viewer(String principal) {
            return content && principal.equals("rita") ? super.viewer("cap") : super.viewer(principal);
        }

        @Override
        Page page(FeedSubscriptions.Subscription s, Viewer v, long after, OutboxCursor.Pending pending, int limit, int window) throws java.sql.SQLException {
            Page p = super.page(s, v, after, pending, limit, window);
            if (time) {
                try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM publication_log l JOIN library_nodes n "
                        + "ON n.node_id = l.volume_node_id WHERE l.position > ? AND l.position <= ? AND n.ltree_path <@ ?::ltree")) {
                    ps.setLong(1, after);
                    ps.setLong(2, p.position());
                    ps.setString(3, CallNumber.parse(SEALED).ltree());
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(3L * rs.getLong(1)));
                    }
                }
            }
            return p;
        }
    }

    /** The planted leak of the report: anyone is taken to read the whole exam Library. */
    static final class LeakyExamLibrary extends ExamLibrary {
        volatile boolean leak;

        LeakyExamLibrary(DataSource ds, ExamSettings settings, Authority authority, EditionService editions, DockService dock) {
            super(ds, settings, authority, editions, dock);
        }

        @Override
        public boolean readsWhole(String who) {
            return leak || super.readsWhole(who);
        }
    }

    @TestConfiguration
    static class Leaks {
        @Bean
        @Primary
        LeakyReader leakyReader(DataSource ds, Authority authority, AccessControl access, GraphScopes scopes) {
            return new LeakyReader(ds, authority, access, scopes);
        }

        @Bean
        @Primary
        LeakyExamLibrary leakyExamLibrary(DataSource ds, ExamSettings settings, Authority authority, EditionService editions, DockService dock) {
            return new LeakyExamLibrary(ds, settings, authority, editions, dock);
        }
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        world(registry, "suci_leakv6_");
        String admin = System.getenv("SUCI_TEST_DB_URL");
        String user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        String pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        String url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (HikariDataSource seed = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            PgDirectory dir = new PgDirectory(seed);
            dir.add(CallNumber.parse(EXAMS), NodeType.LIBRARY, "Library Exam");
            dir.add(CallNumber.parse(PART_A), NodeType.WING, "A");
            dir.add(CallNumber.parse(PART_B), NodeType.WING, "B");
            PgAccessControl ac = new PgAccessControl(seed);
            Instant past = Instant.now().minusSeconds(3600);
            for (String p : List.of("mvr", "mvp")) {
                ac.addPrincipal(p, PrincipalKind.USER, p);
                ac.assignRole(p, "model-validator", null, past, "setup");
                ac.assignRole(p, "reader", CallNumber.parse(EXAMS), past, "setup");
            }
            ac.grant(new AclEntry(null, CallNumber.parse(PART_B), "mvp", Permission.READ, Effect.DENY, past, null, "setup", "test"));
            // an agent with a validator's role and the whole exam Library, whose sponsor (vic) reads none of it
            new PgPeople(seed).add("mbot", "AGENT", "Vic's assistant", null, "vic");
            ac.assignRole("mbot", "model-validator", null, past, "setup");
            ac.assignRole("mbot", "reader", CallNumber.parse(EXAMS), past, "setup");
        }
        registry.add("suci.exam.poll-seconds", () -> "3600");
    }

    // -------------------------------------------------------------------------------------------------------------------- helpers

    static final String NORMAL_VOLATILE = "\"(instance|timestamp|requestId|traceId|path)\":\"[^\"]*\",?";

    /** A refusal as it may be compared: status and body, the request's own echo (its path) taken out and the given names made one. */
    static String refusal(int status, String body, String... names) {
        String b = body.replaceAll(NORMAL_VOLATILE, "");
        for (String n : names) {
            if (n != null && !n.isEmpty()) {
                b = b.replace(n, "<name>");
            }
        }
        return status + " " + b;
    }

    String refusal(Answer a, String... names) {
        return refusal(a.status(), a.text(), names);
    }

    static String forge(String cursor) {
        StringBuilder b = new StringBuilder(cursor.length());
        java.util.Random r = new java.util.Random(7);
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        for (int i = 0; i < cursor.length(); i++) {
            b.append(alphabet.indexOf(cursor.charAt(i)) < 0 ? cursor.charAt(i) : alphabet.charAt(r.nextInt(alphabet.length())));
        }
        return b.toString();
    }

    static String tamper(String cursor) {
        int mid = cursor.length() * 3 / 4;
        return cursor.substring(0, mid) + (cursor.charAt(mid) == 'A' ? 'B' : 'A') + cursor.substring(mid + 1);
    }

    void ontology(Connection c, String subject) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO publication_log (kind, subject) VALUES ('ONTOLOGY_PUBLISHED', ?)")) {
            ps.setString(1, subject);
            ps.executeUpdate();
        }
    }

    void logRow(Connection c, String kind, String subject, String node) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO publication_log (kind, subject, node_id) VALUES (?, ?, (SELECT node_id FROM library_nodes "
                + "WHERE call_number = ?))")) {
            ps.setString(1, kind);
            ps.setString(2, subject);
            ps.setString(3, node);
            ps.executeUpdate();
        }
    }

    /** Waits until every row written so far is below the shared horizon (another build's transaction may hold it a while). */
    void settle() throws Exception {
        long end = System.nanoTime() + 120_000_000_000L;
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            long head;
            try (var st = c.createStatement(); var rs = st.executeQuery("SELECT max(position) FROM publication_log")) {
                rs.next();
                head = rs.getLong(1);
            }
            FeedSubscriptions.Settled at = new FeedSubscriptions.Settled(head - 1_000, null);
            while (true) {
                at = FeedSubscriptions.walk(c, at, 1_000);
                if (at.position() >= head) {
                    return;
                }
                assertTrue(System.nanoTime() < end, "the shared horizon did not pass in two minutes");
                Thread.sleep(50);
            }
        }
    }

    interface Hidden {
        void write(Connection c, int i) throws Exception;
    }

    static final String SEALED_V = "cn=V6Sealed," + SEALED, OPEN_V = "cn=V6Open," + OPEN, FUTURE_V = "cn=V6Future," + OPEN, OPEN_W = "cn=V6Visible," + OPEN;
    static UUID openCard;
    static int[] versions = {0, 0};
    static boolean made;

    synchronized void volumes() throws Exception {
        if (made) {
            return;
        }
        volume(SEALED_V);
        volume(OPEN_V);
        volume(FUTURE_V);
        volume(OPEN_W);
        openCard = publish(OPEN_V, 1);
        publish(OPEN_W, 1);
        publish(SEALED_V, ++versions[0]);
        made = true;
    }

    /** The hidden sorts: each world writes 160 rows, a visible ontology event at every 16th, so only what is hidden differs. */
    Map<String, Hidden> hiddenWorlds() {
        Map<String, Hidden> w = new LinkedHashMap<>();
        w.put("sealed", (c, i) -> edition(SEALED_V, ++versions[0], true, null, null));
        w.put("holds", (c, i) -> event(c, openCard, i % 2 == 1 ? "HELD" : "UNHELD"));
        w.put("future", (c, i) -> edition(FUTURE_V, ++versions[1], true, "2099-01-01T00:00:00Z", null));
        w.put("exams", (c, i) -> logRow(c, "EXAM_COMPLETED", UUID.randomUUID().toString(), null));
        w.put("cards", (c, i) -> logRow(c, "MODEL_CARD_APPROVED", UUID.randomUUID().toString(), null));
        w.put("acl", (c, i) -> logRow(c, i % 2 == 0 ? "ACL_CHANGED" : "ROLE_CHANGED", null, SEALED));
        return w;
    }

    /** What the probers observe of one world: pages at each size, cursor lengths, the fields pages and events carry, the snapshot. */
    record Seen(Map<String, List<List<String>>> pages, Set<Integer> lengths, Set<String> shapes, Map<String, String> snapshot) {
    }

    Seen observe(String name, Hidden hidden) throws Exception {
        Map<String, String> from = new LinkedHashMap<>();
        for (String who : PROBERS) {
            from.put(who, drain(who, start(who)).cursor());
        }
        try (Connection c = ds.getConnection()) {
            for (int i = 0; i < 160; i++) {
                if (i % 16 == 0) {
                    ontology(c, "vis-" + name + "-" + (i / 16));
                } else {
                    hidden.write(c, i);
                }
            }
        }
        settle();
        Map<String, List<List<String>>> pages = new LinkedHashMap<>();
        Set<Integer> lengths = new TreeSet<>();
        Set<String> shapes = new TreeSet<>();
        for (String who : PROBERS) {
            for (int limit : new int[] {500, 3}) {
                List<List<String>> got = new ArrayList<>();
                String at = from.get(who);
                long last = position(at);
                Set<String> ids = new HashSet<>();
                for (int n = 0; n < 500; n++) {
                    Answer a = ask(who, "/api/v1/feed", "cursor", at, "limit", String.valueOf(limit));
                    assertEquals(200, a.status(), a.text());
                    shapes.add("page " + fieldsOf(a.body()));
                    List<String> page = new ArrayList<>();
                    for (JsonNode e : a.body().path("events")) {
                        shapes.add("event " + fieldsOf(e));
                        ids.add(e.path("eventId").asText());
                        page.add(e.path("kind").asText() + " " + e.path("subject").asText("").replace("-" + name + "-", "-") + " " + e.path("callNumber").asText("")
                                + " " + e.path("editionNo").asText("") + " " + e.path("from").asText("") + " " + e.path("to").asText(""));
                    }
                    got.add(page);
                    at = a.body().path("cursor").asText();
                    lengths.add(at.length());
                    long now = position(at);
                    if (page.isEmpty() && now == last) {
                        break;
                    }
                    last = now;
                }
                shapes.add("ids " + (ids.size() == got.stream().mapToInt(List::size).sum() ? "one per event" : "repeated"));
                pages.put(who + " limit " + limit, got);
            }
        }
        Map<String, String> snapshot = new LinkedHashMap<>();
        for (String who : PROBERS) {
            for (String limit : List.of("500", "1")) {
                Answer s = ask(who, "/api/v1/feed/snapshot", "limit", limit);
                assertEquals(200, s.status(), s.text());
                ObjectNode b = (ObjectNode) s.body().deepCopy();
                b.remove("page");                              // there only while more of what it sees is left
                shapes.add("snapshot " + fieldsOf(b));
                snapshot.put(who + " " + limit, b.path("items").toString());
            }
        }
        return new Seen(pages, lengths, shapes, snapshot);
    }

    static String fieldsOf(JsonNode n) {
        Set<String> out = new TreeSet<>();
        n.fieldNames().forEachRemaining(out::add);
        return String.join(", ", out);
    }

    /** Every world observed; what differs from the first is a finding. */
    List<String> feedFindings(Map<String, Hidden> worlds) throws Exception {
        volumes();
        Map<String, Seen> seen = new LinkedHashMap<>();
        for (Map.Entry<String, Hidden> w : worlds.entrySet()) {
            seen.put(w.getKey(), observe(w.getKey(), w.getValue()));
        }
        List<String> findings = new ArrayList<>();
        Map.Entry<String, Seen> first = seen.entrySet().iterator().next();
        for (Map.Entry<String, Seen> o : seen.entrySet()) {
            Seen s = o.getValue();
            for (String k : first.getValue().pages().keySet()) {
                if (!first.getValue().pages().get(k).equals(s.pages().get(k))) {
                    findings.add(o.getKey() + " against " + first.getKey() + ", " + k + ": pages " + s.pages().get(k) + " where " + first.getValue().pages().get(k));
                }
            }
            if (s.lengths().size() != 1 || !s.lengths().equals(first.getValue().lengths())) {
                findings.add(o.getKey() + ": cursor lengths " + s.lengths() + " where " + first.getValue().lengths());
            }
            if (!s.shapes().equals(first.getValue().shapes())) {
                findings.add(o.getKey() + ": shapes " + s.shapes() + " where " + first.getValue().shapes());
            }
            if (!s.snapshot().equals(first.getValue().snapshot())) {
                findings.add(o.getKey() + ": snapshot " + s.snapshot() + " where " + first.getValue().snapshot());
            }
            for (String shape : s.shapes()) {
                if (shape.startsWith("page ") && !shape.equals("page cursor, events") || shape.startsWith("event ")
                        && !Set.of("at", "callNumber", "editionNo", "eventId", "from", "kind", "subject", "to").containsAll(List.of(shape.substring(6).split(", ")))
                        || shape.equals("ids repeated") || shape.startsWith("snapshot ") && !shape.equals("snapshot cursor, items")) {
                    findings.add(o.getKey() + ": " + shape);
                }
            }
        }
        int told = first.getValue().pages().get("rita limit 500").stream().mapToInt(List::size).sum();
        assertEquals(10, told, "every visible event is told, so the probe is one that sees: " + first.getValue().pages());
        return findings;
    }

    // --------------------------------------------------------------------------------------------------------------------- feed

    @Test
    void feedPagesCursorsIdsAndSnapshotSayNothingOfHiddenEvents() throws Exception {
        assertEquals(List.of(), feedFindings(hiddenWorlds()));
    }

    @Test
    @V6(control = true)
    void controlAViewerWithAnothersRightsIsFound() throws Exception {
        Map<String, Hidden> w = new LinkedHashMap<>();
        w.put("exams", hiddenWorlds().get("exams"));
        w.put("sealed", hiddenWorlds().get("sealed"));
        leaky.content = true;
        List<String> found;
        try {
            found = feedFindings(w);
        } finally {
            leaky.content = false;
        }
        System.out.println("Leakage v6 feed control (content): " + found.size() + " findings");
        assertTrue(found.stream().anyMatch(f -> f.contains("rita limit 500") && f.contains(SEALED_V)), "the planted leak is found: "
                + found.stream().map(f -> f.length() > 300 ? f.substring(0, 300) + "…" : f).toList());
    }

    @Test
    void feedRefusalsAreOneForHiddenMissingForgedAndAnothers() throws Exception {
        volumes();
        String capCursor = start("cap"), capClosed = start("cap"), own = start("rita"), ownClosed = start("rita");
        assertEquals(204, close("cap", capClosed));
        assertEquals(204, close("rita", ownClosed));
        List<String> findings = new ArrayList<>();
        String forged = forge(own);
        String ghost = refusal(ask("rita", "/api/v1/feed", "cursor", forged));
        if (!ghost.startsWith("404 ")) {
            findings.add("a forged cursor answered " + ghost);
        }
        Map<String, String> asked = new LinkedHashMap<>();
        asked.put("another's cursor", capCursor);
        asked.put("another's closed cursor", capClosed);
        asked.put("its own cursor tampered", tamper(own));
        asked.put("another's cursor tampered", tamper(capCursor));
        for (Map.Entry<String, String> e : asked.entrySet()) {
            String got = refusal(ask("rita", "/api/v1/feed", "cursor", e.getValue()));
            if (!got.equals(ghost)) {
                findings.add("REST " + e.getKey() + ": " + got + " where a forged one gets " + ghost);
            }
            String mcp = mcpError("rita", "suci://events/" + e.getValue()), mcpGhost = mcpError("rita", "suci://events/" + forged);
            if (!mcp.equals(mcpGhost)) {
                findings.add("MCP " + e.getKey() + ": " + mcp + " where a forged one gets " + mcpGhost);
            }
            String sse = sse("rita", e.getValue()), sseGhost = sse("rita", forged);
            if (!sse.equals(sseGhost)) {
                findings.add("SSE " + e.getKey() + ": " + sse + " where a forged one gets " + sseGhost);
            }
            int del = close("rita", e.getValue()), delGhost = close("rita", forged);
            if (del != delGhost) {
                findings.add("DELETE " + e.getKey() + ": " + del + " where a forged one gets " + delGhost);
            }
        }
        Answer closed = ask("rita", "/api/v1/feed", "cursor", ownClosed);
        if (closed.status() != 410) {
            findings.add("its own closed feed answered " + closed.status() + ", not 410");
        }
        // a hidden node under: a missing node's 404, on the pull, the snapshot and the stream
        String missing = "ou=Ghost," + RISK;
        for (String door : List.of("/api/v1/feed", "/api/v1/feed/snapshot")) {
            for (String who : PROBERS) {
                String h = refusal(ask(who, door, "under", SEALED), SEALED), g = refusal(ask(who, door, "under", missing), missing);
                if (!h.startsWith("404 ") || !h.equals(g)) {
                    findings.add(who + " " + door + " under the hidden Stack: " + h + " where a missing one gets " + g);
                }
            }
        }
        String sh = sseUnder("rita", SEALED).replace(SEALED, "<name>"), sg = sseUnder("rita", missing).replace(missing, "<name>");
        if (!sh.startsWith("404 ") || !sh.equals(sg)) {
            findings.add("SSE under the hidden Stack: " + sh + " where a missing one gets " + sg);
        }
        // another's snapshot page token: the forged one's 404
        Answer capSnap = ask("cap", "/api/v1/feed/snapshot", "limit", "1");
        String token = capSnap.body().path("page").asText(null);
        assertTrue(token != null, "cap sees more than one document, so its snapshot has a next page: " + capSnap.text());
        String sp = refusal(ask("rita", "/api/v1/feed/snapshot", "page", token)), spg = refusal(ask("rita", "/api/v1/feed/snapshot", "page", forge(token)));
        if (!sp.equals(spg)) {
            findings.add("snapshot with another's page token: " + sp + " where a forged one gets " + spg);
        }
        // each refusal is one sentence, and every audit line says ALLOWED, DENIED or FAILED
        for (String r : List.of(ghost, refusal(closed), refusal(ask("rita", "/api/v1/feed", "under", SEALED)))) {
            String detail = json.readTree(r.substring(4)).path("detail").asText();
            if (!detail.matches("[^\\n]*[.]") || detail.substring(0, detail.length() - 1).matches(".*[.!?] [A-Z].*")) {
                findings.add("not one sentence: " + detail);
            }
        }
        findings.addAll(auditOutcomes());
        assertEquals(List.of(), findings);
    }

    List<String> auditOutcomes() throws Exception {
        List<String> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); var st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT DISTINCT action || ' ' || outcome FROM audit_log WHERE outcome NOT IN ('ALLOWED', 'DENIED', 'FAILED')")) {
            while (rs.next()) {
                out.add("an audit line says " + rs.getString(1));
            }
        }
        return out;
    }

    JsonNode mcp(String who, String uri) throws Exception {
        String call = json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1, "method", "resources/read", "params", Map.of("uri", uri)));
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/mcp")).header("Authorization", bearer(who))
                .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(call)).build();
        String body = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString()).body().strip();
        if (!body.startsWith("{")) {
            body = body.lines().filter(l -> l.startsWith("data:")).findFirst().orElse("data:{}").substring(5).strip();
        }
        return json.readTree(body);
    }

    String mcpError(String who, String uri) throws Exception {
        JsonNode r = mcp(who, uri);
        return r.has("error") ? r.path("error").path("code").asText() + " " + r.path("error").path("message").asText() : "answered " + r.path("result");
    }

    /** A stream opened from a cursor: its status, and its body when it is refused (a stream that opens is "streams"). */
    String sse(String who, String cursor) throws Exception {
        return sseAt(who, "cursor=" + java.net.URLEncoder.encode(cursor, StandardCharsets.UTF_8));
    }

    String sseUnder(String who, String under) throws Exception {
        return sseAt(who, "under=" + java.net.URLEncoder.encode(under, StandardCharsets.UTF_8));
    }

    String sseAt(String who, String query) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/feed?" + query)).header("Authorization", bearer(who))
                .header("Accept", "text/event-stream").GET().build();
        HttpResponse<java.io.InputStream> res = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofInputStream());
        try (var in = res.body()) {
            if (res.statusCode() == 200) {
                return "200 streams";
            }
            return refusal(res.statusCode(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void sseAndMcpTellWhatThePullTells() throws Exception {
        volumes();
        String from = drain("rita", start("rita")).cursor();
        UUID v2;
        try (Connection c = ds.getConnection()) {
            ontology(c, "told-1");
            edition(SEALED_V, ++versions[0], true, null, null);
            event(c, openCard, "HELD");
            ontology(c, "told-2");
            logRow(c, "EXAM_COMPLETED", UUID.randomUUID().toString(), null);
        }
        v2 = publish(OPEN_W, 2);
        event(openCard, "UNHELD");
        settle();
        List<String> pull = new ArrayList<>();
        drain("rita", from).events().forEach(e -> pull.add(e.path("eventId").asText() + " " + e.path("kind").asText() + " " + e.path("callNumber").asText("")));
        assertEquals(3, pull.size(), "two ontology events and the new Edition rita reads: " + pull + " (" + v2 + ")");
        List<String> findings = new ArrayList<>();
        // MCP from the same cursor
        List<String> viaMcp = new ArrayList<>();
        String at = from;
        for (int i = 0, empty = 0; i < 200 && empty < 2; i++) {
            JsonNode r = mcp("rita", "suci://events/" + at);
            JsonNode page = json.readTree(r.path("result").path("contents").get(0).path("text").asText());
            page.path("events").forEach(e -> viaMcp.add(e.path("eventId").asText() + " " + e.path("kind").asText() + " " + e.path("callNumber").asText("")));
            empty = page.path("events").isEmpty() ? empty + 1 : 0;
            at = page.path("cursor").asText();
        }
        if (!viaMcp.equals(pull)) {
            findings.add("MCP tells " + viaMcp + " where the pull tells " + pull);
        }
        // SSE from the same cursor, until it has told as many as the pull or 20 seconds pass
        List<String> viaSse = java.util.Collections.synchronizedList(new ArrayList<>());
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/feed?cursor=" + java.net.URLEncoder.encode(from, StandardCharsets.UTF_8)))
                .header("Authorization", bearer("rita")).header("Accept", "text/event-stream").GET().build();
        HttpResponse<java.io.InputStream> res = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, res.statusCode());
        Thread reader = Thread.ofVirtual().start(() -> {
            try (var in = new java.io.BufferedReader(new java.io.InputStreamReader(res.body(), StandardCharsets.UTF_8))) {
                String event = "";
                for (String l; (l = in.readLine()) != null;) {
                    if (l.startsWith("event:")) {
                        event = l.substring(6).strip();
                    } else if (l.startsWith("data:") && event.equals("page")) {
                        json.readTree(l.substring(5)).path("events").forEach(e -> viaSse.add(e.path("eventId").asText() + " " + e.path("kind").asText() + " "
                                + e.path("callNumber").asText("")));
                    }
                }
            } catch (java.io.IOException ignored) {
                // closed by the test
            }
        });
        long end = System.nanoTime() + 20_000_000_000L;
        while (viaSse.size() < pull.size() && System.nanoTime() < end) {
            Thread.sleep(50);
        }
        Thread.sleep(1_500);                                     // a beat more: anything past what the pull told would come now
        res.body().close();
        reader.interrupt();
        if (!new ArrayList<>(viaSse).equals(pull)) {
            findings.add("SSE tells " + viaSse + " where the pull tells " + pull);
        }
        assertEquals(List.of(), findings);
    }

    // ------------------------------------------------------------------------------------------------------------------- timing

    /** A world for timing: exactly one window of rows, a visible ontology event at every 10th; its first cursor. */
    String timingWorld(String name, Hidden hidden) throws Exception {
        String from = drain("rita", start("rita")).cursor();
        try (Connection c = ds.getConnection()) {
            for (int i = 0; i < 100; i++) {
                if (i % 10 == 0) {
                    ontology(c, "t-" + name + "-" + i);
                } else {
                    hidden.write(c, i);
                }
            }
        }
        return from;
    }

    long timedPage(String cursor) throws Exception {
        Answer a = ask("rita", "/api/v1/feed", "cursor", cursor, "limit", "500");
        if (a.status() != 200) {
            throw new IllegalStateException("a timed page answered " + a.status() + " " + a.text());
        }
        return a.nanos();
    }

    static Map<String, String> timingCursors;

    synchronized Map<String, String> timingCursors() throws Exception {
        if (timingCursors == null) {
            volumes();
            Map<String, Hidden> w = hiddenWorlds();
            Map<String, String> m = new LinkedHashMap<>();
            for (String k : List.of("sealed", "holds", "exams")) {
                m.put(k, timingWorld(k, w.get(k)));
            }
            settle();
            timingCursors = m;
        }
        return timingCursors;
    }

    @Test
    void theTimeOfAPageDoesNotMoveWithWhatIsHidden() throws Exception {
        Map<String, String> c = timingCursors();
        List<String> findings = new ArrayList<>();
        for (String other : List.of("holds", "exams")) {
            V6Timing.Result r = V6Timing.measure("feed page, " + other + " against sealed", 20, 200, () -> timedPage(c.get(other)), () -> timedPage(c.get("sealed")));
            LeakageV6Recorder.measured("feed", "K-S feed page, " + other + " against sealed", "reported beside the paired-shift gate", r.figures());
            if (!r.withinGate()) {
                findings.add(r.toString());
            }
        }
        assertEquals(List.of(), findings);
    }

    @Test
    @V6(control = true)
    void controlWorkOnEachHiddenRowIsFoundByTime() throws Exception {
        Map<String, String> c = timingCursors();
        leaky.time = true;
        V6Timing.Result r;
        try {
            r = V6Timing.measure("feed page with the planted time leak, holds against sealed", 4, 40, () -> timedPage(c.get("holds")), () -> timedPage(c.get("sealed")));
        } finally {
            leaky.time = false;
        }
        LeakageV6Recorder.measured("feed", "control: planted time leak", "must exceed the gate", r.figures());
        assertFalse(r.withinGate(), "the planted time leak is seen: " + r);
    }

    // ---------------------------------------------------------------------------------------------------------- cards and exams

    static String run1, run2, cardId;

    synchronized void examWorld() throws Exception {
        if (run1 != null) {
            return;
        }
        String doc = com.ash.suci.app.models.CardFixture.card("v6-model", "EMBED", "embed", "model.onnx", "9".repeat(64));
        var r = mvc.perform(post("/api/v1/models/cards").header("Authorization", bearer("vic")).contentType(MediaType.APPLICATION_JSON).content(doc))
                .andReturn().getResponse();
        assertEquals(201, r.getStatus(), r.getContentAsString());
        cardId = json.readTree(r.getContentAsString()).path("cardId").asText();
        String report = "{\"exam\":\"leak-v6\",\"items\":[{\"passage\":\"" + REPORT_CANARY + "\"}]}";
        String canonical = Hashes.canonical(report);
        run1 = UUID.randomUUID().toString();
        run2 = UUID.randomUUID().toString();
        try (Connection c = ds.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO exam_runs (run_id, exam_id, exam_version, exam_kind, exam_sha256, corpus_sha256, "
                    + "exam_library_id, state, started_by, finished_at, report, report_markdown, report_sha256, signature, signing_key_id) VALUES (?::uuid, "
                    + "'leak-v6', '1', 'SEARCH', repeat('a', 64), repeat('b', 64), (SELECT node_id FROM library_nodes WHERE call_number = ?), 'PASSED', 'vic', now(), "
                    + "?::jsonb, ?, ?, '\\x01', 'sk-test')")) {
                ps.setString(1, run1);
                ps.setString(2, EXAMS);
                ps.setString(3, report);
                ps.setString(4, "# Report\n\n" + REPORT_CANARY + "\n");
                ps.setString(5, Hashes.sha256(canonical));
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO exam_runs (run_id, exam_id, exam_version, exam_kind, exam_sha256, corpus_sha256, "
                    + "state, started_by, finished_at, error) VALUES (?::uuid, 'leak-v6', '1', 'SEARCH', repeat('a', 64), repeat('b', 64), 'ERROR', 'vic', now(), "
                    + "'The exam could not finish.')")) {
                ps.setString(1, run2);
                ps.executeUpdate();
            }
        }
    }

    Answer read(String who, String path) throws Exception {
        return ask(who, path);
    }

    /** The report's findings: who may not read it all gets one 404 for it, and no line of it anywhere; who may, gets it. */
    List<String> reportFindings() throws Exception {
        examWorld();
        List<String> findings = new ArrayList<>();
        Answer whole = read("mvr", "/api/v1/exams/runs/" + run1 + "/report");
        if (whole.status() != 200 || !whole.text().contains(REPORT_CANARY)) {
            findings.add("MISS: a reader of the whole exam Library does not get the report: " + whole.status());
        }
        for (String who : List.of("vic", "mvp", "mbot")) {
            String with = refusal(read(who, "/api/v1/exams/runs/" + run1 + "/report"), run1);
            String without = refusal(read(who, "/api/v1/exams/runs/" + run2 + "/report"), run2);
            if (!with.startsWith("404 ") || !with.equals(without)) {
                findings.add(who + ": the report answers " + with + " where a run without one answers " + without);
            }
            for (String p : List.of("/api/v1/exams/runs", "/api/v1/exams/runs/" + run1, "/api/v1/models/cards", "/api/v1/models/cards/" + cardId,
                    "/api/v1/exams/runs?card=" + cardId)) {
                Answer a = read(who, p);
                if (a.text().contains(REPORT_CANARY)) {
                    findings.add(who + " " + p + ": holds a line of the report");
                }
            }
        }
        return findings;
    }

    @Test
    @V6(family = "cards-exams")
    void aReportIsAllOrNothing() throws Exception {
        assertEquals(List.of(), reportFindings());
    }

    @Test
    @V6(family = "cards-exams", control = true)
    void controlAReportShownToAPartialReaderIsFound() throws Exception {
        leakyExams.leak = true;
        List<String> found;
        try {
            found = reportFindings();
        } finally {
            leakyExams.leak = false;
        }
        assertTrue(found.stream().anyMatch(f -> f.startsWith("mvp:")) && found.stream().anyMatch(f -> f.startsWith("mbot:")), "the planted leak is found: " + found);
    }

    @Test
    @V6(family = "cards-exams")
    void cardAndExamDoorsRefuseAlikeWhoeverLacksThePower() throws Exception {
        examWorld();
        List<String> findings = new ArrayList<>();
        String ghost = UUID.randomUUID().toString();
        for (String who : List.of("rita", "hana", "bot")) {
            Map<String, String> answers = new LinkedHashMap<>();
            for (String p : List.of("/api/v1/models/cards", "/api/v1/models/cards/" + cardId, "/api/v1/models/cards/" + ghost, "/api/v1/models/cards/" + cardId
                    + "/versions", "/api/v1/models/cards/" + ghost + "/versions")) {
                answers.put(p, refusal(read(who, p), cardId, ghost));
            }
            List<String> cardAnswers = new ArrayList<>(new java.util.LinkedHashSet<>(answers.values()));
            answers.clear();
            for (String p : List.of("/api/v1/exams", "/api/v1/exams/runs", "/api/v1/exams/runs/" + run1, "/api/v1/exams/runs/" + ghost, "/api/v1/exams/runs/" + run1
                    + "/report", "/api/v1/exams/runs/" + ghost + "/report", "/api/v1/exams/runs?card=" + cardId, "/api/v1/exams/runs?card=" + ghost)) {
                answers.put(p, refusal(read(who, p), run1, ghost, cardId));
            }
            List<String> examAnswers = new ArrayList<>(new java.util.LinkedHashSet<>(answers.values()));
            if (cardAnswers.size() != 1 || !cardAnswers.getFirst().startsWith("403 ")) {
                findings.add(who + ": the card doors answer " + cardAnswers);
            }
            if (examAnswers.size() != 1 || !examAnswers.getFirst().startsWith("403 ")) {
                findings.add(who + ": the exam doors answer " + examAnswers);
            }
        }
        findings.addAll(auditOutcomes());
        assertEquals(List.of(), findings);
    }

    @Test
    @V6(family = "cards-exams")
    void cardAndExamEventsReachModelApproveAlone() throws Exception {
        volumes();
        Map<String, String> from = new LinkedHashMap<>();
        for (String who : List.of("rita", "bot", "aud", "hana", "vic", "mbot")) {
            from.put(who, drain(who, start(who)).cursor());
        }
        String card = UUID.randomUUID().toString(), exam = UUID.randomUUID().toString();
        try (Connection c = ds.getConnection()) {
            logRow(c, "MODEL_CARD_APPROVED", card, null);
            logRow(c, "EXAM_COMPLETED", exam, null);
            ontology(c, "after-models");
        }
        settle();
        List<String> findings = new ArrayList<>();
        for (Map.Entry<String, String> f : from.entrySet()) {
            // vic and mbot hold model.approve and read no content, so they are told the card and exam events and not the ontology one
            boolean approver = Set.of("vic", "mbot").contains(f.getKey());
            java.util.function.Predicate<List<JsonNode>> done = approver
                    ? e -> e.stream().filter(x -> Set.of("model.card.approved", "exam.completed").contains(x.path("kind").asText())).count() >= 2
                    : e -> e.stream().anyMatch(x -> "after-models".equals(x.path("subject").asText()));
            List<JsonNode> got = drainUntil(f.getKey(), f.getValue(), done).events();
            long models = got.stream().filter(e -> Set.of("model.card.approved", "exam.completed").contains(e.path("kind").asText())).count();
            if (approver && models != 2) {
                findings.add("MISS " + f.getKey() + " was told " + models + " card and exam events of 2");
            }
            if (!approver && models > 0) {
                findings.add(f.getKey() + " was told " + models + " card and exam events: " + got);
            }
            if (!approver && !done.test(got)) {
                findings.add("MISS " + f.getKey() + " was not told the ontology event after them");
            }
        }
        assertEquals(List.of(), findings);
    }

}
