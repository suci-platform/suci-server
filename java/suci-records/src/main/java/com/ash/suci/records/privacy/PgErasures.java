// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.privacy;

import static com.ash.suci.records.store.RecordsStore.exec;
import static com.ash.suci.records.store.RecordsStore.exists;
import static com.ash.suci.records.store.RecordsStore.holds;
import static com.ash.suci.records.store.RecordsStore.rows;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.RecordsException.Kind;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.Seats;
import com.ash.suci.records.certificates.Certificate;
import com.ash.suci.records.certificates.CertificateBody;
import com.ash.suci.records.certificates.Certificates;
import com.ash.suci.records.holds.PgHolds;
import com.ash.suci.records.store.Payload;
import com.ash.suci.records.store.RecordsStore;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Erasure per Edition in PostgreSQL (S17 §6, owner decision 6, ruling 5): no per-subject keys; three different people; a hold refuses it.
 *
 * <ol>
 * <li>{@link #propose}: a holder of erasure.propose (a person) names 1 to {@value #MOST} Editions not yet shredded, on a basis (DSAR, with its
 * case; RETENTION; ORDER). If any is held, the request is recorded REFUSED_HOLD at once and the call is refused with the hold sentence of §3
 * (the matter's code only for a holder of hold.manage).</li>
 * <li>{@link #proposeApproval}: the {@code erasure.approve} change; a compliance officer who is not the proposer approves it
 * ({@link ErasureChanges}).</li>
 * <li>{@link #destroy}: a holder of keys.manage at the Volume who is neither carries out one Edition with the existing key.shred
 * ({@code PgEditionKeys}, authorised by the approved request covering every Edition under the key). In one transaction: the key row locked,
 * the hold judged (card_held), the key destroyed, every derived copy cleared (passages and their vectors, extractions, facts, graphs, Tier 3
 * calls, Librarian answers, diffs, ripple and S17 rows: the shred path of S10 to S17), the certificate issued and the Edition marked
 * DESTROYED; the request is DONE with its last Edition. A hold leaves the Edition FAILED (code {@code held}) and the key whole, and the same
 * approved request destroys it once the matter is released. Any other failure leaves the key whole too, and it is tried again.</li>
 * </ol>
 * The newest Edition of a live Volume is erased only after the older readable ones ({@link #NEWEST}): readers would otherwise fall back to an
 * older Edition by the publication rule. Erasing part of a document is a successor Edition without the personal data, published by its curator,
 * then the older Editions erased. A caller without the right hears the 404 of a missing erasure ({@link #NO_REQUEST}), before anything it
 * sent is judged. A request and its approval take no reason (S17 review, privacy ruling 1): the basis and the case say why, and a free
 * sentence could name the subject. Keeps only final configuration.
 */
public final class PgErasures implements Erasures {

    public static final String NO_REQUEST = "There is no such erasure.";
    public static final String NO_EDITION = "There is no such Edition.";
    public static final String NEWEST = "Erase the older readable Editions of this Volume first: readers would otherwise fall back to them.";
    public static final String NO_KEY = "This Edition has no key, so it cannot be erased by key.shred.";
    public static final String SHARED_KEY = "An Edition named shares its key with an Edition not named: name every Edition under the key.";
    public static final String NOT_APPROVED = "Only an Edition of an approved erasure is destroyed, once.";
    public static final String FAILED_WHOLE = "The erasure failed and left the key whole; try again.";
    /** The most Editions one request names. */
    public static final int MOST = 100;

    private final RecordsStore store;
    private final PgAdminChanges changes;
    private final PgEditionKeys keys;
    private final Certificates certificates;
    private final PgHolds holdsReader = new PgHolds();

    public PgErasures(RecordsStore store, PgAdminChanges changes, PgEditionKeys keys, Certificates certificates) {
        this.store = store;
        this.changes = changes;
        this.keys = keys;
        this.certificates = certificates;
    }

    @Override
    public UUID propose(ErasureBasis basis, UUID caseId, List<UUID> cards, String actor) {
        UUID id = UUID.randomUUID();
        record Proposed(UUID id, String refusal) {
        }
        Proposed p = store.act(RecordsVocabulary.AUDIT_ERASURE, id.toString(), actor, c -> {
            // the right first, then the values: a caller without it hears the missing erasure, whatever it sent (S17 review B3p)
            if (!holds(c, actor, RecordsVocabulary.ERASURE_PROPOSE, "")) {
                throw new RecordsException(Kind.MISSING, NO_REQUEST);
            }
            if (basis == null) {
                throw new RecordsException(Kind.INVALID, "An erasure's basis is DSAR, RETENTION or ORDER.");
            }
            if (cards == null || cards.isEmpty() || cards.size() > MOST || cards.stream().anyMatch(java.util.Objects::isNull)) {
                throw new RecordsException(Kind.INVALID, "An erasure names 1 to " + MOST + " Editions.");
            }
            if ((basis == ErasureBasis.DSAR) != (caseId != null)) {
                throw new RecordsException(Kind.INVALID, "An erasure names its DSAR case exactly when its basis is DSAR.");
            }
            List<UUID> named = List.copyOf(new LinkedHashSet<>(cards));
            // naming a case reads that it exists, which is the case manager's to know (L4p)
            if (caseId != null && (!holds(c, actor, RecordsVocabulary.DSAR_MANAGE, "")
                    || !exists(c, "SELECT 1 FROM dsar_cases WHERE case_id = ? AND state <> 'PROPOSED'", caseId))) {
                throw new RecordsException(Kind.MISSING, PgDsarCases.NO_CASE);
            }
            for (UUID card : named) {
                if (!exists(c, "SELECT 1 FROM catalog_cards cc WHERE cc.card_id = ? AND NOT EXISTS (SELECT 1 FROM edition_events e WHERE e.card_id = cc.card_id "
                        + "AND e.kind = 'SHREDDED')", card)) {
                    throw new RecordsException(Kind.MISSING, NO_EDITION);
                }
            }
            // an erasure is a key.shred: an Edition with no key cannot be erased, and a key shared with an Edition not named would take that one too (L3p)
            for (UUID card : named) {
                if (RecordsStore.one(c, "SELECT key_id FROM catalog_cards WHERE card_id = ?", card) == null) {
                    throw new RecordsException(Kind.REFUSED, NO_KEY);
                }
            }
            if (exists(c, "SELECT 1 FROM catalog_cards o WHERE o.key_id IN (SELECT cc.key_id FROM catalog_cards cc WHERE cc.card_id = ANY (?)) "
                    + "AND o.card_id <> ALL (?)", c.createArrayOf("uuid", named.toArray()), c.createArrayOf("uuid", named.toArray()))) {
                throw new RecordsException(Kind.REFUSED, SHARED_KEY);
            }
            exec(c, "INSERT INTO erasure_requests (request_id, basis, case_id, proposed_by) VALUES (?, ?, ?, ?)", id, basis.name(), caseId, actor);
            for (UUID card : named) {
                exec(c, "INSERT INTO erasure_request_cards (request_id, card_id) VALUES (?, ?)", id, card);
            }
            // a held Edition refuses the whole request at once, judged from the open matters themselves (card_held)
            UUID held = null;
            for (UUID card : named) {
                if (holdsReader.held(c, card)) {
                    held = card;
                    break;
                }
            }
            if (held != null) {
                exec(c, "UPDATE erasure_requests SET state = 'REFUSED_HOLD' WHERE request_id = ?", id);
                store.audit(c, actor, RecordsVocabulary.AUDIT_ERASURE, id.toString(), "DENIED", "held");
                return new Proposed(id, holdsReader.refusal(c, held, actor));
            }
            store.audit(c, actor, RecordsVocabulary.AUDIT_ERASURE, id.toString(), "ALLOWED", "propose");
            return new Proposed(id, null);
        });
        if (p.refusal() != null) {
            throw new RecordsException(Kind.REFUSED, p.refusal());
        }
        return p.id();
    }

    @Override
    public UUID proposeApproval(UUID request, String actor) {
        return store.act("change.propose", String.valueOf(request), actor, c -> {
            record Req(String state, String proposedBy) {
            }
            List<Req> found = request == null || !holds(c, actor, RecordsVocabulary.ERASURE_PROPOSE, "") ? List.of()
                    : rows(c, "SELECT state, proposed_by FROM erasure_requests WHERE request_id = ? FOR UPDATE", rs -> new Req(rs.getString(1), rs.getString(2)), request);
            if (found.isEmpty()) {
                throw new RecordsException(Kind.MISSING, NO_REQUEST);
            }
            String state = found.getFirst().state();
            // the request's first seat files its approval (L2p): a second proposer would make the approver the only other person
            if (!actor.equals(found.getFirst().proposedBy())) {
                throw new RecordsException(Kind.REFUSED, "Only the person who proposed this erasure files it for approval.");
            }
            if (!"PROPOSED".equals(state)) {
                throw new RecordsException(Kind.REFUSED, "REFUSED_HOLD".equals(state) ? RecordsVocabulary.REFUSED_HOLD : "This erasure is no longer waiting for approval.");
            }
            String held = RecordsStore.one(c, "SELECT rc.card_id::text FROM erasure_request_cards rc WHERE rc.request_id = ? AND card_held(rc.card_id) LIMIT 1", request);
            if (held != null) {
                throw new RecordsException(Kind.REFUSED, holdsReader.refusal(c, UUID.fromString(held), actor));
            }
            if (exists(c, "SELECT 1 FROM admin_changes WHERE kind = ? AND state = 'PROPOSED' AND payload ->> 'request' = ?", RecordsVocabulary.CHANGE_ERASURE_APPROVE,
                    request.toString())) {
                throw new RecordsException(Kind.REFUSED, "An approval of this erasure is already waiting for a second person.");
            }
            try {
                return changes.propose(c, RecordsVocabulary.CHANGE_ERASURE_APPROVE, Payload.of("request", request.toString()), ErasureChanges.REASON, actor);
            } catch (PgAdminChanges.Refusal e) {
                throw new RecordsException(e.status() == 404 || e.status() == 403 ? Kind.MISSING : e.status() == 400 ? Kind.INVALID : Kind.REFUSED,
                        e.status() == 404 || e.status() == 403 ? NO_REQUEST : PgDsarCases.sentence(e.getMessage()));
            }
        });
    }

    @Override
    public UUID destroy(UUID request, UUID card, String actor) {
        Target t;
        try {
            t = store.read(c -> {
                Target x = target(c, request, card);
                if (x == null || !holds(c, actor, RecordsVocabulary.KEYS_MANAGE, x.path())) {
                    throw new RecordsException(Kind.MISSING, NO_REQUEST);
                }
                if (!"APPROVED".equals(x.requestState()) || !("PENDING".equals(x.cardState()) || "FAILED".equals(x.cardState()))) {
                    throw new RecordsException(Kind.REFUSED, NOT_APPROVED);
                }
                new Seats(x.proposedBy(), x.approvedBy(), actor).check((a, b) -> samePerson(c, a, b));
                if (x.keyId() == null) {
                    throw new RecordsException(Kind.REFUSED, NO_KEY);
                }
                if (newestOfLive(c, card)) {
                    throw new RecordsException(Kind.REFUSED, NEWEST);
                }
                return x;
            });
        } catch (RecordsException e) {
            store.alone(actor, RecordsVocabulary.AUDIT_ERASURE, String.valueOf(request), e.kind() == Kind.FAILED ? "FAILED" : "DENIED");
            throw e;
        }
        List<UUID> issued = new ArrayList<>();
        try {
            keys.destroy(t.keyId(), actor, t.changeId(), (c, shred) -> {
                issued.clear();
                Instant at = RecordsStore.now(c);
                // every Edition under the key is one of this request's (PgEditionKeys refused the shred otherwise); each gets its certificate
                for (UUID gone : shred.cards()) {
                    // judged again under the key's lock, for every Edition the key takes (L1p): an Edition published since the check stays behind
                    if (newestOfLive(c, gone, shred.cards())) {
                        throw new RecordsException(Kind.REFUSED, NEWEST);
                    }
                    Target g = target(c, request, gone);
                    if (g == null || !exists(c, "SELECT 1 FROM erasure_request_cards WHERE request_id = ? AND card_id = ? AND state IN ('PENDING','FAILED') FOR UPDATE",
                            request, gone)) {
                        throw new SQLException("suci: the Edition is no longer waiting to be erased", "55000");
                    }
                    UUID certificate = UUID.randomUUID();
                    certificates.issue(c, new Certificate(certificate, gone, g.callNumber(), g.edition(), shred.keyId(), shred.wipedAt(), "ERASURE",
                            CertificateBody.erasure(request.toString(), g.basis()), g.proposedBy(), g.approvedBy(), actor, shred.removed(), at));
                    exec(c, "UPDATE erasure_request_cards SET state = 'DESTROYED', destroyed_by = ?, destroyed_at = now(), certificate_id = ?, failure = NULL "
                            + "WHERE request_id = ? AND card_id = ?", actor, certificate, request, gone);
                    store.audit(c, actor, RecordsVocabulary.AUDIT_CERTIFICATE, certificate.toString(), "ALLOWED", null);
                    if (gone.equals(card)) {
                        issued.addFirst(certificate);
                    } else {
                        issued.add(certificate);
                    }
                }
                exec(c, "UPDATE erasure_requests SET state = 'DONE', done_at = now() WHERE request_id = ? AND state = 'APPROVED' "
                        + "AND NOT EXISTS (SELECT 1 FROM erasure_request_cards WHERE request_id = ? AND state <> 'DESTROYED')", request, request);
                store.audit(c, actor, RecordsVocabulary.AUDIT_ERASURE, request.toString(), "ALLOWED", "destroy");
            });
            return issued.getFirst();
        } catch (KeyException e) {
            if (PgEditionKeys.LEGAL_HOLD.equals(e.getMessage())) {
                String sentence = afterward(request, card, actor, "held", "DENIED", c -> holdsReader.refusal(c, card, actor));
                throw new RecordsException(Kind.REFUSED, sentence == null ? RecordsVocabulary.REFUSED_HOLD : sentence, e);
            }
            if (PgEditionKeys.THREE_PEOPLE.equals(e.getMessage())) {
                afterward(request, card, actor, null, "DENIED", c -> null);
                throw new RecordsException(Kind.REFUSED, Seats.THREE_PEOPLE, e);
            }
            if (String.valueOf(e.getMessage()).contains("already destroyed")) {
                afterward(request, card, actor, "key.gone", "FAILED", c -> null);
                throw new RecordsException(Kind.REFUSED, "The Edition's key was already destroyed by another change.", e);
            }
            String refused = RecordsStore.refusal(e);
            boolean rule = !refused.equals("The records store failed.");
            afterward(request, card, actor, rule ? "refused" : "shred.failed", rule ? "DENIED" : "FAILED", c -> null);
            throw new RecordsException(rule ? Kind.REFUSED : Kind.FAILED, rule ? refused : busyOr(e), e);
        } catch (RecordsException e) {
            if (e.kind() != Kind.REFUSED) {
                afterward(request, card, actor, "shred.failed", "FAILED", c -> null);
                throw new RecordsException(Kind.FAILED, FAILED_WHOLE, e);
            }
            afterward(request, card, actor, null, "DENIED", c -> null);
            throw e;
        } catch (RuntimeException e) {
            afterward(request, card, actor, "shred.failed", "FAILED", c -> null);
            throw new RecordsException(Kind.FAILED, FAILED_WHOLE, e);
        }
    }

    @Override
    public Optional<ErasureRequest> read(UUID request, String actor) {
        if (request == null) {
            return Optional.empty();
        }
        return store.read(c -> {
            if (!mayRead(c, actor)) {
                return Optional.<ErasureRequest>empty();
            }
            List<ErasureRequest> out = requestRows(c, " WHERE r.request_id = ?", request);
            return out.isEmpty() ? Optional.<ErasureRequest>empty() : Optional.of(out.getFirst());
        });
    }

    @Override
    public List<ErasureRequest> requests(String actor) {
        return store.read(c -> mayRead(c, actor) ? requestRows(c, "") : List.<ErasureRequest>of());
    }

    @Override
    public List<ErasedEdition> editions(UUID request, String actor) {
        if (request == null) {
            return List.of();
        }
        return store.read(c -> mayRead(c, actor)
                ? rows(c, "SELECT rc.card_id, n.call_number, cc.version_num, rc.state, rc.destroyed_by, rc.certificate_id, rc.failure FROM erasure_request_cards rc "
                        + "JOIN catalog_cards cc ON cc.card_id = rc.card_id JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE rc.request_id = ? "
                        + "ORDER BY n.call_number, cc.version_num", rs -> new ErasedEdition(rs.getObject(1, UUID.class), CallNumber.parse(rs.getString(2)), rs.getInt(3),
                                rs.getString(4), rs.getString(5), rs.getObject(6, UUID.class), rs.getString(7)), request)
                : List.<ErasedEdition>of());
    }

    /** Whether {@code actor} may read erasures: erasure.propose, keys.manage, audit.read or change.approve (the approver sees what they approve). */
    public boolean mayRead(String actor) {
        return store.read(c -> mayRead(c, actor));
    }

    /** Whether {@code actor} may propose erasures (erasure.propose over the installation). */
    public boolean mayPropose(String actor) {
        return store.read(c -> holds(c, actor, RecordsVocabulary.ERASURE_PROPOSE, ""));
    }

    private static boolean mayRead(Connection c, String actor) throws SQLException {
        return RecordsStore.holdsAny(c, actor, RecordsVocabulary.ERASURE_PROPOSE, RecordsVocabulary.KEYS_MANAGE, RecordsVocabulary.AUDIT_READ, "change.approve");
    }

    // ------------------------------------------------------------------------------------------------------------------------ helpers

    private static List<ErasureRequest> requestRows(Connection c, String where, Object... args) throws SQLException {
        return rows(c, "SELECT r.request_id, r.basis, r.case_id, r.state, r.proposed_by, r.approved_by, "
                + "(SELECT array_agg(rc.card_id ORDER BY rc.card_id) FROM erasure_request_cards rc WHERE rc.request_id = r.request_id) FROM erasure_requests r"
                + where + " ORDER BY r.proposed_at DESC, r.request_id", PgErasures::requestRow, args);
    }

    private static ErasureRequest requestRow(ResultSet rs) throws SQLException {
        List<UUID> cards = new ArrayList<>();
        java.sql.Array a = rs.getArray(7);
        if (a != null) {
            for (Object o : (Object[]) a.getArray()) {
                cards.add(o instanceof UUID u ? u : UUID.fromString(o.toString()));
            }
        }
        return new ErasureRequest(rs.getObject(1, UUID.class), ErasureBasis.valueOf(rs.getString(2)), rs.getObject(3, UUID.class),
                ErasureState.valueOf(rs.getString(4)), cards, new Seats(rs.getString(5), rs.getString(6), null));
    }

    /** What the destroying side needs to know of one Edition of a request. */
    private record Target(String requestState, String basis, String proposedBy, String approvedBy, UUID changeId, String cardState, String keyId,
            CallNumber callNumber, String path, int edition) {
    }

    private static Target target(Connection c, UUID request, UUID card) throws SQLException {
        if (request == null || card == null) {
            return null;
        }
        List<Target> out = rows(c, "SELECT r.state, r.basis, r.proposed_by, r.approved_by, r.change_id, rc.state, cc.key_id, n.call_number, n.ltree_path::text, "
                + "cc.version_num FROM erasure_request_cards rc JOIN erasure_requests r ON r.request_id = rc.request_id JOIN catalog_cards cc ON cc.card_id = rc.card_id "
                + "JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE rc.request_id = ? AND rc.card_id = ?",
                rs -> new Target(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getObject(5, UUID.class), rs.getString(6), rs.getString(7),
                        CallNumber.parse(rs.getString(8)), rs.getString(9), rs.getInt(10)), request, card);
        return out.isEmpty() ? null : out.getFirst();
    }

    /**
     * Whether the card is the newest readable Edition of its Volume while an older one is still readable: erasing it would bring the older one
     * back to readers (the same test as disposition's).
     */
    static boolean newestOfLive(Connection c, UUID card) throws SQLException {
        return newestOfLive(c, card, List.of());
    }

    /** {@link #newestOfLive(Connection, UUID)}, where the Editions {@code going} with it do not count as left behind. */
    static boolean newestOfLive(Connection c, UUID card, List<UUID> going) throws SQLException {
        return exists(c, "SELECT 1 FROM catalog_cards cc WHERE cc.card_id = ? AND edition_readable(cc.card_id, now()) "
                + "AND NOT EXISTS (SELECT 1 FROM catalog_cards n WHERE n.volume_node_id = cc.volume_node_id AND n.version_num > cc.version_num "
                + "AND edition_readable(n.card_id, now())) "
                + "AND EXISTS (SELECT 1 FROM catalog_cards o WHERE o.volume_node_id = cc.volume_node_id AND o.version_num < cc.version_num "
                + "AND edition_readable(o.card_id, now()) AND o.card_id <> ALL (?))", card, c.createArrayOf("uuid", going.toArray()));
    }

    private static boolean samePerson(Connection c, String a, String b) {
        try {
            return RecordsStore.samePerson(c, a, b);
        } catch (SQLException e) {
            throw new RecordsException(Kind.FAILED, "The records store could not be read.", e);
        }
    }

    /**
     * After a destruction that did not happen: the Edition is marked FAILED with {@code failure} (a code; null leaves it as it is), an audit
     * line, and the sentence the caller hears (worked out in the same transaction).
     */
    private String afterward(UUID request, UUID card, String actor, String failure, String outcome, RecordsStore.Work<String> sentence) {
        try (Connection c = store.dataSource().getConnection()) {
            c.setAutoCommit(false);
            try {
                if (failure != null) {
                    exec(c, "UPDATE erasure_request_cards SET state = 'FAILED', failure = ? WHERE request_id = ? AND card_id = ? AND state IN ('PENDING','FAILED')",
                            failure, request, card);
                }
                String s = sentence.run(c);
                store.audit(c, actor, RecordsVocabulary.AUDIT_ERASURE, request.toString(), outcome, failure);
                c.commit();
                return s;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                store.alone(actor, RecordsVocabulary.AUDIT_ERASURE, request.toString(), outcome);
                return null;
            }
        } catch (SQLException e) {
            return null;
        }
    }

    private static String busyOr(KeyException e) {
        String m = String.valueOf(e.getMessage());
        return m.contains("graph store") || m.contains("interrupted") ? m : FAILED_WHOLE;
    }
}
