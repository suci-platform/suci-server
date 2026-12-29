// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.feed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.RoleAssignment;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The change feed's scope rule and door (S12 §1): a reader hears only that the Edition they see changed; curators and governance hear their own
 * kinds; a later grant does not back-fill and a later revocation hides the past; an agent reads no more than its person; a page is
 * {@code {events, cursor}} and nothing else; hidden nodes are 404s; old cursors are 410s; the sweeper logs window boundaries once, at the boundary.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class FeedServerTest extends FeedTestBase {

    static final Set<String> READER_BODY = Set.of("eventId", "kind", "at", "callNumber", "from", "to");
    static final Set<String> CURATOR_BODY = Set.of("eventId", "kind", "at", "callNumber", "editionNo");

    @Autowired
    FeedSweeper sweeper;
    @org.springframework.boot.test.web.server.LocalServerPort
    int port;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        world(registry, "suci_feed_");
    }

    static Set<String> fields(JsonNode n) {
        Set<String> out = new TreeSet<>();
        n.fieldNames().forEachRemaining(out::add);
        return out;
    }

    @Test
    void aReaderHearsOnlyThatTheEditionTheySeeChanged() throws Exception {
        String a = "cn=Alpha," + OPEN, s = "cn=Secret," + SEALED;
        volume(a);
        volume(s);
        String rita = start("rita"), cleo = start("cleo");
        var a1 = publish(a, 1);
        publish(s, 1);
        var a2 = edition(a, 2, false, null, null);            // committed, never published: held back from readers
        event(a2, "HELD");
        event(a1, "QUARANTINED");
        Drained r = drainUntil("rita", rita, e -> about(e, a).size() >= 2);
        List<JsonNode> mine = about(r.events(), a);
        assertEquals(2, mine.size(), mine.toString());
        assertEquals(List.of("volume.edition.changed", "volume.edition.changed"), kinds(mine));
        assertEquals(1, mine.get(0).path("to").asInt());
        assertTrue(mine.get(0).path("from").isNull());
        assertEquals(1, mine.get(1).path("from").asInt());
        assertTrue(mine.get(1).path("to").isNull(), "a quarantine shows only as 'you no longer see an Edition'");
        mine.forEach(e -> assertEquals(READER_BODY, fields(e), "thin: no title, no text, no hash"));
        assertTrue(about(r.events(), s).isEmpty(), "nothing of a Stack the reader is denied");
        Drained c = drainUntil("cleo", cleo, e -> about(e, a).stream().anyMatch(x -> "quarantined".equals(x.path("kind").asText())));
        List<String> told = kinds(about(c.events(), a));
        assertTrue(told.containsAll(List.of("edition.published", "held", "quarantined")), told.toString());
        assertTrue(told.contains("volume.edition.changed"), "a curator who reads also hears what readers see");
        about(c.events(), a).stream().filter(e -> !"volume.edition.changed".equals(e.path("kind").asText()))
                .forEach(e -> assertEquals(CURATOR_BODY, fields(e)));
        assertTrue(about(c.events(), s).stream().anyMatch(e -> "edition.published".equals(e.path("kind").asText())), "the curator may read Sealed");
    }

    @Test
    void aPageIsEventsAndACursorAndNothingElse() throws Exception {
        String v = "cn=Shape," + OPEN;
        volume(v);
        String cursor = start("rita");
        publish(v, 1);
        Answer a = null;
        for (int i = 0; i < 100; i++) {
            a = ask("rita", "/api/v1/feed", "cursor", cursor);
            assertEquals(Set.of("events", "cursor"), fields(a.body()));
            if (!about(listOf(a.body().path("events")), v).isEmpty()) {
                break;
            }
            cursor = a.body().path("cursor").asText();
        }
        assertFalse(about(listOf(a.body().path("events")), v).isEmpty());
        Answer again = ask("rita", "/api/v1/feed", "cursor", cursor);
        assertEquals(a.body().path("events"), again.body().path("events"), "a page read again from the same cursor is the same: ids deduplicate");
        assertNotEquals(a.body().path("cursor").asText(), again.body().path("cursor").asText(), "a cursor is sealed afresh each time");
        assertEquals(a.body().path("cursor").asText().length(), again.body().path("cursor").asText().length());
    }

    @Test
    void aLaterGrantDoesNotBackFillAndALaterRevocationHidesThePast() throws Exception {
        String v = "cn=Timeline," + OPEN;
        volume(v);
        String late = start("late"), rev = start("rev");
        publish(v, 1);
        Thread.sleep(50);
        RoleAssignment granted = access.assignRole("late", "reader", CallNumber.parse(RISK), Instant.now(), "setup");
        RoleAssignment held;
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT assignment_id FROM role_assignments WHERE principal_id = 'rev' AND tx_to IS NULL")) {
            rs.next();
            held = new RoleAssignment((java.util.UUID) rs.getObject(1), "rev", "reader", CallNumber.parse(RISK), null, null, "setup");
        }
        Thread.sleep(50);
        publish(v, 2);
        Drained l = drainUntil("late", late, e -> about(e, v).size() >= 1);
        List<JsonNode> seen = about(l.events(), v);
        assertEquals(1, seen.size(), "only what happened after the grant: " + seen);
        assertEquals(1, seen.get(0).path("from").asInt());
        assertEquals(2, seen.get(0).path("to").asInt());
        access.endRole(held.id(), Instant.now(), "setup");
        Thread.sleep(50);
        Drained r = drain("rev", rev);
        assertTrue(about(r.events(), v).isEmpty(), "revoked now: the past is hidden too");
        access.endRole(granted.id(), Instant.now(), "setup");
    }

    @Test
    void anAgentReadsNoMoreThanItsPerson() throws Exception {
        String open = "cn=Agentic," + OPEN, sealed = "cn=AgentSealed," + SEALED;
        volume(open);
        volume(sealed);
        String bot = start("bot");
        publish(open, 1);
        publish(sealed, 1);
        Drained d = drainUntil("bot", bot, e -> !about(e, open).isEmpty());
        assertEquals(1, about(d.events(), open).size());
        assertTrue(about(d.events(), sealed).isEmpty(), "rita may not read Sealed, so neither may her agent, whatever its own role says");
    }

    @Test
    void governanceGoesToAuditorsAndModelsToValidators() throws Exception {
        String aud = start("aud", "kinds", "acl.changed,role.changed"), rita = start("rita"), vic = start("vic", "kinds", "model.card.approved,exam.completed");
        access.assignRole("hana", "reader", CallNumber.parse(OPEN), Instant.now(), "setup");
        exec("INSERT INTO publication_log (kind, subject) VALUES ('EXAM_COMPLETED', '00000000-0000-0000-0000-00000000e0e0')");
        Drained a = drainUntil("aud", aud, e -> e.stream().anyMatch(x -> OPEN.equals(x.path("callNumber").asText(null))));
        assertTrue(a.events().stream().anyMatch(x -> "role.changed".equals(x.path("kind").asText()) && OPEN.equals(x.path("callNumber").asText())));
        a.events().forEach(e -> assertTrue(Set.of("acl.changed", "role.changed").contains(e.path("kind").asText())));
        Drained r = drain("rita", rita);
        assertTrue(r.events().stream().noneMatch(e -> Set.of("acl.changed", "role.changed", "exam.completed").contains(e.path("kind").asText())),
                "a reader hears of no ACL, role or exam");
        Drained m = drainUntil("vic", vic, e -> !e.isEmpty());
        assertEquals(List.of("exam.completed"), kinds(m.events()));
        assertEquals("00000000-0000-0000-0000-00000000e0e0", m.events().get(0).path("subject").asText());
    }

    @Test
    void underNarrowsAndAHiddenNodeIsNotFound() throws Exception {
        String a = "cn=Under," + OPEN, b = "cn=Elsewhere,ou=Pay," + HR;
        volume(a);
        directory.add(CallNumber.parse("ou=Pay," + HR), com.ash.suci.core.directory.NodeType.STACK, "Pay");
        volume(b);
        Answer hidden = ask("rita", "/api/v1/feed", "under", HR);
        assertEquals(404, hidden.status(), hidden.text());
        assertEquals(404, ask("rita", "/api/v1/feed", "under", "ou=Nowhere,o=Bank").status(), "the same answer as for a node that does not exist");
        assertEquals(400, ask("rita", "/api/v1/feed", "kinds", "everything").status());
        assertEquals(400, ask("rita", "/api/v1/feed", "limit", "501").status());
        assertEquals(400, ask("rita", "/api/v1/feed", "wait", "26").status());
        String under = start("cleo", "under", OPEN);
        publish(a, 1);
        publish(b, 1);
        Drained d = drainUntil("cleo", under, e -> !about(e, a).isEmpty());
        assertFalse(about(d.events(), a).isEmpty());
        assertTrue(d.events().stream().allMatch(e -> e.path("callNumber").asText("").endsWith(OPEN)), "only under the node asked for");
    }

    @Test
    void cursorsAreBoundClosedAndExpire() throws Exception {
        String rita = start("rita");
        assertEquals(404, ask("ivy", "/api/v1/feed", "cursor", rita).status(), "another's cursor is a feed that does not exist");
        char[] bent = rita.toCharArray();
        bent[bent.length - 3] = bent[bent.length - 3] == 'A' ? 'B' : 'A';
        assertEquals(404, ask("rita", "/api/v1/feed", "cursor", new String(bent)).status(), "a cursor changed by hand opens nothing");
        assertEquals(404, ask("rita", "/api/v1/feed", "cursor", "not-a-cursor").status());
        assertEquals(400, ask("rita", "/api/v1/feed", "cursor", rita, "under", OPEN).status(), "a cursor carries its own place");
        assertEquals(404, close("ivy", rita));
        assertEquals(204, close("rita", rita));
        Answer closed = ask("rita", "/api/v1/feed", "cursor", rita);
        assertEquals(410, closed.status());
        assertEquals(FeedService.CLOSED, closed.body().path("detail").asText());
        // a cursor from before the oldest rows the log keeps (the seed's two, 40 days old) has lost them
        String fresh = start("ivy");
        java.util.UUID id = FeedCrypto.subscriptionOf(fresh);
        String old;
        try (Connection c = ds.getConnection()) {
            FeedSubscriptions.Subscription s = subscriptions.find(c, id).orElseThrow();
            old = FeedCrypto.seal(crypto.open(s.sealedKey()), new FeedCrypto.Cursor(id, 0, null));
        }
        boolean kept;
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT count(*) FROM publication_log WHERE subject LIKE 'old-%'")) {
            rs.next();
            kept = rs.getInt(1) == 2;                  // another test's sweep may have pruned them already
        }
        if (kept) {
            assertEquals(200, ask("ivy", "/api/v1/feed", "cursor", old).status(), "still kept");
        }
        assertTrue(sweeper.sweep().holder());
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT count(*) FROM publication_log WHERE subject LIKE 'old-%'")) {
            rs.next();
            assertEquals(0, rs.getInt(1), "the 35-day retention pruned the seed's old rows");
        }
        Answer gone = ask("ivy", "/api/v1/feed", "cursor", old);
        assertEquals(410, gone.status(), gone.text());
        assertEquals(FeedService.EXPIRED, gone.body().path("detail").asText());
        assertEquals(200, ask("ivy", "/api/v1/feed", "cursor", fresh).status());
    }

    @Test
    void theSweeperLogsAWindowBoundaryOnceAtTheBoundary() throws Exception {
        String v = "cn=Windowed," + OPEN;
        volume(v);
        publish(v, 1);
        sweeper.sweep();                                     // the sweep's progress starts now
        String rita = start("rita"), cleo = start("cleo");
        Instant opens = Instant.now().plusSeconds(2);
        edition(v, 2, true, opens.toString(), null);
        Drained before = drain("rita", rita);
        assertTrue(about(before.events(), v).isEmpty(), "@2 is not yet effective: readers hear nothing of it");
        Thread.sleep(Math.max(0, opens.toEpochMilli() - System.currentTimeMillis()) + 300);
        FeedSweeper.Run run = sweeper.sweep();
        assertTrue(run.boundaries() >= 1, run.toString());
        assertEquals(0, sweeper.sweep().boundaries(), "a boundary is logged once");
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT count(*), bool_and(l.at = cc.effective_at) "
                + "FROM publication_log l JOIN library_nodes n ON n.node_id = l.volume_node_id JOIN catalog_cards cc ON cc.volume_node_id = n.node_id "
                + "AND cc.version_num = 2 WHERE n.call_number = '" + v + "' AND l.kind = 'WINDOW_OPENED'")) {
            rs.next();
            assertEquals(1, rs.getInt(1));
            assertTrue(rs.getBoolean(2), "at the boundary, not the sweep");
        }
        Drained r = drainUntil("rita", before.cursor(), e -> !about(e, v).isEmpty());
        List<JsonNode> changed = about(r.events(), v);
        assertEquals(1, changed.size(), changed.toString());
        assertEquals(1, changed.get(0).path("from").asInt());
        assertEquals(2, changed.get(0).path("to").asInt());
        Drained c = drainUntil("cleo", cleo, e -> about(e, v).stream().anyMatch(x -> "window.opened".equals(x.path("kind").asText())));
        assertTrue(kinds(about(c.events(), v)).contains("window.opened"));
    }

    @Test
    void aBoundaryWhoseEditionCommittedLateIsStillLoggedOnce() throws Exception {
        String v = "cn=LateWindow," + OPEN;
        volume(v);
        publish(v, 1);
        sweeper.sweep();
        Thread.sleep(200);
        sweeper.sweep();                                     // progress is now past the boundary below
        // an Edition whose effective time the sweeps have already passed, committed only now (its transaction ran long)
        edition(v, 2, true, Instant.now().minusSeconds(60).toString(), null);
        assertTrue(sweeper.sweep().boundaries() >= 1, "the look-back finds it");
        assertEquals(0, sweeper.sweep().boundaries(), "and logs it once");
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT count(*) FROM publication_log l "
                + "JOIN library_nodes n ON n.node_id = l.volume_node_id WHERE n.call_number = '" + v + "' AND l.kind = 'WINDOW_OPENED'")) {
            rs.next();
            assertEquals(1, rs.getInt(1));
        }
    }

    @Test
    void aSnapshotShowsWhatTheReaderSeesNowAndItsCursorFollowsOn() throws Exception {
        List<String> docs = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            String v = "cn=Snap" + i + "," + OPEN;
            volume(v);
            publish(v, 1);
            docs.add(v);
        }
        String hidden = "cn=SnapSealed," + SEALED;
        volume(hidden);
        publish(hidden, 1);
        Set<String> seen = new TreeSet<>();
        Answer page = ask("rita", "/api/v1/feed/snapshot", "under", OPEN, "limit", "2");
        assertEquals(200, page.status(), page.text());
        String cursor = page.body().path("cursor").asText();
        while (true) {
            page.body().path("items").forEach(i -> seen.add(i.path("callNumber").asText()));
            assertEquals(Set.of(), Set.copyOf(fields(page.body())).stream().filter(f -> !Set.of("items", "page", "cursor").contains(f))
                    .collect(java.util.stream.Collectors.toSet()));
            if (!page.body().has("page")) {
                break;
            }
            page = ask("rita", "/api/v1/feed/snapshot", "page", page.body().path("page").asText());
            assertEquals(200, page.status(), page.text());
        }
        assertTrue(seen.containsAll(docs), seen.toString());
        assertFalse(seen.contains(hidden));
        publish(docs.get(0), 2);
        Drained d = drainUntil("rita", cursor, e -> !about(e, docs.get(0)).isEmpty());
        assertTrue(about(d.events(), docs.get(0)).stream().anyMatch(e -> e.path("to").asInt() == 2), "the snapshot's cursor follows on");
    }

    @Test
    void aLongPollWaitsToItsBoundaryWhenNothingComes() throws Exception {
        String cursor = start("vic", "kinds", "model.card.approved");
        Drained d = drain("vic", cursor);
        Answer a = ask("vic", "/api/v1/feed", "cursor", d.cursor(), "wait", "1");
        assertEquals(200, a.status());
        assertTrue(a.nanos() >= 1_000_000_000L, "padded to the wait boundary: " + a.nanos());
        assertTrue(a.body().path("events").isEmpty());
    }

    @Test
    void everyCallIsAudited() throws Exception {
        start("ivy");
        ask("ivy", "/api/v1/feed", "under", HR);
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT DISTINCT outcome FROM audit_log WHERE principal_id = 'ivy' AND action LIKE 'feed.%'")) {
            Set<String> outcomes = new TreeSet<>();
            while (rs.next()) {
                outcomes.add(rs.getString(1));
            }
            assertEquals(Set.of("ALLOWED", "DENIED"), outcomes);
        }
    }

    @Test
    void agentsReadTheSameFeedThroughMcp() throws Exception {
        String v = "cn=ViaMcp," + OPEN;
        volume(v);
        JsonNode first = mcpRead("bot", "suci://events");
        assertEquals(Set.of("events", "cursor"), fields(first), first.toString());
        String cursor = first.path("cursor").asText();
        publish(v, 1);
        List<JsonNode> seen = new ArrayList<>();
        for (int i = 0; i < 200 && about(seen, v).isEmpty(); i++) {
            JsonNode page = mcpRead("bot", "suci://events/" + cursor);
            page.path("events").forEach(seen::add);
            cursor = page.path("cursor").asText();
        }
        assertEquals(1, about(seen, v).size(), seen.toString());
        assertTrue(mcpError("rita", "suci://events/" + cursor), "another's cursor opens nothing");
    }

    JsonNode mcpCall(String who, String uri) throws Exception {
        String call = json.writeValueAsString(java.util.Map.of("jsonrpc", "2.0", "id", 1, "method", "resources/read", "params", java.util.Map.of("uri", uri)));
        var req = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost:" + port + "/api/v1/mcp")).header("Authorization", bearer(who))
                .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(call)).build();
        var res = java.net.http.HttpClient.newHttpClient().send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
        String body = res.body().strip();
        if (!body.startsWith("{")) {
            body = body.lines().filter(l -> l.startsWith("data:")).findFirst().orElse("data:{}").substring(5).strip();
        }
        return json.readTree(body);
    }

    JsonNode mcpRead(String who, String uri) throws Exception {
        JsonNode r = mcpCall(who, uri);
        return json.readTree(r.path("result").path("contents").get(0).path("text").asText());
    }

    boolean mcpError(String who, String uri) throws Exception {
        return mcpCall(who, uri).has("error");
    }

    @Test
    void theSameAddressStreamsPagesAsServerSentEvents() throws Exception {
        String v = "cn=Streamed," + OPEN;
        volume(v);
        var req = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost:" + port + "/api/v1/feed")).header("Authorization", bearer("rita"))
                .header("Accept", "text/event-stream").GET().build();
        var res = java.net.http.HttpClient.newHttpClient().send(req, java.net.http.HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, res.statusCode());
        List<String> lines = java.util.Collections.synchronizedList(new ArrayList<>());
        Thread reader = Thread.ofVirtual().start(() -> {
            try (var in = new java.io.BufferedReader(new java.io.InputStreamReader(res.body(), java.nio.charset.StandardCharsets.UTF_8))) {
                for (String l; (l = in.readLine()) != null;) {
                    lines.add(l);
                }
            } catch (java.io.IOException ignored) {
                // closed by the test
            }
        });
        long end = System.nanoTime() + 20_000_000_000L;
        while (lines.stream().noneMatch(l -> l.startsWith("event:cursor")) && System.nanoTime() < end) {
            Thread.sleep(20);
        }
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("event:cursor")), "the stream opens with its cursor: " + lines);
        publish(v, 1);
        while (lines.stream().noneMatch(l -> l.startsWith("data:") && l.contains(v)) && System.nanoTime() < end) {
            Thread.sleep(20);
        }
        res.body().close();
        reader.interrupt();
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("data:") && l.contains(v) && l.contains("volume.edition.changed")), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("event:page")));
    }

    @Test
    void aShredIsJudgedJustBeforeItAndAnAuditorFollowsTheAsOfHalfAlone() throws Exception {
        String v = "cn=Shredded," + OPEN;
        volume(v);
        String sam = start("sam"), rev2 = start("rev2");
        UUID card = publish(v, 1);
        Thread.sleep(50);
        // both lose READ in the shred's own transaction: at the shred's instant neither may read, just before it both could
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("WITH old AS (UPDATE role_assignments SET tx_to = now() WHERE principal_id IN ('sam', 'rev2') AND role_id = 'reader' "
                        + "AND tx_to IS NULL RETURNING *) INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, valid_to, granted_by) "
                        + "SELECT principal_id, role_id, scope_path, valid_from, now(), 'setup' FROM old");
            }
            event(c, card, "SHREDDED");
            c.commit();
        }
        Thread.sleep(50);
        Drained a = drainUntil("sam", sam, e -> about(e, v).size() >= 2);
        List<JsonNode> told = about(a.events(), v);
        assertEquals(2, told.size(), "the auditor may not read now, yet hears both: " + told);
        assertEquals(1, told.get(1).path("from").asInt());
        assertTrue(told.get(1).path("to").isNull(), "the shred, judged a microsecond before it");
        assertTrue(about(drain("rev2", rev2).events(), v).isEmpty(), "a reader without audit.read needs the now half too");
    }

    @Test
    void pastTheCapTheOldestFeedClosesAndAnswers410() throws Exception {
        String oldest = start("cap");
        for (int i = 0; i < 20; i++) {
            start("cap");
        }
        Answer gone = ask("cap", "/api/v1/feed", "cursor", oldest);
        assertEquals(410, gone.status(), gone.text());
        assertEquals(FeedService.CLOSED, gone.body().path("detail").asText());
    }

    @Test
    void aLimitOfOneStillTellsBothEventsOfOneRow() throws Exception {
        String v = "cn=BothKinds," + OPEN;
        volume(v);
        String cleo = start("cleo", "under", v);
        publish(v, 1);
        List<JsonNode> page = List.of();
        String at = cleo;
        for (int i = 0; i < 400 && page.isEmpty(); i++) {
            Answer a = ask("cleo", "/api/v1/feed", "cursor", at, "limit", "1");
            page = listOf(a.body().path("events"));
            at = a.body().path("cursor").asText();
        }
        assertEquals(List.of("edition.published", "volume.edition.changed"), kinds(page), "a row's events are never split across pages");
    }

    @Test
    void aStreamResumedWithLastEventIdGoesOnPastWhatItScanned() throws Exception {
        String v = "cn=Resumed," + OPEN;
        volume(v);
        List<String> first = sse(null, 2_500, null);
        String lastId = first.stream().filter(l -> l.startsWith("id:")).reduce((x, y) -> y).orElseThrow().substring(3).strip();
        assertTrue(first.stream().filter(l -> l.startsWith("event:cursor")).count() >= 2, "the cursor on every beat, with no events: " + first);
        publish(v, 1);
        List<String> second = sse(lastId, 20_000, l -> l.startsWith("data:") && l.contains(v));
        assertTrue(second.stream().anyMatch(l -> l.startsWith("data:") && l.contains(v)), "resumed and told what came after: " + second);
    }

    /** The lines of a stream as rita, for {@code millis} or until a line matches {@code until}. */
    List<String> sse(String lastEventId, long millis, java.util.function.Predicate<String> until) throws Exception {
        var b = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost:" + port + "/api/v1/feed")).header("Authorization", bearer("rita"))
                .header("Accept", "text/event-stream");
        if (lastEventId != null) {
            b.header("Last-Event-ID", lastEventId);
        }
        var res = java.net.http.HttpClient.newHttpClient().send(b.GET().build(), java.net.http.HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, res.statusCode());
        List<String> lines = java.util.Collections.synchronizedList(new ArrayList<>());
        Thread reader = Thread.ofVirtual().start(() -> {
            try (var in = new java.io.BufferedReader(new java.io.InputStreamReader(res.body(), java.nio.charset.StandardCharsets.UTF_8))) {
                for (String l; (l = in.readLine()) != null;) {
                    lines.add(l);
                }
            } catch (java.io.IOException ignored) {
                // closed by the test
            }
        });
        long end = System.nanoTime() + millis * 1_000_000L;
        while (System.nanoTime() < end && (until == null || lines.stream().noneMatch(until))) {
            Thread.sleep(20);
        }
        res.body().close();
        reader.interrupt();
        return new ArrayList<>(lines);
    }

    static List<JsonNode> listOf(JsonNode array) {
        List<JsonNode> out = new ArrayList<>();
        array.forEach(out::add);
        return out;
    }
}
