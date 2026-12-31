// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgDirectory;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Reading a diff against PostgreSQL (S16 §1, §2): both Editions or one 404, the same sentence for a missing Volume, a hidden one, a missing
 * Edition, a held one and a shredded one; a held Edition as one side for a curator only; references only in the stored rows and the audit;
 * the mirror read the other way round; the job and the 202 path; nothing written about a shredded Edition.
 */
class DiffReaderTest {

    static DiffTestDatabase db;
    static ExecutorService pool;
    static DiffReader reader;
    static DiffJob job;
    static SideReader sides;

    static final String TITLE = "Market Risk Limits Policy";
    static final String OLD = "The VaR limit for the trading desk is EUR 12m at 99% confidence over one day.";
    static final String NEW = "The VaR limit for the trading desk is EUR 10m at 99% confidence over one day.";
    static final CallNumber V = vol("V"), H = vol("H"), W = vol("W"), X = vol("X"), Y = vol("Y"), NOPE = vol("Nope");
    static UUID v1, v2, v3, h1, h2, w1, w2, x1, x2, y1, y2;

    static CallNumber vol(String name) {
        return CallNumber.parse("cn=" + name + ",ou=S,ou=Risk,o=Bank");
    }

    /** A reader who may compare V, W, X and Y, now and at every instant; H is beyond them. */
    static DiffViewer reader() {
        DiffViewer.Covers compare = n -> V.contains(n) || W.contains(n) || X.contains(n) || Y.contains(n);
        return new DiffViewer("u1", null, false, compare, DiffViewer.Covers.NONE, (v, at) -> compare.covers(v), DiffViewer.Graphs.NONE);
    }

    /** The same reader, a curator at V as well. */
    static DiffViewer curator() {
        DiffViewer.Covers compare = n -> V.contains(n) || W.contains(n) || X.contains(n) || Y.contains(n);
        return new DiffViewer("c1", null, false, compare, V::contains, (v, at) -> compare.covers(v), DiffViewer.Graphs.NONE);
    }

