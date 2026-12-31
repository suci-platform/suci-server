// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.privacy;

import static com.ash.suci.records.privacy.PrivacyWorld.CLIENT;
import static com.ash.suci.records.privacy.PrivacyWorld.CREDIT;
import static com.ash.suci.records.privacy.PrivacyWorld.LIMITS;
import static com.ash.suci.records.privacy.PrivacyWorld.PROCEDURE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.Seats;
import com.ash.suci.records.certificates.Certificate;
import com.ash.suci.records.holds.MatterScope;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * DSAR cases, the DSAR search and erasures through their stores (S17 §6, owner decisions 5 and 6, rulings 4 and 5): a case shows every place
 * the subject is named, walls included, and the words only inside the officer's own scope; outside it the document's owner gets a task and
 * sees that one Edition's hits; a case is missing to anyone without dsar.manage; erasure is per Edition, refused by a hold, carried out by
 * three different people after the release, and takes the text, its vectors and everything derived with the key; and the subject's names
 * reach no log, audit line, change or task.
 */
class PrivacyTest {

    static final String JANE = "Jane Roe";
    static final String ACCOUNT = "4471-0098";
    static PrivacyWorld w;
    /** Every log line written while the class runs: message, parameters and every cause's message. */
    static final List<String> logged = Collections.synchronizedList(new ArrayList<>());
    static final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord r) {
            StringBuilder b = new StringBuilder(String.valueOf(r.getMessage()));
            if (r.getParameters() != null) {
                for (Object p : r.getParameters()) {
                    b.append(' ').append(p);
                }
            }
            for (Throwable t = r.getThrown(); t != null; t = t.getCause()) {
                b.append(' ').append(t.getMessage());
            }
            logged.add(b.toString());
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @BeforeAll
    static void build() throws SQLException {
        capture.setLevel(Level.ALL);
        Logger.getLogger("").addHandler(capture);
        w = PrivacyWorld.create();
    }

    @AfterAll
    static void drop() throws SQLException {
        Logger.getLogger("").removeHandler(capture);
        if (w != null) {
            w.close();
        }
    }

    /** A case for these names proposed by priya, opened by cora, and searched through the queue: its id. */
    static UUID searched(String... names) {
        DsarCases.Proposal p = w.cases.propose(List.of(names), "The subject asked for their data under GDPR article 15.", "priya");
        assertThrows(PgAdminChanges.Refusal.class, () -> w.changes.approve(p.changeId(), "priya", null, null), "never opened by its proposer");
        assertEquals(DsarState.PROPOSED, w.cases.read(p.caseId(), "priya").orElseThrow().state());
        assertTrue(w.cases.subject(p.caseId(), "priya").isEmpty(), "the proposer is not the one who reads it to approve it");
        assertTrue(w.cases.subject(p.caseId(), "ivy").isEmpty(), "nor is a reader");
        assertEquals(List.of(names), w.cases.subject(p.caseId(), "cora").orElseThrow().names(), "the approver reads what will be searched for");
        w.changes.approve(p.changeId(), "cora", null, null);
        assertTrue(w.cases.subject(p.caseId(), "cora").isEmpty(), "only while the case waits");
        assertEquals(DsarState.OPEN, w.cases.read(p.caseId(), "priya").orElseThrow().state());
        while (w.search.work("n1")) {
            // every queued search, this case's among them
        }
        assertEquals(DsarState.SEARCHED, w.cases.read(p.caseId(), "priya").orElseThrow().state());
        return p.caseId();
    }

    @Test
    void placesAcrossAWallAreShownWithoutWordsAndTheOwnerGetsTheTask() throws SQLException {
        assertTrue(w.reads("priya", PROCEDURE) && !w.reads("priya", LIMITS), "priya reads Credit, and the wall keeps her out of Market Risk");
        assertTrue(w.reads("olga", LIMITS), "olga is inside the wall");
        UUID limits = w.edition(LIMITS, 1), procedure = w.edition(PROCEDURE, 1), client = w.edition(CLIENT, 1), other = w.edition(CLIENT, 2);
        w.passage(limits, 0, "limits breached by jane roe on the rates desk");
        w.passage(procedure, 0, "the complaint of jane roe was escalated");
        w.mention(procedure, 0, "Ms Jane Roe");
        w.fact(client, 0, "account " + ACCOUNT);
        w.literal(client, JANE);
        w.passage(other, 0, "jane and roe are two words apart here");

        UUID id = searched(JANE, ACCOUNT);
        List<DsarHit> hits = w.cases.hits(id, "priya");
        Set<UUID> cards = hits.stream().filter(DsarHit::readable).map(DsarHit::cardId).collect(Collectors.toSet());
        assertEquals(Set.of(procedure, client), cards, "every place inside priya's scope; a phrase, not two loose words");
        Map<UUID, Set<HitKind>> kinds = hits.stream().filter(DsarHit::readable)
                .collect(Collectors.groupingBy(DsarHit::cardId, Collectors.mapping(DsarHit::kind, Collectors.toSet())));
        assertEquals(Set.of(HitKind.PASSAGE, HitKind.MENTION), kinds.get(procedure));
        assertEquals(Set.of(HitKind.FACT, HitKind.TRIPLE), kinds.get(client));
        for (DsarHit h : hits) {
            assertNotNull(h.volume(), "the place is shown: Call Number and Edition");
        }
        // behind the wall: the place (Call Number, Edition, kind) and nothing else, one row per Edition and kind
        List<DsarHit> outside = hits.stream().filter(h -> !h.readable()).toList();
        assertEquals(1, outside.size(), "the walled Edition is shown, once for its one kind");
        DsarHit place = outside.getFirst();
        assertEquals(LIMITS, place.volume());
        assertEquals(1, place.edition());
        assertEquals(HitKind.PASSAGE, place.kind());
        assertTrue(place.id() == null && place.cardId() == null && place.tier() == null && place.ordinal() == null && place.quad() == null,
                "no id, ordinal or term id: how often and where a phrase stands is content");
        assertEquals(HitReview.PENDING, place.review());
        UUID walledHit = UUID.fromString(w.one("SELECT hit_id FROM dsar_hits WHERE case_id = '" + id + "' AND card_id = '" + limits + "'"));
        assertEquals(PgDsarCases.NO_HIT, assertThrows(RecordsException.class, () -> w.cases.review(walledHit, HitReview.INCLUDED, "priya")).getMessage(),
                "the officer does not judge words she may not read");

        // the owner task: one, to olga, for the walled Edition only
        assertEquals(List.of("olga"), w.strings("SELECT assignee_principal FROM tasks WHERE kind = 'dsar.review' AND subject_id = '" + id + "'"));
        UUID task = UUID.fromString(w.one("SELECT task_id FROM tasks WHERE kind = 'dsar.review' AND subject_id = '" + id + "'"));
        assertEquals(limits, UUID.fromString(w.one("SELECT card_id FROM tasks WHERE task_id = '" + task + "'")));
        ReviewTask seen = w.cases.task(task, "olga").orElseThrow();
        assertEquals(List.of(JANE, ACCOUNT), seen.identifiers(), "the reviewer judges by the subject's identifiers");
        assertTrue(seen.hits().stream().allMatch(h -> h.cardId().equals(limits)), "and sees that one Edition's hits, nothing of the others");
        assertEquals(1, seen.hits().size());
        assertEquals(walledHit, seen.hits().getFirst().id(), "the reviewer works from the references");
        assertEquals(1, w.count("SELECT count(*) FROM audit_log WHERE target = '" + id + "' AND principal_id = 'olga' AND detail ->> 'kind' = 'subject.read'"),
                "opening the identifiers is an audited read");
        for (String nobody : List.of("ivy", "cruz", "priya", "ada")) {
            assertTrue(w.cases.task(task, nobody).isEmpty(), nobody + " is not the reviewer");
        }
        assertThrows(RecordsException.class, () -> w.cases.review(hits.stream().filter(h -> procedure.equals(h.cardId())).findFirst().orElseThrow().id(),
                HitReview.INCLUDED, "olga"), "the owner reviews her own document's hits only");
        w.cases.review(walledHit, HitReview.INCLUDED, "olga");
        assertEquals("DONE", w.one("SELECT state FROM tasks WHERE task_id = '" + task + "'"), "the task is done once its Edition's hits are reviewed");
        assertEquals(RecordsException.Kind.MISSING, assertThrows(RecordsException.class, () -> w.cases.review(walledHit, HitReview.EXCLUDED, "olga")).kind(),
                "the task is done, so she is no longer its reviewer");
        for (DsarHit h : hits) {
            if (h.readable()) {
                w.cases.review(h.id(), HitReview.INCLUDED, "priya");
            }
        }
        assertTrue(w.cases.hits(id, "priya").stream().allMatch(h -> h.review() == HitReview.INCLUDED));
        DsarHit done = hits.stream().filter(DsarHit::readable).findFirst().orElseThrow();
        assertEquals(RecordsException.Kind.REFUSED, assertThrows(RecordsException.class, () -> w.cases.review(done.id(), HitReview.EXCLUDED, "priya")).kind(),
                "reviewed once");
        assertEquals(0, w.count("SELECT count(*) FROM tasks WHERE kind = 'dsar.review' AND subject_id = '" + id + "' AND state = 'OPEN'"));
    }

    @Test
    void aHiddenCaseIsAMissingCase() throws SQLException {
        UUID card = w.edition(w.volume(CREDIT, "Hidden Case File"), 1);
        w.passage(card, 0, "a letter from john doe");
        UUID id = searched("John Doe");
        UUID missing = UUID.randomUUID();
        assertTrue(w.cases.read(id, "ivy").isEmpty(), "a reader sees no case");
        assertTrue(w.cases.read(id, "cora").isEmpty(), "nor does the compliance officer who opened it: dsar.manage reads cases");
        assertTrue(w.cases.read(missing, "priya").isEmpty());
        assertTrue(w.cases.cases("ivy").isEmpty());
        String none = assertThrows(RecordsException.class, () -> w.cases.hits(missing, "priya")).getMessage();
        assertEquals(PgDsarCases.NO_CASE, none);
        for (String who : List.of("ivy", "cora", "priyabot")) {
            RecordsException e = assertThrows(RecordsException.class, () -> w.cases.hits(id, who));
            assertEquals(RecordsException.Kind.MISSING, e.kind(), who);
            assertEquals(none, e.getMessage(), "word for word as a missing case: " + who);
            assertEquals(none, assertThrows(RecordsException.class, () -> w.cases.close(id, who)).getMessage(), who);
        }
        assertEquals(PgDsarCases.NO_CASE, assertThrows(RecordsException.class, () -> w.cases.propose(List.of("Someone"), null, "ivy")).getMessage());
        assertEquals(PgDsarCases.NO_CASE, assertThrows(RecordsException.class, () -> w.cases.propose(List.of("Someone"), null, "priyabot")).getMessage(),
                "an agent gets no DSAR");
        w.cases.close(id, "priya");
        assertEquals(DsarState.CLOSED, w.cases.read(id, "priya").orElseThrow().state());
    }

    @Test
    void noSubjectIdentifierReachesALogAnAuditLineAChangeOrATask() throws SQLException {
        String name = "Zelda Quorn";
        UUID card = w.edition(w.volume(CREDIT, "Quiet File"), 1);
        w.passage(card, 0, "zelda quorn opened an account");
        UUID walled = w.edition(w.volume(PrivacyWorld.MARKET, "Quiet Limits"), 1);
        w.passage(walled, 0, "zelda quorn is named behind the wall");
        UUID id = searched(name, "QX-55120");
        assertEquals(2, w.cases.hits(id, "priya").size());
        UUID erasure = w.erasures.propose(ErasureBasis.DSAR, id, List.of(card), "priya");
        w.changes.approve(w.erasures.proposeApproval(erasure, "priya"), "cole", null, null);
        w.erasures.destroy(erasure, card, "kim");

        for (String needle : List.of("zelda", "quorn", "55120")) {
            assertEquals(0, w.count("SELECT count(*) FROM audit_log WHERE coalesce(target, '') ILIKE '%" + needle + "%' OR coalesce(detail::text, '') ILIKE '%" + needle
                    + "%'"), "audit: " + needle);
            assertEquals(0, w.count("SELECT count(*) FROM admin_changes WHERE payload::text ILIKE '%" + needle + "%' OR reason ILIKE '%" + needle
                    + "%' OR coalesce(summary, '') ILIKE '%" + needle + "%' OR coalesce(diff::text, '') ILIKE '%" + needle + "%'"), "changes: " + needle);
            assertEquals(0, w.count("SELECT count(*) FROM tasks WHERE coalesce(detail::text, '') ILIKE '%" + needle + "%'"), "tasks: " + needle);
            assertEquals(0, w.count("SELECT count(*) FROM work_queue WHERE payload::text ILIKE '%" + needle + "%' OR coalesce(error, '') ILIKE '%" + needle + "%'"));
            assertEquals(0, w.count("SELECT count(*) FROM dsar_cases WHERE encode(subject_enc, 'escape') ILIKE '%" + needle + "%'"), "sealed: " + needle);
            assertEquals(0, w.count("SELECT count(*) FROM erasure_requests r JOIN erasure_request_cards rc USING (request_id) "
                    + "WHERE coalesce(rc.failure, '') ILIKE '%" + needle + "%'"));
            synchronized (logged) {
                assertTrue(logged.stream().noneMatch(l -> l.toLowerCase().contains(needle)), "logs: " + needle);
            }
        }
    }

    @Test
    void anErasureIsBlockedByAHoldAndCarriedOutByThreePeopleAfterTheRelease() throws SQLException {
        CallNumber volume = w.volume(CREDIT, "Held Client File");
        UUID card = w.edition(volume, 1);
        UUID request = w.erasures.propose(ErasureBasis.ORDER, null, List.of(card), "priya");
        assertEquals(PgErasures.NO_REQUEST, assertThrows(RecordsException.class,
                () -> w.erasures.proposeApproval(request, "ivy")).getMessage(), "a reader hears of no erasure");
        UUID approval = w.erasures.proposeApproval(request, "priya");
        assertEquals(ErasureChanges.REASON, w.one("SELECT reason FROM admin_changes WHERE change_id = '" + approval + "'"), "a fixed sentence");
        assertThrows(PgAdminChanges.Refusal.class, () -> w.changes.approve(approval, "priya", null, null), "the proposer never approves");
        w.changes.approve(approval, "cole", null, null);
        assertEquals(ErasureState.APPROVED, w.erasures.read(request, "priya").orElseThrow().state());

        UUID matter = w.matters.open("M-ROE", "Roe v Bank", List.of(new MatterScope.Volume(volume)), List.of(), "cora");
        RecordsException held = assertThrows(RecordsException.class, () -> w.erasures.destroy(request, card, "kim"));
        assertEquals(RecordsVocabulary.REFUSED_HOLD, held.getMessage(), "kim holds no hold.manage: the sentence, without the matter's code");
        assertEquals("ACTIVE", w.keys.state(keyOf(card)).orElseThrow(), "the hold is judged in the destroying transaction");
        assertEquals("FAILED", w.one("SELECT state FROM erasure_request_cards WHERE request_id = '" + request + "'"));
        assertEquals("held", w.one("SELECT failure FROM erasure_request_cards WHERE request_id = '" + request + "'"));

        RecordsException refused = assertThrows(RecordsException.class,
                () -> w.erasures.propose(ErasureBasis.ORDER, null, List.of(card), "priya"), "a held Edition refuses a new request at once");
        assertEquals(RecordsVocabulary.REFUSED_HOLD, refused.getMessage());
        assertEquals(1, w.count("SELECT count(*) FROM erasure_requests r JOIN erasure_request_cards rc USING (request_id) WHERE rc.card_id = '" + card
                + "' AND r.state = 'REFUSED_HOLD'"), "recorded REFUSED_HOLD");

        w.changes.approve(w.matters.proposeRelease(matter, "The case settled.", "cora"), "cole", null, null);
        assertEquals(Seats.THREE_PEOPLE, assertThrows(RecordsException.class, () -> w.erasures.destroy(request, card, "cole")).getMessage(),
                "the approver never destroys");
        assertEquals(PgErasures.NO_REQUEST, assertThrows(RecordsException.class, () -> w.erasures.destroy(request, card, "priya")).getMessage(),
                "the proposer holds no keys");
        assertEquals("ACTIVE", w.keys.state(keyOf(card)).orElseThrow());

        UUID certificate = w.erasures.destroy(request, card, "kim");
        assertEquals("DESTROYED", w.keys.state(keyOf(card)).orElseThrow());
        assertEquals(ErasureState.DONE, w.erasures.read(request, "priya").orElseThrow().state());
        Certificate c = w.certificates.read(certificate, "cora").orElseThrow();
        assertEquals("ERASURE", c.basis());
        assertEquals(request.toString(), c.detail().get("requestId"));
        assertEquals("ORDER", c.detail().get("basis"));
        assertEquals(List.of("priya", "cole", "kim"), List.of(c.decidedBy(), c.approvedBy(), c.destroyedBy()), "three different people");
        assertThrows(RecordsException.class, () -> w.erasures.destroy(request, card, "kim"), "destroyed once");
    }

    @Test
    void anErasureTakesTheTextItsVectorsAndEverythingDerived() throws SQLException {
        CallNumber volume = w.volume(CREDIT, "Erased Client File");
        UUID card = w.edition(volume, 1);
        w.passage(card, 0, "mary major asked about her loan");
        w.passage(card, 1, "mary major signed");
        w.exec("INSERT INTO chunk_vectors (chunk_id, model_id, embedding) SELECT chunk_id, 'multilingual-e5-small', ('[' || array_to_string(array_fill(0.01::float8, "
                + "ARRAY[384]), ',') || ']')::halfvec FROM catalog_chunks WHERE card_id = '" + card + "'");
        List<String> chunks = w.strings("SELECT chunk_id FROM catalog_chunks WHERE card_id = '" + card + "'");
        String inChunks = "chunk_id IN (" + String.join(",", chunks) + ")";
        assertEquals(2, w.count("SELECT count(*) FROM chunk_vectors WHERE " + inChunks), "each passage has its vector");
        w.mention(card, 0, "Mary Major");
        w.fact(card, 0, "loan 7");
        UUID id = searched("Mary Major");
        assertTrue(w.count("SELECT count(*) FROM dsar_hits WHERE card_id = '" + card + "'") >= 3, "the case found her");
        w.exec("INSERT INTO tasks (kind, node_id, card_id, subject_id, by_permission) SELECT 'dsar.review', volume_node_id, card_id, '" + id
                + "', 'content.curate' FROM catalog_cards WHERE card_id = '" + card + "'");

        UUID request = w.erasures.propose(ErasureBasis.DSAR, id, List.of(card), "priya");
        w.changes.approve(w.erasures.proposeApproval(request, "priya"), "cora", null, null);
        UUID certificate = w.erasures.destroy(request, card, "kim");

        for (String table : List.of("catalog_chunks", "extractions", "facts", "dsar_hits")) {
            assertEquals(0, w.count("SELECT count(*) FROM " + table + " WHERE card_id = '" + card + "'"), table + " goes with the key");
        }
        assertEquals(0, w.count("SELECT count(*) FROM chunk_vectors WHERE " + inChunks), "the vectors go with their passages");
        assertEquals("DISMISSED", w.one("SELECT state FROM tasks WHERE card_id = '" + card + "'"), "its review task is emptied and dismissed");
        assertEquals("SHREDDED", w.one("SELECT closed_why FROM tasks WHERE card_id = '" + card + "'"));
        Certificate c = w.certificates.read(certificate, "cora").orElseThrow();
        assertEquals(2L, c.removed().get("chunks"), "the certificate counts what went, by kind");
        assertEquals(1L, c.removed().get("extractions"));
        assertEquals(1L, c.removed().get("facts"));
        assertEquals("DSAR", c.detail().get("basis"));
        assertEquals(1, w.count("SELECT count(*) FROM edition_events WHERE card_id = '" + card + "' AND kind = 'SHREDDED'"));
    }

    @Test
    void theNewestEditionOfALiveVolumeIsErasedAfterTheOlderOnes() throws SQLException {
        CallNumber volume = w.volume(CREDIT, "Two Editions File");
        UUID first = w.edition(volume, 1), second = w.edition(volume, 2);
        UUID request = w.erasures.propose(ErasureBasis.ORDER, null, List.of(first, second), "priya");
        w.changes.approve(w.erasures.proposeApproval(request, "priya"), "cole", null, null);
        assertEquals(PgErasures.NEWEST, assertThrows(RecordsException.class, () -> w.erasures.destroy(request, second, "kim")).getMessage(),
                "readers would fall back to the first");
        w.erasures.destroy(request, first, "kim");
        assertEquals(ErasureState.APPROVED, w.erasures.read(request, "priya").orElseThrow().state(), "one Edition still waits");
        w.erasures.destroy(request, second, "kim");
        assertEquals(ErasureState.DONE, w.erasures.read(request, "priya").orElseThrow().state());
        assertTrue(w.erasures.read(request, "ivy").isEmpty(), "a reader sees no erasure");
        assertFalse(w.erasures.editions(request, "priya").isEmpty());
    }

    @Test
    void theApproverReadsTheNamesBeforeOpeningACase() {
        DsarCases.Proposal p = w.cases.propose(List.of("Unread Person"), null, "priya");
        PgAdminChanges.Refusal blind = assertThrows(PgAdminChanges.Refusal.class, () -> w.changes.approve(p.changeId(), "cole", null, null));
        assertEquals(409, blind.status(), "an approval without the audited read is refused");
        assertEquals(DsarState.PROPOSED, w.cases.read(p.caseId(), "priya").orElseThrow().state(), "and the case is not opened");
    }

    @Test
    void aMalformedRequestFromAStrangerIsAMissingThing() throws SQLException {
        assertEquals(PgDsarCases.NO_CASE, assertThrows(RecordsException.class, () -> w.cases.propose(null, null, "ivy")).getMessage());
        assertEquals(PgDsarCases.NO_CASE, assertThrows(RecordsException.class, () -> w.cases.propose(List.of("x"), null, "ivy")).getMessage(),
                "the right before the names");
        UUID card = w.edition(w.volume(CREDIT, "Stranger File"), 1);
        w.passage(card, 0, "a note about ruth roe");
        UUID id = searched("Ruth Roe");
        UUID hit = UUID.fromString(w.one("SELECT hit_id FROM dsar_hits WHERE case_id = '" + id + "' LIMIT 1"));
        assertEquals(PgDsarCases.NO_HIT, assertThrows(RecordsException.class, () -> w.cases.review(hit, null, "ivy")).getMessage());
        assertEquals(PgErasures.NO_REQUEST, assertThrows(RecordsException.class, () -> w.erasures.propose(null, null, null, "ivy")).getMessage());
        assertEquals(PgErasures.NO_REQUEST, assertThrows(RecordsException.class, () -> w.erasures.propose(ErasureBasis.ORDER, null, List.of(), "ivy")).getMessage());
        assertEquals(RecordsException.Kind.INVALID, assertThrows(RecordsException.class, () -> w.erasures.propose(null, null, List.of(card), "priya")).kind(),
                "the officer hears what is wrong");
        w.cases.close(id, "priya");
        assertTrue(w.cases.hits(id, "priya").isEmpty(), "a closed case shows its state only");
    }

    @Test
    void theSearchDoesNotRunWhilePostgresMayLogItsParameters() throws SQLException {
        DsarCases.Proposal p = w.cases.propose(List.of("Logged Person"), null, "priya");
        w.cases.subject(p.caseId(), "cora");
        w.changes.approve(p.changeId(), "cora", null, null);
        w.databaseSetting("log_parameter_max_length", "-1");
        w.databaseSetting("log_min_duration_statement", "0");
        try {
            RecordsException e = assertThrows(RecordsException.class, () -> w.search.search(p.caseId()));
            assertEquals(PgDsarSearch.LOGGED, e.getMessage());
            assertEquals(DsarState.OPEN, w.cases.read(p.caseId(), "priya").orElseThrow().state(), "the case waits");
        } finally {
            w.databaseSetting("log_min_duration_statement", "-1");
            w.databaseSetting("log_parameter_max_length", "0");
        }
        synchronized (logged) {
            assertTrue(logged.stream().noneMatch(l -> l.toLowerCase().contains("logged person")));
        }
    }

    static String keyOf(UUID card) throws SQLException {
        return w.one("SELECT key_id FROM catalog_cards WHERE card_id = '" + card + "'");
    }
}
