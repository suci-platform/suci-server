// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.diff.DiffWorkers;
import com.ash.suci.app.ripple.RippleWorkers;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgEditionKeys;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Leakage v10, the {@code store} family (S16 §6, ruling 1, §0 "Shred"), through the real server and the real Dock: two policies, each published
 * twice through the Dock (sealed, in the lake), each with a procedure quoting its old figure and a Librarian answer that used the passage that
 * changed. The diff and the ripple are driven by hand (their schedules are an hour), so the figures are in place before either reads them.
 * <ol>
 * <li>{@code s1}: {@code edition_diffs}, {@code edition_diff_items}, {@code tasks} (detail and every other column), {@code answer_notices},
 * {@code ripple_runs} and every audit line, each row searched whole for the passages' words, the titles, the figures (as written and as
 * stored) and the labels (the facts' concept and subject, and the literal terms of the Edition graphs): none;</li>
 * <li>{@code s2}: a shred of the earlier card of one policy and of the later card of the other: no diff or diff item with either, no task
 * detail or note of a task from, to or about either, no notice of a run from or to either, no hash of either's passages in those tables, and
 * no id of those diffs, tasks or runs in any file of the lake; the tasks and notices are found again by the ids taken before the shred. The
 * lake is listed (path, size, SHA-256) after the publishes, after the diff and the ripple, before the shreds and after each: the diff and the
 * ripple add or change no file, and a shred changes none outside its Edition's own Library table;</li>
 * <li>the control {@code planted-store}: a passage's word written into an audit line, which {@code s1}'s search must find; and a text value
 * written into a task's detail, which the schema must refuse.</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(LeakageV10Recorder.class)
@V10(family = "store")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV10StoreServerTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-leakv10-store");
    static final String BANK = "o=Bank", RISK = "ou=Risk,o=Bank", OPS = "ou=Ops,o=Bank";
    static final String POL = "ou=Pol," + RISK, PROCS = "ou=Proc," + OPS;
    static final String POL_A = "cn=PolA," + POL, POL_B = "cn=PolB," + POL, PROC_A = "cn=ProcA," + PROCS, PROC_B = "cn=ProcB," + PROCS;
    static final String CONCEPT = "urn:concept:canary-limit", SUBJECT = "urn:desk:canary";
    static final String TITLE_A = "Canary Limits Alpha", TITLE_B = "Canary Limits Beta";
    /** Words of the passages, the titles, the figures' digits (as written and in any number form) and the facts' labels. */
    static final List<String> FIXED = List.of("PELICANSTORE", "HERONSTORE", "OSPREYSTORE", "EGRETSTORE", TITLE_A, TITLE_B, "12,345,678", "10,987,654",
            "23,456,789", "21,098,765", "2345678", "0987654", "3456789", "1098765", CONCEPT, SUBJECT);
    static final Pattern NOT_A_LABEL = Pattern.compile("^(\\d{4}-.*|[0-9a-f]{64}|[0-9a-f-]{36}|.*=.*|urn:.*|http.*)$");
    static final List<String> TABLES = List.of("edition_diffs", "edition_diff_items", "tasks", "answer_notices", "ripple_runs", "audit_log");
    static final Map<String, JsonNode> docs = new LinkedHashMap<>();
    static final Map<String, String> answers = new LinkedHashMap<>();
    static boolean built;
    /** The lake (path → size and SHA-256) after the four publishes, before the diff or the ripple ran; and once both had finished. */
    static Map<String, String> lakeBeforeDiff, lakeAfterRipple;

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    DiffWorkers diffWorkers;
    @Autowired
    RippleWorkers rippleWorkers;
    @Autowired
    PgEditionKeys editionKeys;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_leakv10s_", "leakv10-store-1", ds -> {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse(BANK), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse(RISK), NodeType.WING, "Risk");
            dir.add(CallNumber.parse(OPS), NodeType.WING, "Ops");
            dir.add(CallNumber.parse(POL), NodeType.STACK, "Pol");
            dir.add(CallNumber.parse(PROCS), NodeType.STACK, "Proc");
            for (String v : List.of(POL_A, POL_B, PROC_A, PROC_B)) {
                dir.add(CallNumber.parse(v), NodeType.VOLUME, v.substring(3, v.indexOf(',')));
            }
            PgAccessControl ac = new PgAccessControl(ds);
            Instant past = Instant.now().minusSeconds(3600);
            ac.addPrincipal("cara", PrincipalKind.USER, "cara");
            ac.addPrincipal("owen", PrincipalKind.USER, "owen");
            ac.assignRole("cara", "curator", CallNumber.parse(BANK), past, "setup");
            ac.assignRole("owen", "reader", CallNumber.parse(RISK), past, "setup");
            ac.assignRole("owen", "reader", CallNumber.parse(OPS), past, "setup");
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(true);
                V10Bank.signingKey(c, "leakv10-store-1");
            }
        });
        // the diff and the ripple wait for the test to drive them, so the figures are written before either reads an Edition
        registry.add("suci.diff.follow-millis", () -> "3600000");
        registry.add("suci.diff.compute-millis", () -> "3600000");
        registry.add("suci.ripple.match-millis", () -> "3600000");
        registry.add("suci.ripple.run-millis", () -> "3600000");
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    static String body(String word, String figure, String other) {
        return "The " + word + " desk keeps its VaR under EUR " + figure + " at all times.\n\nSettlement " + other + " runs every evening.";
    }

    String card(String doc) {
        return docs.get(doc).path("cardId").asText();
    }

    /** The world, once: four Dock publishes, the figures beside them, the quoting procedures, the answers, then the diff and the ripple. */
    void world() throws Exception {
        if (built) {
            return;
        }
        docs.put("a1", F.publish(mvc, "cara", POL_A, V8Fixture.doc(TITLE_A, body("PELICANSTORE", "12,345,678", "HERONSTORE")), "INTERNAL", null));
        docs.put("b1", F.publish(mvc, "cara", POL_B, V8Fixture.doc(TITLE_B, body("OSPREYSTORE", "23,456,789", "EGRETSTORE")), "INTERNAL", null));
        figure(card("a1"), "12345678");
        figure(card("b1"), "23456789");
        docs.put("a2", F.publish(mvc, "cara", POL_A, V8Fixture.doc(TITLE_A, body("PELICANSTORE", "10,987,654", "HERONSTORE")), "INTERNAL", null));
        docs.put("b2", F.publish(mvc, "cara", POL_B, V8Fixture.doc(TITLE_B, body("OSPREYSTORE", "21,098,765", "EGRETSTORE")), "INTERNAL", null));
        figure(card("a2"), "10987654");
        figure(card("b2"), "21098765");
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            for (String[] q : List.of(new String[] {PROC_A, "12345678"}, new String[] {PROC_B, "23456789"})) {
                UUID card = V10Bank.card(c, q[0], 1, null);
                V10Bank.passages(c, card, "Desk procedure", "The desk keeps its VaR under the limit the policy sets.");
                V10Bank.fact(c, card, 1, 0, null, CONCEPT, q[1], "EUR", "t1");
                V10Bank.event(c, card, "PUBLISHED");
                V10Bank.exec(c, "INSERT INTO volume_owners (node_id, principal_id, set_by, change_id) SELECT node_id, 'owen', 'owen', gen_random_uuid() "
                        + "FROM library_nodes WHERE call_number = '" + q[0] + "'");
            }
            UUID shelf = V10Bank.shelf(c, RISK, "owen");
            for (String[] p : List.of(new String[] {"a", card("a1"), card("a2")}, new String[] {"b", card("b1"), card("b2")})) {
                // a passage of the earlier Edition that the later one no longer has
                try (PreparedStatement ps = c.prepareStatement("SELECT k.ordinal, k.chunk_sha256 FROM catalog_chunks k WHERE k.card_id = ?::uuid AND NOT EXISTS "
                        + "(SELECT 1 FROM catalog_chunks j WHERE j.card_id = ?::uuid AND j.chunk_sha256 = k.chunk_sha256) ORDER BY k.ordinal LIMIT 1")) {
                    ps.setString(1, p[1]);
                    ps.setString(2, p[2]);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            throw new IllegalStateException("no passage of " + p[0] + " changed between its Editions");
                        }
                        answers.put(p[0], V10Bank.answer(c, "owen", shelf, UUID.fromString(p[1]), rs.getInt(1), rs.getString(2)).toString());
                    }
                }
            }
        }
        lakeBeforeDiff = lake();
        long until = System.nanoTime() + 180_000_000_000L;
        String done = "SELECT count(*) FROM ripple_runs WHERE card_id IN ('" + card("a2") + "', '" + card("b2") + "') AND state = 'DONE'";
        while (V10Bank.count(ds, done) < 2) {
            if (System.nanoTime() > until) {
                throw new IllegalStateException("the ripples of the two policies never finished");
            }
            diffWorkers.follow();
            diffWorkers.poll();
            rippleWorkers.follow();
            rippleWorkers.poll();
            Thread.sleep(200);
        }
        for (String x : List.of(card("a2"), card("b2"))) {
            if (V10Bank.count(ds, "SELECT count(*) FROM tasks WHERE source_card = '" + x + "' AND detail IS NOT NULL") < 1) {
                throw new IllegalStateException("no task was made from " + x + ", so the search would read empty tables");
            }
        }
        for (String a : answers.values()) {
            if (V10Bank.count(ds, "SELECT count(*) FROM answer_notices WHERE answer_id = '" + a + "'") < 1) {
                throw new IllegalStateException("no notice was made for answer " + a);
            }
        }
        if (V10Bank.count(ds, "SELECT count(*) FROM edition_diff_items") < 4) {
            throw new IllegalStateException("the diffs hold too few items to search");
        }
        lakeAfterRipple = lake();
        built = true;
    }

    /** Every file of the lake: its path, size and SHA-256 (review ruling 5: whatever the format, a file added or changed shows). */
    Map<String, String> lake() throws Exception {
        Path root = F.home.resolve("lake");
        if (!Files.isDirectory(root)) {
            throw new IllegalStateException("the Dock wrote no lake under " + root);
        }
        Map<String, String> out = new java.util.TreeMap<>();
        try (var files = Files.walk(root)) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                byte[] bytes = Files.readAllBytes(f);
                out.put(root.relativize(f).toString().replace('\\', '/'), bytes.length + " "
                        + java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)));
            }
        }
        return out;
    }

    /** The paths added, removed or changed between two listings, those under {@code allowed} (when not null) left out. */
    static List<String> changed(Map<String, String> before, Map<String, String> after, String allowed) {
        java.util.TreeSet<String> paths = new java.util.TreeSet<>(before.keySet());
        paths.addAll(after.keySet());
        List<String> out = new ArrayList<>();
        for (String path : paths) {
            if (!java.util.Objects.equals(before.get(path), after.get(path)) && (allowed == null || !path.startsWith(allowed))) {
                out.add((before.containsKey(path) ? after.containsKey(path) ? "changed " : "removed " : "added ") + path);
            }
        }
        return out;
    }

    /** The policy's figure for the procedures to quote: a Tier 2 fact of its own (the Dock's Tier 1 subjects are its Edition's own). */
    void figure(String card, String value) throws Exception {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            V10Bank.fact(c, UUID.fromString(card), 2, 900, SUBJECT, CONCEPT, value, "EUR", "t2-leakv10");
        }
    }

    /** Everything to search for: the fixed words, figures and labels, and the literal terms of the policies' Edition graphs. */
    List<String> needles() throws Exception {
        List<String> out = new ArrayList<>(FIXED);
        String cards = String.join("','", card("a1"), card("a2"), card("b1"), card("b2"));
        for (String lexical : V8Fixture.sql(ds, "SELECT DISTINCT t.lexical FROM rdf_quads q JOIN rdf_graphs g ON g.graph_id = q.g JOIN rdf_terms t ON t.term_id = q.o "
                + "WHERE g.card_id IN ('" + cards + "') AND t.kind <> 1 AND length(t.lexical) >= 12")) {
            if (!NOT_A_LABEL.matcher(lexical).matches() && !lexical.equals("Desk procedure")) {
                out.add(lexical);
            }
        }
        return out;
    }

    /** Each table row (searched whole, as text) holding any of the needles: empty when none does. */
    List<String> found(List<String> needles) throws Exception {
        List<String> out = new ArrayList<>();
        try (Connection c = ds.getConnection()) {
            for (String table : TABLES) {
                try (PreparedStatement ps = c.prepareStatement("SELECT x::text FROM " + table + " x WHERE position(? IN x::text) > 0 LIMIT 3")) {
                    for (String needle : needles) {
                        ps.setString(1, needle);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                out.add(table + " holds '" + needle + "': " + rs.getString(1));
                            }
                        }
                    }
                }
            }
        }
        return out;
    }

    @Test
    @Order(1)
    @V10(key = "s1")
    void noStoredDiffTaskNoticeRunOrAuditLineHoldsTextValuesOrLabels() throws Exception {
        world();
        assertEquals(List.of(), found(needles()), "the stored diff and ripple hold references only, and so does the audit");
    }

    @Test
    @Order(2)
    @V10(key = "s2")
    void aShredOfEitherCardLeavesNoDiffItemTaskDetailOrNoticeOnPostgresqlOrInTheLake() throws Exception {
        world();
        List<String> found = new ArrayList<>();
        // the diff and the ripple write nothing to the lake (review B5): not while they ran, and not since
        for (String d : changed(lakeBeforeDiff, lakeAfterRipple, null)) {
            found.add("the diff or the ripple " + d + " in the lake");
        }
        Map<String, String> before = lake();
        for (String d : changed(lakeAfterRipple, before, null)) {
            found.add("before the shreds, the lake " + d);
        }
        for (String doc : List.of("a1", "b2")) {                       // the earlier card of one policy, the later card of the other
            String x = card(doc);
            String runs = "SELECT run_id FROM ripple_runs WHERE card_id = '" + x + "' OR previous_card_id = '" + x + "'";
            List<String> diffIds = V8Fixture.sql(ds, "SELECT diff_id::text FROM edition_diffs WHERE card_a = '" + x + "' OR card_b = '" + x + "'");
            List<String> runIds = V8Fixture.sql(ds, runs.replace("SELECT run_id", "SELECT run_id::text"));
            List<String> taskIds = V8Fixture.sql(ds, "SELECT task_id::text FROM tasks WHERE source_card = '" + x + "' OR dependent_card = '" + x
                    + "' OR source_run IN (" + runs + ")");
            List<String> hashes = V8Fixture.sql(ds, "SELECT chunk_sha256 FROM catalog_chunks WHERE card_id = '" + x + "'");
            String answer = answers.get(doc.substring(0, 1));            // the answer that used a passage of this policy's earlier Edition
            String table = V8Fixture.one(ds, "SELECT split_part(lake_snapshot_ref, '/', 1) || '/' FROM catalog_cards WHERE card_id = '" + x + "'");
            if (diffIds.isEmpty() || runIds.isEmpty() || taskIds.isEmpty() || hashes.isEmpty()) {
                throw new IllegalStateException("before the shred of " + doc + " there was nothing to forget: diffs " + diffIds + ", runs " + runIds + ", tasks "
                        + taskIds);
            }
            com.ash.suci.app.ShredApproval.destroy(editionKeys, ds, docs.get(doc).path("keyId").asText(), "cara");   // S17 review L13: a key.shred needs three people
            if (!V10Bank.await(ds, "SELECT (NOT EXISTS (SELECT 1 FROM edition_diffs WHERE card_a = '" + x + "' OR card_b = '" + x + "'))::int", 1, 120)) {
                found.add(doc + ": a diff with the shredded card is still there two minutes after the shred");
            }
            String ids = "ARRAY['" + String.join("','", diffIds) + "']::uuid[]";
            long items = V10Bank.count(ds, "SELECT count(*) FROM edition_diff_items WHERE diff_id = ANY (" + ids + ")");
            if (items > 0) {
                found.add(doc + ": " + items + " diff item(s) of its diffs are left");
            }
            // the tasks and notices found again by the ids taken before the shred (review L4), not by columns the shred may have cleared
            long details = V10Bank.count(ds, "SELECT count(*) FROM tasks WHERE task_id = ANY (ARRAY['" + String.join("','", taskIds) + "']::uuid[]) "
                    + "AND (detail IS NOT NULL OR note_enc IS NOT NULL OR key_enc IS NOT NULL)");
            if (details > 0) {
                found.add(doc + ": " + details + " task(s) keep their detail or note");
            }
            long notices = V10Bank.count(ds, "SELECT count(*) FROM answer_notices WHERE answer_id = '" + answer + "' OR run_id = ANY (ARRAY['"
                    + String.join("','", runIds) + "']::uuid[])");
            if (notices > 0) {
                found.add(doc + ": " + notices + " notice(s) of its runs are left");
            }
            for (String h : hashes) {
                for (String t : List.of("edition_diff_items", "tasks", "answer_notices", "ripple_runs")) {
                    if (V10Bank.count(ds, "SELECT count(*) FROM " + t + " x WHERE position('" + h + "' IN x::text) > 0") > 0) {
                        found.add(doc + ": " + t + " holds the hash of one of its passages");
                    }
                }
            }
            List<String> named = new ArrayList<>(diffIds);
            named.addAll(runIds);
            named.addAll(taskIds);
            found.addAll(inTheLake(doc, named));
            // after a shred only the shredded Edition's own files may differ: rows share the files of their Library's table, so that table
            // is the narrowest bound a listing gives
            Map<String, String> after = lake();
            for (String d : changed(before, after, table)) {
                found.add(doc + ": after its shred the lake " + d);
            }
            before = after;
        }
        assertEquals(List.of(), found, "a shred removes a card's diffs, its tasks' details and its notices");
    }

    /** Every file of the lake whose bytes or path name one of these ids, or whose path names a diff, task or notice table. */
    List<String> inTheLake(String doc, List<String> ids) throws Exception {
        List<String> out = new ArrayList<>();
        Path lake = F.home.resolve("lake");
        if (!Files.isDirectory(lake)) {
            throw new IllegalStateException("the Dock wrote no lake under " + lake);
        }
        try (var files = Files.walk(lake)) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                String path = lake.relativize(f).toString();
                for (String t : List.of("edition_diff", "ripple", "answer_notice", "tasks")) {
                    if (path.contains(t)) {
                        out.add(doc + ": the lake holds " + path);
                    }
                }
                String bytes = new String(Files.readAllBytes(f), StandardCharsets.ISO_8859_1);
                for (String id : ids) {
                    if (bytes.contains(id) || path.contains(id)) {
                        out.add(doc + ": the lake's " + path + " names " + id);
                    }
                }
            }
        }
        return out;
    }

    /** The control: a passage's word written into an audit line; s1's search must find it. */
    @Test
    @Order(9)
    @V10(key = "planted-store", control = true)
    void aPassageWrittenIntoAnAuditLineIsFound() throws Exception {
        world();
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            V10Bank.exec(c, "INSERT INTO audit_log (principal_id, action, target, outcome, detail, node_id) VALUES ('cara', 'edition.diff', '" + POL_A
                    + "', 'ALLOWED', '{\"planted\":\"The PELICANSTORE desk\"}', 'leakv10-store-1')");
        }
        assertFalse(found(List.of("PELICANSTORE")).isEmpty(), "the planted leak went unseen");
        // the table the search cannot be planted in is closed (review L6): a text value in a task's detail is refused by refs_only
        java.sql.SQLException refused = org.junit.jupiter.api.Assertions.assertThrows(java.sql.SQLException.class, () -> {
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(true);
                V10Bank.exec(c, "INSERT INTO tasks (kind, node_id, assignee_principal, detail) SELECT 'ripple.quote', node_id, 'owen', "
                        + "'{\"sentence\":\"The PELICANSTORE desk\"}'::jsonb FROM library_nodes WHERE call_number = '" + PROC_A + "'");
            }
        }, "a text value in tasks.detail was stored");
        assertTrue(String.valueOf(refused.getMessage()).contains("tasks_detail"), "refused by the detail check, not by something else: "
                + refused.getMessage());
    }
}