    @BeforeAll
    static void build() throws SQLException {
        db = DiffTestDatabase.create();
        PgDirectory dir = new PgDirectory(db.ds);
        dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
        dir.add(CallNumber.parse("ou=Risk,o=Bank"), NodeType.WING, "Risk");
        dir.add(CallNumber.parse("ou=S,ou=Risk,o=Bank"), NodeType.STACK, "S");
        for (CallNumber v : List.of(V, H, W, X, Y)) {
            dir.add(v, NodeType.VOLUME, v.rdns().getFirst().value());
        }
        exec("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
        v1 = edition(V, 1, OLD, "12000000");
        v2 = edition(V, 2, NEW, "10000000");
        v3 = card(V, 3);                                                       // held on the Hold Shelf: never published
        passages(v3, TITLE, NEW, "A new rule on concentration applies from next year.");
        exec("INSERT INTO hold_shelf (card_id, reason, report_sha256) VALUES ('" + v3 + "', 'SHACL', repeat('c', 64))");
        h1 = edition(H, 1, OLD, "12000000");
        h2 = edition(H, 2, NEW, "10000000");
        w1 = edition(W, 1, OLD, "12000000");
        w2 = edition(W, 2, NEW, "10000000");
        exec("INSERT INTO edition_events (card_id, kind, actor) VALUES ('" + w1 + "', 'SHREDDED', 'test')");
        x1 = edition(X, 1, OLD, "12000000");
        x2 = edition(X, 2, NEW, "10000000");
        y1 = edition(Y, 1, OLD, "12000000");
        y2 = edition(Y, 2, NEW, "10000000");
        pool = Executors.newFixedThreadPool(2);
        sides = new SideReader((card, ordinal, keyId, sealed) -> {
            throw new IllegalStateException("No passage here is sealed.");
        }, SideReader.SingleValued.NONE);
        job = new DiffJob(db.ds, SemanticDiff1.INSTANCE, sides, "test");
        reader = new DiffReader(db.ds, job, sides, "test", pool);
    }

    @AfterAll
    static void drop() throws SQLException {
        if (pool != null) {
            pool.shutdownNow();
        }
        if (db != null) {
            db.close();
        }
    }

    static DiffReader.Request req(CallNumber volume, DiffReader.Bound from, DiffReader.Bound to) {
        return new DiffReader.Request(volume, from, to, null, 0, 100);
    }

    static DiffReader.Version n(int v) {
        return new DiffReader.Version(v);
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> items(DiffReader.Answer a) {
        return (List<Map<String, Object>>) ((DiffReader.Shown) a).body().get("items");
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> side(Map<String, Object> item, String s) {
        return (Map<String, Object>) item.get(s);
    }

    /** The number first, its values and difference read from the Editions now; stored rows and the audit hold references only. */
    @Test
    void aDiffShowsTheNumberFirstAndStoresReferencesOnly() throws SQLException {
        DiffReader.Answer a = reader.read(reader(), req(V, n(1), n(2)));
        assertInstanceOf(DiffReader.Shown.class, a);
        Map<String, Object> first = items(a).getFirst();
        assertEquals("NUMBERS", first.get("section"));
        assertEquals("CHANGED", first.get("kind"));
        assertEquals("document", first.get("group"));
        assertEquals("12000000", side(first, "a").get("value"));
        assertEquals("10000000", side(first, "b").get("value"));
        assertEquals("-2000000", first.get("difference"));
        Map<String, Object> text = items(a).getLast();
        assertEquals("TEXT", text.get("section"));
        assertEquals(OLD, side(text, "a").get("text"), "the text is read from the Edition at read time");
        assertTrue(text.containsKey("marks"));

        assertEquals(List.of(v1 + "|" + v2 + "|DONE"), strings("SELECT card_a || '|' || card_b || '|' || state FROM edition_diffs d JOIN library_nodes n "
                + "ON n.node_id = d.volume_node_id WHERE n.call_number = '" + V + "'"), "the earlier Edition first");
        String stored = String.join(" ", strings("SELECT row_to_json(i)::text FROM edition_diff_items i JOIN edition_diffs d USING (diff_id) WHERE d.card_a = '"
                + v1 + "'")) + String.join(" ", strings("SELECT row_to_json(d)::text FROM edition_diffs d WHERE d.card_a = '" + v1 + "'"));
        for (String secret : List.of("12m", "10m", "VaR", "EUR", "12000000", "10000000", "trading", "urn:concept")) {
            assertFalse(stored.contains(secret), "no text, value or label is stored: " + secret);
        }
        String audit = String.join(" ", strings("SELECT coalesce(detail::text, '') || target FROM audit_log WHERE action = 'edition.diff'"));
        for (String secret : List.of("12m", "VaR", "EUR", "12000000")) {
            assertFalse(audit.contains(secret), "no text in the audit: " + secret);
        }
        assertTrue(audit.contains(v1.toString()) && audit.contains("semantic-diff-1"), "both cards and the algorithm");
        assertEquals(strings("SELECT diff_sha256 FROM edition_diffs WHERE card_a = '" + v1 + "'").getFirst(), ((DiffReader.Shown) a).body().get("diffSha256"),
                "nothing hidden: the hash shown is the hash stored");
    }

    /** The diff the other way round is the stored one mirrored; worked out again, it is the same diff. */
    @Test
    void theOtherWayRoundIsTheMirrorAndTheDiffIsTheSameEveryTime() {
        DiffReader.Answer forward = reader.read(reader(), req(V, n(1), n(2))), back = reader.read(reader(), req(V, n(2), n(1)));
        Map<String, Object> f = items(forward).getFirst(), b = items(back).getFirst();
        assertEquals(side(f, "a").get("value"), side(b, "b").get("value"));
        assertEquals("2000000", b.get("difference"));
        String once = job.compute(v1, v2).orElseThrow().result().diffSha256(), twice = job.compute(v1, v2).orElseThrow().result().diffSha256();
        assertEquals(once, twice);
        assertEquals(once, ((DiffReader.Shown) forward).body().get("diffSha256"));
    }

    /** A tier run again on a side after its diff was stored (Tier 3 runs after publish): the stored diff is not used, and is worked out again. */
    @Test
    void aTierRunAgainAfterTheDiffIsWorkedOutAgain() throws SQLException {
        DiffReader.Answer first = reader.read(reader(), req(Y, n(1), n(2)));
        assertEquals("10000000", side(items(first).getFirst(), "b").get("value"));
        String before = strings("SELECT diff_id FROM edition_diffs WHERE card_a = '" + y1 + "'").getFirst();
        exec("UPDATE facts SET value = 9000000, value_text = 'EUR 9000000' WHERE card_id = '" + y2 + "'");       // the tier's rewrite of (card, tier)
        DiffReader.Answer again = reader.read(reader(), req(Y, n(1), n(2)));
        assertEquals("9000000", side(items(again).getFirst(), "b").get("value"));
        assertEquals("-3000000", items(again).getFirst().get("difference"));
        String after = strings("SELECT diff_id FROM edition_diffs WHERE card_a = '" + y1 + "'").getFirst();
        assertFalse(before.equals(after), "the stale row was replaced");
        assertEquals(strings("SELECT diff_sha256 FROM edition_diffs WHERE card_a = '" + y1 + "'").getFirst(), ((DiffReader.Shown) again).body().get("diffSha256"));
    }

    /** The Edition given now needs only the scope now; an earlier one, the caller's card at either end of a stretch it was shown. */
    @Test
    void theCurrentEditionNeedsOnlyTheScopeNow() throws SQLException {
        DiffViewer.Covers compare = n -> V.contains(n) || X.contains(n);
        DiffViewer late = new DiffViewer("u2", null, false, compare, DiffViewer.Covers.NONE, (v, at) -> false, DiffViewer.Graphs.NONE);
        assertInstanceOf(DiffReader.Shown.class, reader.read(late, req(X, n(2), n(2))), "granted after Edition 2 was published, it reads it now");
        assertEquals(new DiffReader.Missing(DiffReader.missing(X)), reader.read(late, req(X, n(1), n(2))), "Edition 1 was never theirs");
        Instant p1 = Instant.parse(strings("SELECT to_char(at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') FROM edition_events "
                + "WHERE card_id = '" + x1 + "' AND kind = 'PUBLISHED'").getFirst());
        Instant p2 = Instant.parse(strings("SELECT to_char(at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') FROM edition_events "
                + "WHERE card_id = '" + x2 + "' AND kind = 'PUBLISHED'").getFirst());
        Instant mid = p1.plusNanos(java.time.Duration.between(p1, p2).toNanos() / 2 / 1000 * 1000);
        DiffViewer midway = new DiffViewer("u3", null, false, compare, DiffViewer.Covers.NONE, (v, at) -> !at.isBefore(mid), DiffViewer.Graphs.NONE);
        assertInstanceOf(DiffReader.Shown.class, reader.read(midway, req(X, n(1), n(2))), "granted while Edition 1 was shown: the end of its stretch");
    }

    /** A missing Volume, a hidden one, a missing Edition, a held one, one before anything was published: one 404, one sentence. */
    @Test
    void eitherSideHiddenOrMissingIsTheOne404() throws SQLException {
        assertEquals(new DiffReader.Missing("There is no node " + H + "."), reader.read(reader(), req(H, n(1), n(2))));
        assertEquals(new DiffReader.Missing("There is no node " + NOPE + "."), reader.read(reader(), req(NOPE, n(1), n(2))));
        DiffReader.Answer missing = reader.read(reader(), req(V, n(1), n(9)));
        assertEquals(new DiffReader.Missing(DiffReader.missing(V)), missing);
        assertEquals(missing, reader.read(reader(), req(V, n(1), n(3))), "a held Edition, for a reader");
        assertEquals(missing, reader.read(reader(), req(V, n(9), n(3))));
        assertEquals(missing, reader.read(reader(), req(V, new DiffReader.At(Instant.parse("2000-01-01T00:00:00Z")), n(2))), "nothing was published then");
        assertInstanceOf(DiffReader.Refused.class, reader.read(reader(), req(V, n(1), new DiffReader.At(Instant.now().plusSeconds(60)))),
                "a later time is refused before anything is read");
        assertEquals(List.of(), strings("SELECT detail::text FROM audit_log WHERE action = 'edition.diff' AND outcome = 'DENIED' AND detail IS NOT NULL"),
                "a refusal names no card");
    }

    /** An agent with nobody behind it compares nothing: the same 404. */
    @Test
    void anAgentWithNobodyBehindItSeesNothing() {
        DiffViewer agent = new DiffViewer("bot", null, false, DiffViewer.Covers.NONE, DiffViewer.Covers.NONE, (v, at) -> false, DiffViewer.Graphs.NONE);
        assertEquals(new DiffReader.Missing(DiffReader.missing(V)), reader.read(agent, req(V, n(1), n(2))));
    }

    /** An instant resolves to the Edition this reader would have been given then. */
    @Test
    void anInstantResolvesToTheEditionGivenThen() {
        DiffReader.Answer a = reader.read(reader(), req(V, n(1), new DiffReader.At(Instant.now())));
        assertEquals(2, ((DiffReader.Shown) a).body().get("to"));
    }

    @Test
    void aHeldEditionIsOneSideForACuratorOnly() {
        DiffReader.Answer a = reader.read(curator(), req(V, n(2), n(3)));
        assertInstanceOf(DiffReader.Shown.class, a);
        assertTrue(items(a).stream().anyMatch(i -> "TEXT".equals(i.get("section")) && "ADDED".equals(i.get("kind"))));
        assertEquals(new DiffReader.Missing(DiffReader.missing(V)), reader.read(curator(), req(V, n(3), n(3))), "one side only");
    }

    /** A shredded Edition is not there, and nothing is written about it, by the reader, the job or the store. */
    @Test
    void aShreddedSideIsMissingAndNothingIsWrittenAboutIt() throws SQLException {
        assertEquals(new DiffReader.Missing(DiffReader.missing(W)), reader.read(reader(), req(W, n(1), n(2))));
        assertEquals(Optional.empty(), job.compute(w1, w2));
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            assertEquals(Optional.empty(), DiffStore.pending(c, nodeOf(W), w1, w2, true), "the schema refuses a row about a shredded Edition");
            c.rollback();
            c.setAutoCommit(true);
        }
        assertEquals(List.of("0"), strings("SELECT count(*) FROM edition_diffs WHERE card_a = '" + w1 + "' OR card_b = '" + w1 + "'"));
    }

    /** The publish follower's request: one row and one job however often asked; the job stores the diff once. */
    @Test
    void theJobStoresAPairOnce() throws SQLException {
        for (int i = 0; i < 2; i++) {
            try (Connection c = db.ds.getConnection()) {
                c.setAutoCommit(false);                                      // the follower's own transaction
                assertTrue(DiffJob.request(c, nodeOf(H), h1, h2).isPresent());
                c.commit();
                c.setAutoCommit(true);
            }
        }
        assertEquals(List.of("1"), strings("SELECT count(*) FROM work_queue w JOIN edition_diffs d ON d.diff_id::text = w.payload ->> 'diffId' WHERE d.card_a = '"
                + h1 + "'"));
        UUID diff = UUID.fromString(strings("SELECT diff_id FROM edition_diffs WHERE card_a = '" + h1 + "'").getFirst());
        DiffJob.Claim claim = claimOf(diff);
        assertEquals(DiffJob.Outcome.STORED, job.run(claim));
        assertEquals(List.of("DONE"), strings("SELECT state FROM edition_diffs WHERE card_a = '" + h1 + "'"));
        assertEquals(List.of("DONE"), strings("SELECT state FROM work_queue WHERE work_id = " + claim.workId()));
    }

    /** A pair not worked out within the bound is queued: 202 with the diff's id; the job then makes it, and the next read shows it. */
    @Test
    void aSlowPairIsQueuedAndShownOnceMade() throws Exception {
        ExecutorService busy = Executors.newSingleThreadExecutor();
        CountDownLatch hold = new CountDownLatch(1);
        busy.submit(() -> {
            hold.await();
            return null;
        });
        try {
            DiffReader slow = new DiffReader(db.ds, job, sides, "test", busy, Duration.ofMillis(50));
            DiffReader.Answer a = slow.read(reader(), req(X, n(2), n(1)));
            DiffReader.Accepted queued = assertInstanceOf(DiffReader.Accepted.class, a);
            assertEquals(List.of("PENDING"), strings("SELECT state FROM edition_diffs WHERE diff_id = '" + queued.diffId() + "'"));
            assertEquals(DiffReader.Accepted.class, slow.read(reader(), req(X, n(1), n(2))).getClass(), "still being worked out");
            DiffJob.Claim claim = claimOf(queued.diffId());
            assertEquals(DiffJob.Outcome.STORED, job.run(claim));
            assertInstanceOf(DiffReader.Shown.class, slow.read(reader(), req(X, n(2), n(1))));
        } finally {
            hold.countDown();
            busy.shutdownNow();
        }
    }

    /** Claims jobs until this diff's, running the others (another test's) on the way. */
    static DiffJob.Claim claimOf(UUID diff) {
        DiffJob.Claim claim = job.claim(Duration.ofMinutes(1)).orElseThrow();
        while (!claim.diffId().equals(diff)) {
            job.run(claim);
            claim = job.claim(Duration.ofMinutes(1)).orElseThrow();
        }
        return claim;
    }

    // ------------------------------------------------------------------------------------------------------------- the world

    static UUID nodeOf(CallNumber volume) throws SQLException {
        return UUID.fromString(strings("SELECT node_id FROM library_nodes WHERE call_number = '" + volume + "'").getFirst());
    }

    /** A published Edition: a title passage, the VaR passage, and the VaR limit as a Tier 1 fact. */
    static UUID edition(CallNumber volume, int version, String sentence, String value) throws SQLException {
        UUID card = card(volume, version);
        passages(card, TITLE, sentence);
        int at = TITLE.length() + 1 + sentence.indexOf(value.startsWith("12") ? "12m" : "10m");
        exec("INSERT INTO facts (card_id, tier, ordinal, kind, subject_iri, concept_iri, op, value, value_text, currency, span_ref, extractor) VALUES ('" + card
                + "', 1, 0, 'LIMIT', 'urn:desk:fx', 'urn:concept:var', '=', " + value + ", 'EUR " + value + "', 'EUR', 'char=" + at + "," + (at + 3) + "', 't1')");
        exec("INSERT INTO edition_events (card_id, kind, actor) VALUES ('" + card + "', 'PUBLISHED', 'test')");
        return card;
    }

    static UUID card(CallNumber volume, int version) throws SQLException {
        return UUID.fromString(strings("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, signed_manifest, "
                + "protection, lake_format, lake_snapshot_ref, edition_graph_uri) SELECT node_id, " + version + ", 'v=" + version + "," + volume + "', repeat('a', 64), "
                + "'\\x00', 'sk-test', '{}', 'NONE', 'delta', 's', 'urn:dn:v=" + version + "," + volume + "' FROM library_nodes WHERE call_number = '" + volume
                + "' RETURNING card_id").getFirst());
    }

    static void passages(UUID card, String... texts) throws SQLException {
        int at = 0;
        for (int i = 0; i < texts.length; i++) {
            try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_chunks (card_id, card_no, ordinal, kind, lang, "
                    + "heading, span_ref, words, chunk_sha256, chunker_version, content) SELECT card_id, card_no, ?, 'TEXT', 'en', '', ?, ?, ?, 'c1', ? FROM catalog_cards "
                    + "WHERE card_id = ?")) {
                ps.setInt(1, i);
                ps.setString(2, "char=" + at + "," + (at + texts[i].length()));
                ps.setInt(3, texts[i].split("\\s+").length);
                ps.setString(4, Fx.sha(texts[i]));
                ps.setString(5, texts[i]);
                ps.setObject(6, card);
                ps.executeUpdate();
            }
            at += texts[i].length() + 1;
        }
    }

    static void exec(String sql) throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    static List<String> strings(String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }
}
