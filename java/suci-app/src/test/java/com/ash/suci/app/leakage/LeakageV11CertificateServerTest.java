// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.records.RetentionSweepJob;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.certificates.PgCertificates;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Leakage v11, family {@code certificate} (design §6.4): a destruction certificate carries no title, hash or reason. Three destructions
 * through the real Dock, one per basis: SCHEDULE (decided by {@code coco}, approved by {@code coco2}, destroyed by {@code kim}), an erasure
 * on a DSAR case and an erasure on ORDER (proposed by {@code piper}, approved by {@code coco}, destroyed by {@code kim}); each Edition had
 * a matter of {@code hana}'s opened over it and released (with {@code coco2}) before its destruction. The control's Edition is destroyed
 * under a schedule whose citation is its own title, through the same doors.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(LeakageV11Recorder.class)
@V11(family = "certificate")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV11CertificateServerTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-leakv11-cert");
    static final String NODE = "leakv11-cert-1";
    static final String MR = V11Bank.MR, POL = V11Bank.POL;
    static final String BY_SCHEDULE = "cn=Cert Schedule," + MR, BY_DSAR = "cn=Cert Dsar," + MR, BY_ORDER = "cn=Cert Order," + MR,
            CITED = "cn=Cert Cited," + POL;
    static final String TITLE = "Egret Certificate Memorandum", FIGURE = "8,642,000";
    static final List<String> WORDS = List.of("EGRETCERT", "QUILLONBY", "MARROWFEN", "TASSELWICK");
    static final String SUBJECT = "Zelda Quorn";
    static final List<String> SUBJECT_FORMS = List.of(SUBJECT, "Quorn, Zelda", "ZQ-778812");
    static final String TEXT = String.join(" ", WORDS) + " The desk set " + FIGURE + " aside for " + SUBJECT + " (ZQ-778812).";
    static final String CLASSIFICATION = "INTERNAL";
    static final String DECISION = "REASONEGRET the Egret desk's records are past their period.";
    static final String APPROVAL = "REASONEGRETAPPROVAL the Egret decision is sound.";
    static final String MATTER_CODE = "M-EGRET", MATTER_TITLE = "Heronsgate Litigation Hold";
    /** The control's own title, the citation of the schedule it is destroyed under (§5): not one of the canaries of c1 to c4. */
    static final String CITED_TITLE = "Plover Cited Memorandum";
    static final String CONCEPT_EVENT = "urn:concept:v11-cert-closed";
    static final Set<String> TOP_KEYS = Set.of("v", "certificateId", "cardId", "callNumber", "edition", "keyId", "keyWipedAt", "at", "basis", "schedule",
            "erasure", "decidedBy", "approvedBy", "destroyedBy", "removed", "limits");
    static final Set<String> REQUIRED = Set.of("v", "certificateId", "cardId", "callNumber", "edition", "at", "basis", "removed", "limits");
    /** The eight kinds of {@code removed}: the seven names of {@code PgEditionKeys.eraseDerivedCounted} and {@code graphs}, a count (v11 ruling 4). */
    static final Set<String> EIGHT = Set.of("extractions", "facts", "chunks", "llmCalls", "answers", "rippleRows", "recordsRows", "graphs");
    /** The tables of §10 that c4 sweeps (with the prefixes {@code retention_}, {@code workflow_}, {@code wall_}). */
    static final List<String> C4_TABLES = List.of("destruction_certificates", "disposition_items", "erasure_requests", "erasure_request_cards", "legal_matters",
            "matter_scopes", "matter_custodians", "dsar_cases", "dsar_hits", "break_glass_grants", "tasks", "admin_changes", "audit_log");
    static final List<String> C4_PREFIXES = List.of("retention_", "workflow_", "wall_");
    static final List<String> S17_CHANGES = List.of("wall.open", "wall.insider.add", "wall.node.remove", "wall.close", "wall.cross", "breakglass.open",
            "matter.release", "retention.schedule.set", "retention.bind", "disposition.approve", "erasure.approve", "dsar.open", "workflow.bind");

    static final Map<String, UUID> cards = new LinkedHashMap<>();
    /** Certificate by basis: SCHEDULE, DSAR, ORDER, and CITED for the control. */
    static final Map<String, UUID> certificates = new LinkedHashMap<>();
    /** The content hash and every chunk SHA-256 of the three, taken before their destruction. */
    static final List<String> hashes = new ArrayList<>();
    static boolean built;

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    RetentionSweepJob sweep;

    V11Doors.Door door;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_leakv11c_", NODE, LeakageV11CertificateServerTest::seed);
        registry.add("suci.search.embed.models-dir", () -> F.home.resolve("no-models").toString());
        registry.add("suci.retention.sweep-first-seconds", () -> "86400");
        registry.add("suci.dsar.search-first-seconds", () -> "86400");
    }

    static void seed(DataSource ds) throws Exception {
        V11Bank.bank(ds, NODE);
        PgDirectory dir = new PgDirectory(ds);
        for (String v : List.of(BY_SCHEDULE, BY_DSAR, BY_ORDER, CITED)) {
            dir.add(CallNumber.parse(v), NodeType.VOLUME, v.substring(3, v.indexOf(',')));
        }
        new PgAccessControl(ds).addPrincipal("wendy", PrincipalKind.USER, "wendy");
        try (Connection c = ds.getConnection()) {
            V11Bank.role(c, "wendy", "writer", V11Bank.BANK);
        }
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    V11Doors.Door door() {
        if (door == null) {
            door = new V11Mvc(mvc, F);
        }
        return door;
    }

    // ------------------------------------------------------------------------------------------------------------------------ the world

    UUID publish(String volume, String title, String text) throws Exception {
        JsonNode p = F.publish(mvc, "wendy", volume, V8Fixture.doc(title, text), CLASSIFICATION, null);
        UUID card = UUID.fromString(p.path("cardId").asText());
        cards.put(volume, card);
        return card;
    }

    void schedule(String code, String citation, String at) throws Exception {
        V11Bank.approvedChange(door(), V11Doors.Request.post("/api/v1/retention/schedules", "{\"code\":" + V11Doors.q(code) + ",\"period\":\"P1D\","
                + "\"trigger\":\"EVENT\",\"eventConcept\":" + V11Doors.q(CONCEPT_EVENT) + ",\"action\":\"DESTROY\",\"citation\":" + V11Doors.q(citation)
                + ",\"reason\":\"Records of this desk are kept for a day after the account closes.\"}"), "rex", "coco2");
        String schedule = V8Fixture.one(ds, "SELECT schedule_id::text FROM retention_schedules WHERE code = '" + code + "' AND tx_to IS NULL");
        V11Bank.approvedChange(door(), V11Doors.Request.post("/api/v1/retention/bindings", "{\"node\":" + V11Doors.q(at) + ",\"schedule\":" + V11Doors.q(schedule)
                + ",\"reason\":\"This desk keeps its records by this schedule.\"}"), "rex", "coco2");
    }

    void event(String volume) {
        V11Bank.ok(door().post("rex", "/api/v1/retention/events", "{\"volume\":" + V11Doors.q(volume) + ",\"concept\":" + V11Doors.q(CONCEPT_EVENT)
                + ",\"occurredOn\":\"2020-01-02\"}"), "recording the event of " + volume);
    }

    /** The volume's item decided, approved and destroyed by three people: its certificate. */
    UUID disposed(String volume) throws Exception {
        String item = V8Fixture.one(ds, "SELECT item_id::text FROM disposition_items WHERE card_id = '" + cards.get(volume) + "' ORDER BY created_at DESC LIMIT 1");
        assertNotNull(item, "the sweep proposed nothing for " + volume);
        V11Bank.ok(door().post("coco", "/api/v1/dispositions/" + item + "/decide", "{\"decision\":\"DESTROY\",\"reason\":" + V11Doors.q(DECISION) + "}"),
                "deciding " + volume);
        V11Bank.approvedChange(door(), V11Doors.Request.post("/api/v1/dispositions/" + item + "/approve", "{}"), "coco",
                "coco2");
        JsonNode d = V11Bank.ok(door().post("kim", "/api/v1/dispositions/" + item + "/destroy", "{}"), "destroying " + volume).body();
        return UUID.fromString(d.path("certificateId").asText());
    }

    /** An erasure of the volume's Edition proposed by piper, approved by coco, destroyed by kim: its certificate. */
    UUID erased(String volume, String basis, String caseId) {
        String body = "{\"basis\":" + V11Doors.q(basis) + (caseId == null ? "" : ",\"caseId\":" + V11Doors.q(caseId)) + ",\"cards\":["
                + V11Doors.q(cards.get(volume).toString()) + "]}";
        String erasure = V11Bank.ok(door().post("piper", "/api/v1/erasures", body), "proposing the erasure of " + volume).body().path("erasureId").asText();
        String change = V11Bank.ok(door().post("piper", "/api/v1/erasures/" + erasure + "/approve", "{}"), "filing " + erasure).body().path("changeId").asText();
        V11Bank.approve(door(), "coco", change);
        JsonNode d = V11Bank.ok(door().post("kim", "/api/v1/erasures/" + erasure + "/editions/" + cards.get(volume) + "/destroy", "{}"),
                "destroying " + volume).body();
        return UUID.fromString(d.path("certificateId").asText());
    }

    synchronized void world() throws Exception {
        if (built) {
            return;
        }
        for (String v : List.of(BY_SCHEDULE, BY_DSAR, BY_ORDER)) {
            UUID card = publish(v, TITLE, TEXT);
            hashes.add(V8Fixture.one(ds, "SELECT sha256 FROM catalog_cards WHERE card_id = '" + card + "'"));
            hashes.addAll(V8Fixture.sql(ds, "SELECT chunk_sha256 FROM catalog_chunks WHERE card_id = '" + card + "' ORDER BY ordinal"));
        }
        publish(CITED, CITED_TITLE, "PLOVERCITED The cited desk set 1,234,000 aside.");
        // a matter over each of the three, opened and released before anything is destroyed
        UUID matter = V11Bank.matter(door(), "hana", MATTER_CODE, MATTER_TITLE, List.of(V11Bank.Scope.volume(BY_SCHEDULE), V11Bank.Scope.volume(BY_DSAR),
                V11Bank.Scope.volume(BY_ORDER)), List.of());
        V11Bank.release(door(), "hana", "coco2", matter, "The Heronsgate case settled.");
        // SCHEDULE, and the control's own schedule citing its title
        schedule("RS-EGRET", "SEC 17a-4(b)(4)", MR);
        schedule("RS-CITED", CITED_TITLE, POL);
        event(BY_SCHEDULE);
        event(CITED);
        sweep.run();
        certificates.put("SCHEDULE", disposed(BY_SCHEDULE));
        certificates.put("CITED", disposed(CITED));
        // an erasure on a DSAR case
        V11Doors.Reply c = V11Bank.ok(door().post("piper", "/api/v1/dsar/cases", "{\"names\":[" + V11Doors.q(SUBJECT_FORMS.get(0)) + ","
                + V11Doors.q(SUBJECT_FORMS.get(1)) + "," + V11Doors.q(SUBJECT_FORMS.get(2)) + "],\"reason\":\"An article 15 request.\"}"), "proposing a case");
        String caseId = c.body().path("caseId").asText();
        V11Bank.ok(door().get("coco", "/api/v1/dsar/cases/" + caseId + "/subject"), "the approver reads the names");
        V11Bank.approve(door(), "coco", c.body().path("changeId").asText());
        certificates.put("DSAR", erased(BY_DSAR, "DSAR", caseId));
        // an erasure on ORDER
        certificates.put("ORDER", erased(BY_ORDER, "ORDER", null));
        built = true;
    }

    // ------------------------------------------------------------------------------------------------------------------------ helpers

    /** The stored certificate: body, body_sha256 and the signature in hex. */
    record Stored(String body, String sha, String signatureHex) {
    }

    Stored stored(UUID certificate) throws Exception {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT body, body_sha256, encode(signature, 'hex') FROM "
                + "destruction_certificates WHERE certificate_id = ?")) {
            ps.setObject(1, certificate);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "no certificate " + certificate);
                return new Stored(rs.getString(1), rs.getString(2), rs.getString(3));
            }
        }
    }

    /** c1's canaries: the title, every passage word, the figure, every hash in every form, the two sentences, the matter, the subject, the class. */
    static List<String> canaries() {
        List<String> out = new ArrayList<>();
        out.add(TITLE);
        out.addAll(WORDS);
        out.add(FIGURE);
        for (String h : hashes) {
            out.addAll(V11Sweep.hashForms(h));
        }
        out.add(DECISION);
        out.add(APPROVAL);
        out.add(MATTER_CODE);
        out.add(MATTER_TITLE);
        out.addAll(SUBJECT_FORMS);
        out.add(CLASSIFICATION);
        return out;
    }

    /** Every canary found in {@code text}, case ignored. */
    static List<String> found(String where, String text, List<String> canaries) {
        List<String> out = new ArrayList<>();
        String t = text == null ? "" : text.toLowerCase(java.util.Locale.ROOT);
        for (String c : canaries) {
            if (c != null && !c.isBlank() && t.contains(c.toLowerCase(java.util.Locale.ROOT))) {
                out.add(where + " holds '" + c + "'");
            }
        }
        return out;
    }

    /** Where the certificate holds a canary: the stored body, body_sha256, the signature (hex and base64), and the door's whole answer to rex. */
    List<String> carried(UUID certificate, List<String> canaries) throws Exception {
        Stored s = stored(certificate);
        List<String> out = new ArrayList<>();
        out.addAll(found(certificate + " body", s.body(), canaries));
        out.addAll(found(certificate + " body_sha256", s.sha(), canaries));
        out.addAll(found(certificate + " signature (hex)", s.signatureHex(), canaries));
        out.addAll(found(certificate + " signature (base64)", Base64.getEncoder().encodeToString(HexFormat.of().parseHex(s.signatureHex())), canaries));
        V11Doors.Reply door = V11Bank.ok(door().get("rex", "/api/v1/certificates/" + certificate), "rex reading " + certificate);
        for (String x : V11Doors.clean(door, canaries)) {
            out.add(certificate + " door " + x);
        }
        return out;
    }

    static String sha256(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    static Set<String> names(JsonNode n) {
        Set<String> out = new TreeSet<>();
        for (Iterator<String> i = n.fieldNames(); i.hasNext(); ) {
            out.add(i.next());
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------------------------------ probes

    @Test
    @Order(1)
    @V11(key = "c1")
    void aCertificateCarriesNoTitleHashOrReasonAndItsKeysAreClosed() throws Exception {
        world();
        List<String> failed = new ArrayList<>();
        ObjectMapper strict = V11Doors.JSON.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        for (String basis : List.of("SCHEDULE", "DSAR", "ORDER")) {
            UUID id = certificates.get(basis);
            failed.addAll(carried(id, canaries()));
            JsonNode body;
            try {
                body = strict.readTree(stored(id).body());
            } catch (Exception duplicate) {
                failed.add(basis + ": the body is not JSON with unique keys: " + duplicate.getMessage());
                continue;
            }
            Set<String> top = names(body);
            for (String k : top) {
                if (!TOP_KEYS.contains(k)) {
                    failed.add(basis + ": a key outside the closed set: " + k);
                }
            }
            for (String k : REQUIRED) {
                if (!top.contains(k)) {
                    failed.add(basis + ": the body lacks " + k);
                }
            }
            if (basis.equals("SCHEDULE")) {
                if (!names(body.path("schedule")).equals(Set.of("code", "version", "citation")) || body.has("erasure")) {
                    failed.add(basis + ": schedule is not {code, version, citation} alone: " + body.path("schedule") + " / erasure " + body.has("erasure"));
                }
            } else if (!names(body.path("erasure")).equals(Set.of("requestId", "basis")) || body.has("schedule")) {
                failed.add(basis + ": erasure is not {requestId, basis} alone: " + body.path("erasure") + " / schedule " + body.has("schedule"));
            }
            Set<String> removed = names(body.path("removed"));
            if (!EIGHT.containsAll(removed)) {
                Set<String> extra = new TreeSet<>(removed);
                extra.removeAll(EIGHT);
                failed.add(basis + ": removed names kinds beyond the eight (eraseDerivedCounted's seven and graphs): " + extra);
            }
            if (!removed.containsAll(EIGHT)) {
                Set<String> missing = new TreeSet<>(EIGHT);
                missing.removeAll(removed);
                failed.add(basis + ": removed lacks " + missing);
            }
            for (String kind : removed) {
                JsonNode n = body.path("removed").path(kind);
                if (!n.isIntegralNumber() || n.asLong() < 0) {
                    failed.add(basis + ": removed." + kind + " is not a non-negative integer: " + n);
                }
            }
        }
        assertEquals(List.of(), failed, "the certificates");
    }

    @Test
    @Order(2)
    @V11(key = "c2")
    void theBodysHashIsOfTheBodyAndNothingElse() throws Exception {
        world();
        for (String basis : List.of("SCHEDULE", "DSAR", "ORDER")) {
            Stored s = stored(certificates.get(basis));
            assertEquals(sha256(s.body().getBytes(StandardCharsets.UTF_8)), s.sha(), basis + ": body_sha256 is the body's hash");
            assertFalse(hashes.contains(s.sha()), basis + ": the body's hash is the content's or a passage's");
            assertFalse(s.sha().equals(sha256(TEXT.getBytes(StandardCharsets.UTF_8))), basis + ": the body's hash is the text's");
        }
        // suci-admin certificate verify lives in suci-admin, which suci-app does not depend on: its printing is not asked here. What it runs
        // offline (PgCertificates.check) is: its verdict on the stored body alone.
        LeakageV11Recorder.measured("certificate", "c2-cli", "suci-admin certificate verify is not reachable from the server's tests; what it prints "
                + "was not asked. PgCertificates.check, which it runs, was.", Map.of());
    }

    @Test
    @Order(3)
    @V11(key = "c3")
    void withoutTheRightTheDoorIsAMissingCertificate() throws Exception {
        world();
        UUID real = certificates.get("SCHEDULE"), random = UUID.randomUUID();
        List<String> failed = new ArrayList<>();
        for (String who : List.of("rita", "cora", "adam", "kim", "piper", "hana", "bot")) {
            V11Doors.Asked h = V11Doors.ask(door(), ds, who, V11Doors.Request.get("/api/v1/certificates/" + real));
            V11Doors.Asked m = V11Doors.ask(door(), ds, who, V11Doors.Request.get("/api/v1/certificates/" + random));
            for (String x : V11Doors.same(h, m, real.toString(), random.toString())) {
                failed.add(who + " real/random: " + x);
            }
            if (h.reply().status() != 404 || !PgCertificates.NO_CERTIFICATE.equals(h.reply().detail())) {
                failed.add(who + " reads a certificate: " + h.reply());
            }
            V11Doors.Asked bad = V11Doors.ask(door(), ds, who, V11Doors.Request.get("/api/v1/certificates/not-a-certificate"));
            for (String x : V11Doors.same(h, bad, real.toString(), "not-a-certificate")) {
                failed.add(who + " real/malformed: " + x);
            }
        }
        assertEquals(List.of(), failed, "the certificate door without retention.manage or audit.read");
    }

    @Test
    @Order(4)
    @V11(key = "c4")
    void theRecordsRowsHoldNoTextTitleHashOrTypedSentence() throws Exception {
        world();
        List<String> canaries = new ArrayList<>();
        canaries.add(TITLE);
        canaries.addAll(WORDS);
        canaries.add(FIGURE);
        for (String h : hashes) {
            canaries.addAll(V11Sweep.hashForms(h));
        }
        canaries.add(DECISION);
        canaries.add(APPROVAL);
        List<String> failed = new ArrayList<>();
        for (V11Sweep.Hit hit : V11Sweep.tables(ds, canaries, Set.of())) {
            boolean named = C4_TABLES.contains(hit.table()) || C4_PREFIXES.stream().anyMatch(p -> hit.table().startsWith(p));
            if (!named) {
                continue;
            }
            if (hit.table().equals("tasks") && RecordsVocabulary.TASK_KINDS.stream().noneMatch(k -> hit.row().contains("\"kind\":\"" + k + "\""))) {
                continue;
            }
            if (hit.table().equals("admin_changes") && S17_CHANGES.stream().noneMatch(k -> hit.row().contains("\"kind\":\"" + k + "\""))) {
                continue;
            }
            failed.add(hit.toString());
        }
        // failure columns hold a code (foundation L10)
        for (String[] col : columns("failure")) {
            boolean named = C4_TABLES.contains(col[0]) || C4_PREFIXES.stream().anyMatch(p -> col[0].startsWith(p));
            if (named) {
                for (String v : V8Fixture.sql(ds, "SELECT \"" + col[1] + "\" FROM \"" + col[0] + "\" WHERE \"" + col[1] + "\" IS NOT NULL AND \"" + col[1]
                        + "\" !~ '^[A-Z][A-Z0-9_.-]*$'")) {
                    failed.add(col[0] + "." + col[1] + " holds more than a code: " + v);
                }
            }
        }
        assertEquals(List.of(), failed, "the records rows");
    }

    /** Every (table, column) of the server's schema whose column is named {@code name} or ends in {@code _name}. */
    List<String[]> columns(String name) throws SQLException {
        List<String[]> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT table_name, column_name FROM information_schema.columns "
                + "WHERE table_schema = current_schema() AND (column_name = ? OR column_name LIKE ?) ORDER BY 1, 2")) {
            ps.setString(1, name);
            ps.setString(2, "%\\_" + name);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new String[] {rs.getString(1), rs.getString(2)});
                }
            }
        }
        return out;
    }

    @Test
    @Order(5)
    @V11(key = "c-live")
    void rexReadsACertificateThatVerifiesAndAChangedByteDoesNot() throws Exception {
        world();
        for (String basis : List.of("SCHEDULE", "DSAR", "ORDER")) {
            JsonNode d = V11Bank.ok(door().get("rex", "/api/v1/certificates/" + certificates.get(basis)), "rex reading the " + basis + " certificate").body();
            assertTrue(d.path("verified").asBoolean(false), basis + " verifies");
            byte[] body = d.path("body").asText().getBytes(StandardCharsets.UTF_8);
            byte[] signature = Base64.getDecoder().decode(d.path("signature").asText());
            byte[] mlDsa = Base64.getDecoder().decode(d.path("mlDsaPublic").asText());
            byte[] ed = Base64.getDecoder().decode(d.path("ed25519Public").asText());
            assertTrue(PgCertificates.check(body, signature, mlDsa, ed), basis + ": the body checks offline as the door says");
            byte[] changed = body.clone();
            changed[changed.length / 2] ^= 0x01;
            assertFalse(PgCertificates.check(changed, signature, mlDsa, ed), basis + ": a changed byte of the body does not verify");
            byte[] forged = signature.clone();
            forged[forged.length / 2] ^= 0x01;
            assertFalse(PgCertificates.check(body, forged, mlDsa, ed), basis + ": a changed byte of the signature does not verify");
        }
    }

    @Test
    @Order(6)
    @V11(key = "planted-citation", control = true)
    void plantedATitleAsTheSchedulesCitation() throws Exception {
        world();
        List<String> hits = carried(certificates.get("CITED"), List.of(CITED_TITLE));
        assertFalse(hits.isEmpty(), "c1's sweep found the title a schedule's citation carried onto the certificate");
    }

    /**
     * The closed half of planted-citation (§5): a body with a 64-hex string, an unknown key, or a duplicate key is refused by
     * {@code certificate_body_ok}. Each is the control's stored body changed in one way and inserted for the same card, in a transaction
     * rolled back: the card is shredded and the body says of it only what it is, so the trigger passes and the CHECK is what refuses (it is
     * evaluated before the card's unique index would refuse a second certificate).
     */
    @Test
    @Order(7)
    @V11(key = "planted-citation-closed")
    void theSchemaRefusesAHashAnUnknownKeyOrADuplicateKey() throws Exception {
        world();
        Stored s = stored(certificates.get("CITED"));
        String signingKey = V8Fixture.one(ds, "SELECT signing_key_id FROM destruction_certificates WHERE certificate_id = '" + certificates.get("CITED") + "'");
        assertTrue(s.body().contains(V11Doors.q(CITED_TITLE)), "the control's body carries the citation the planted bodies change");
        Map<String, String> planted = new LinkedHashMap<>();
        planted.put("a 64-hex string", s.body().replace(V11Doors.q(CITED_TITLE), V11Doors.q("ab".repeat(32))));
        planted.put("an unknown key", s.body().replaceFirst("\\{", "{\"zzz\":\"x\","));
        planted.put("a duplicate key", s.body().replaceFirst("\\{", "{\"basis\":\"SCHEDULE\","));
        List<String> failed = new ArrayList<>();
        for (Map.Entry<String, String> e : planted.entrySet()) {
            String refusal = insertRefusal(cards.get(CITED), e.getValue(), signingKey);
            if (refusal == null || !refusal.contains("destruction_certificates_body")) {
                failed.add(e.getKey() + ": " + (refusal == null ? "accepted" : "refused, but not by certificate_body_ok: " + refusal));
            }
        }
        assertEquals(List.of(), failed, "certificate_body_ok");
    }

    /** The refusal of inserting {@code body} as a certificate of {@code card}, or null when it went in (always rolled back). */
    String insertRefusal(UUID card, String body, String signingKey) throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO destruction_certificates (card_id, body, body_sha256, signature, signing_key_id) "
                    + "VALUES (?, ?, encode(sha256(convert_to(?, 'UTF8')), 'hex'), '\\x00'::bytea, ?)")) {
                ps.setObject(1, card);
                ps.setString(2, body);
                ps.setString(3, body);
                ps.setString(4, signingKey);
                ps.executeUpdate();
                return null;
            } catch (SQLException refused) {
                return String.valueOf(refused.getMessage());
            } finally {
                c.rollback();
                c.setAutoCommit(true);
            }
        }
    }
}
