// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.privacy;

import static com.ash.suci.records.store.RecordsStore.exec;
import static com.ash.suci.records.store.RecordsStore.rows;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.CardScope;
import com.ash.suci.core.access.Permission;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.RecordsException.Kind;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.store.RecordsStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The DSAR search in PostgreSQL (S17 §6; work kind {@code dsar.search}). For one OPEN case, in one transaction holding the case's row: every
 * Edition not shredded, whatever its state and whatever the officer may read, is searched for every form of the subject's names and
 * identifiers in
 * <ul>
 * <li>the stored terms of its passages ({@code catalog_chunks.lex}): each form as a phrase of the analyzer's terms, in each language group
 * (exact words, not meaning: no vector is consulted, because a neighbour is not evidence that a person is named);</li>
 * <li>every string in its extractions of every tier ({@code extractions}: Tier 1 identifiers, Tier 2 mentions, Tier 3 facts and relations),
 * its facts' text as written, and the literals of every graph of the Edition held in PostgreSQL (Edition graphs and DOMAIN slices alike),
 * each matched as the whole form between word boundaries, case ignored.</li>
 * </ul>
 * Only references are written ({@code dsar_hits}); outside the officer's own scope now, each Edition with hits gets a dsar.review task for its
 * Volume's owner, or else for whoever curates there. The case becomes SEARCHED. Answers and audit lines about a subject who is a user (cut line
 * 7) are not searched.
 *
 * <p>The subject is opened in memory only. Nothing about it is logged or audited: a failure logs its SQL state, never a message that could
 * quote a parameter, and the audit line names the case. It does not run at all while PostgreSQL may log statement parameters ({@link #LOGGED}).
 * Keeps only final configuration.
 */
public final class PgDsarSearch implements DsarSearch {

    private static final Logger LOG = Logger.getLogger(PgDsarSearch.class.getName());
    /** Who the search's audit lines are by. */
    public static final String WORKER = "dsar-search";
    /** How long a claim on a dsar.search job lasts before another node may take it. */
    static final int CLAIM_SECONDS = 600;
    /** How many times a job is tried before it is left FAILED. */
    static final int MOST_ATTEMPTS = 5;
    static final String FAILED = "The DSAR search failed and will be tried again.";
    /** Why a search does not run on a database that may log its parameters (B6p). */
    public static final String LOGGED = "The DSAR search does not run while PostgreSQL may log statement parameters: set log_parameter_max_length to 0 for Sūci's role.";
    /** An Edition still there: never shredded (dsar_hits refuses a reference to a shredded one). */
    private static final String LIVE = " AND NOT EXISTS (SELECT 1 FROM edition_events ev WHERE ev.card_id = %s AND ev.kind = 'SHREDDED')";

    private final RecordsStore store;
    private final AccessControl access;
    private final Terms terms;

    public PgDsarSearch(RecordsStore store, AccessControl access, Terms terms) {
        this.store = store;
        this.access = access;
        this.terms = terms;
    }

    @Override
    public int search(UUID caseId) {
        try (Connection c = store.dataSource().getConnection()) {
            c.setAutoCommit(false);
            try {
                int n = searchIn(c, caseId);
                c.commit();
                return n;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (RecordsException e) {
            if (LOGGED.equals(e.getMessage())) {
                LOG.log(Level.WARNING, LOGGED);
                store.alone(WORKER, RecordsVocabulary.AUDIT_DSAR, String.valueOf(caseId), "DENIED");
                throw e;
            }
            LOG.log(Level.WARNING, "DSAR search of case {0} failed ({1})", new Object[] {caseId, e.getClass().getSimpleName()});
            store.alone(WORKER, RecordsVocabulary.AUDIT_DSAR, String.valueOf(caseId), "FAILED");
            throw new RecordsException(Kind.FAILED, FAILED);
        } catch (SQLException | RuntimeException e) {
            // never the message: a database error may quote what it was given
            LOG.log(Level.WARNING, "DSAR search of case {0} failed ({1})", new Object[] {caseId, e instanceof SQLException q ? q.getSQLState() : e.getClass().getSimpleName()});
            store.alone(WORKER, RecordsVocabulary.AUDIT_DSAR, String.valueOf(caseId), "FAILED");
            throw new RecordsException(Kind.FAILED, FAILED);
        }
    }

    private int searchIn(Connection c, UUID caseId) throws SQLException {
        record Case(String state, String openedBy, boolean live, byte[] enc, byte[] key) {
        }
        List<Case> found = rows(c, "SELECT state, opened_by, expires_at > now(), subject_enc, key_enc FROM dsar_cases WHERE case_id = ? FOR UPDATE",
                rs -> new Case(rs.getString(1), rs.getString(2), rs.getBoolean(3), rs.getBytes(4), rs.getBytes(5)), caseId);
        if (found.isEmpty() || !"OPEN".equals(found.getFirst().state()) || !found.getFirst().live()) {
            return 0;
        }
        Case k = found.getFirst();
        quiet(c);
        Subject subject = Subject.read(store.open(c, Subject.aad(caseId), k.enc(), k.key()));
        int written = 0;
        List<String> groups = new ArrayList<>(terms.stemmed());
        groups.add(terms.other());
        java.sql.Array stemmed = c.createArrayOf("text", terms.stemmed().toArray());
        for (String name : subject.names()) {
            for (String group : groups) {
                String query = phrase(terms.terms(group, name));
                if (query == null) {
                    continue;
                }
                written += update(c, "INSERT INTO dsar_hits (case_id, card_id, kind, ref_ordinal) SELECT ?, k.card_id, 'PASSAGE', k.ordinal FROM catalog_chunks k "
                        + "WHERE (CASE WHEN k.lang = ANY (?) THEN k.lang ELSE ? END) = ? AND k.lex @@ ?::tsquery" + LIVE.formatted("k.card_id")
                        + " ON CONFLICT DO NOTHING", caseId, stemmed, terms.other(), group, query);
            }
            String re = pattern(name);
            // every tier's extractions (Tier 2 mentions, Tier 3 facts and relations, Tier 1 identifiers and front matter): any string in the value
            written += update(c, "INSERT INTO dsar_hits (case_id, card_id, kind, ref_tier, ref_ordinal) SELECT ?, e.card_id, 'MENTION', e.tier, e.ordinal "
                    + "FROM extractions e WHERE EXISTS (SELECT 1 FROM jsonb_path_query(e.value, 'lax $.**') v WHERE jsonb_typeof(v) = 'string' "
                    + "AND (v #>> '{}') ~* ?)" + LIVE.formatted("e.card_id") + " ON CONFLICT DO NOTHING", caseId, re);
            written += update(c, "INSERT INTO dsar_hits (case_id, card_id, kind, ref_tier, ref_ordinal) SELECT ?, f.card_id, 'FACT', f.tier, f.ordinal FROM facts f "
                    + "WHERE f.value_text ~* ?" + LIVE.formatted("f.card_id") + " ON CONFLICT DO NOTHING", caseId, re);
            written += update(c, "INSERT INTO dsar_hits (case_id, card_id, kind, ref_quad) SELECT DISTINCT ?::uuid, g.card_id, 'TRIPLE', ARRAY[q.g, q.s, q.p, q.o] "
                    + "FROM rdf_terms t JOIN rdf_quads q ON q.o = t.term_id AND q.tx_to IS NULL "
                    + "JOIN rdf_graphs g ON g.graph_id = q.g AND g.card_id IS NOT NULL AND g.dropped_at IS NULL "
                    + "WHERE t.kind = 3 AND t.lexical ~* ?" + LIVE.formatted("g.card_id") + " ON CONFLICT DO NOTHING", caseId, re);
        }
        reviewTasks(c, caseId, k.openedBy());
        exec(c, "UPDATE dsar_cases SET state = 'SEARCHED' WHERE case_id = ?", caseId);
        store.audit(c, WORKER, RecordsVocabulary.AUDIT_DSAR, caseId.toString(), "ALLOWED", "search");
        return written;
    }

    /**
     * Refuses to search (one sentence; the case stays OPEN and the job waits) unless PostgreSQL cannot write a statement's parameters to its log
     * (S17 review B6p): every name form is a bind parameter of statements that scan whole tables, and a slow-statement or {@code mod} log
     * would otherwise keep the sealed subject in the clear. CONFIGURATION: {@code ALTER ROLE <suci> SET log_parameter_max_length = 0} (and
     * {@code log_parameter_max_length_on_error = 0}, its default).
     */
    static void quiet(Connection c) throws SQLException {
        String max = RecordsStore.one(c, "SELECT current_setting('log_parameter_max_length', true)");
        String onError = RecordsStore.one(c, "SELECT current_setting('log_parameter_max_length_on_error', true)");
        if (!"0".equals(max) || !(onError == null || "0".equals(onError))) {
            throw new RecordsException(Kind.REFUSED, LOGGED);
        }
    }

    /**
     * A dsar.review task for each Edition with hits that the officer's scope does not read now: to the Volume's owner, or with none to whoever
     * holds content.curate there (as the retention sweep assigns its reviews). One per case, Edition and assignee.
     */
    private void reviewTasks(Connection c, UUID caseId, String officer) throws SQLException {
        record Place(UUID card, UUID volume, CallNumber callNumber) {
        }
        List<Place> places = rows(c, "SELECT DISTINCT h.card_id, cc.volume_node_id, n.call_number FROM dsar_hits h JOIN catalog_cards cc ON cc.card_id = h.card_id "
                + "JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE h.case_id = ?",
                rs -> new Place(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), CallNumber.parse(rs.getString(3))), caseId);
        if (places.isEmpty()) {
            return;
        }
        CardScope scope = access.scope(officer, Permission.READ, AsOf.now());
        for (Place p : places) {
            if (!scope.covers(p.callNumber())) {
                reviewTask(c, caseId, p.card());
            }
        }
    }

    /** The dsar.review task of one case and Edition: to the Volume's owner, or with none to whoever holds content.curate there. */
    static void reviewTask(Connection c, UUID caseId, UUID card) throws SQLException {
        String kind = RecordsVocabulary.TASK_DSAR_REVIEW;
        exec(c, "INSERT INTO tasks (kind, node_id, card_id, subject_id, assignee_principal, assignee_group, by_permission) "
                + "SELECT ?, cc.volume_node_id, cc.card_id, ?, o.principal_id, o.group_id, NULL FROM catalog_cards cc JOIN volume_owners o ON o.node_id = cc.volume_node_id "
                + "AND o.tx_to IS NULL AND o.valid_from <= now() AND (o.valid_to IS NULL OR o.valid_to > now()) WHERE cc.card_id = ? "
                + "UNION ALL SELECT ?, cc.volume_node_id, cc.card_id, ?, NULL, NULL, 'content.curate' FROM catalog_cards cc WHERE cc.card_id = ? "
                + "AND NOT EXISTS (SELECT 1 FROM volume_owners o WHERE o.node_id = cc.volume_node_id AND o.tx_to IS NULL "
                + "AND o.valid_from <= now() AND (o.valid_to IS NULL OR o.valid_to > now())) ON CONFLICT DO NOTHING",
                kind, caseId, card, kind, caseId, card);
    }

    // ------------------------------------------------------------------------------------------------------------------- the queue

    /**
     * Claims one ready dsar.search job (or one whose claim ran out) as {@code node} and runs it: DONE when it ends, ready again after a pause
     * when it fails, FAILED (code {@code search.failed}) after {@value #MOST_ATTEMPTS} attempts. Whether there was a job.
     */
    public boolean work(String node) {
        record Claim(long workId, UUID caseId, int attempts) {
        }
        Optional<Claim> claim = tx(c -> rows(c, "UPDATE work_queue SET state = 'CLAIMED', claimed_by = ?, attempts = attempts + 1, "
                + "claim_expires = now() + make_interval(secs => ?) WHERE work_id = (SELECT work_id FROM work_queue WHERE kind = ? AND "
                + "((state = 'READY' AND available_at <= now()) OR (state = 'CLAIMED' AND claim_expires < now())) ORDER BY work_id LIMIT 1 FOR UPDATE SKIP LOCKED) "
                + "RETURNING work_id, payload ->> 'case', attempts", rs -> new Claim(rs.getLong(1), caseOf(rs.getString(2)), rs.getInt(3)),
                node, CLAIM_SECONDS, RecordsVocabulary.WORK_DSAR_SEARCH).stream().findFirst());
        if (claim.isEmpty()) {
            return false;
        }
        Claim cl = claim.get();
        try {
            if (cl.caseId() != null) {
                search(cl.caseId());
            }
            tx(c -> exec(c, "UPDATE work_queue SET state = 'DONE', finished_at = now(), claim_expires = NULL, error = NULL WHERE work_id = ? AND claimed_by = ?",
                    cl.workId(), node));
        } catch (RecordsException e) {
            if (LOGGED.equals(e.getMessage())) {
                // a setting, not a failure of this case: it waits without spending an attempt
                tx(c -> exec(c, "UPDATE work_queue SET state = 'READY', claim_expires = NULL, attempts = attempts - 1, error = 'search.logged', "
                        + "available_at = now() + interval '5 minutes' WHERE work_id = ? AND claimed_by = ?", cl.workId(), node));
                return true;
            }
            boolean last = cl.attempts() >= MOST_ATTEMPTS;
            tx(c -> exec(c, "UPDATE work_queue SET state = ?, claim_expires = NULL, error = 'search.failed', finished_at = CASE WHEN ? THEN now() END, "
                    + "available_at = now() + make_interval(mins => ?) WHERE work_id = ? AND claimed_by = ?", last ? "FAILED" : "READY", last, cl.attempts(),
                    cl.workId(), node));
        }
        return true;
    }

    /**
     * Closes every case whose time ran out, dismisses its open review tasks as EXPIRED (by nobody, with no note: S17 review, privacy ruling 2),
     * and writes one audit line per case; how many cases.
     */
    public int expire() {
        return tx(c -> {
            List<String> ended = RecordsStore.strings(c, "UPDATE dsar_cases SET state = 'CLOSED', closed_at = now() WHERE state IN ('OPEN','SEARCHED') "
                    + "AND expires_at <= now() RETURNING case_id::text");
            for (String id : ended) {
                exec(c, "UPDATE tasks SET state = 'DISMISSED', closed_at = now(), closed_why = 'EXPIRED' WHERE kind = ? AND subject_id = ?::uuid AND state = 'OPEN'",
                        RecordsVocabulary.TASK_DSAR_REVIEW, id);
                store.audit(c, WORKER, RecordsVocabulary.AUDIT_DSAR, id, "ALLOWED", "expire");
            }
            return ended.size();
        });
    }

    private static UUID caseOf(String s) {
        try {
            return s == null ? null : UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private <T> T tx(RecordsStore.Work<T> work) {
        try (Connection c = store.dataSource().getConnection()) {
            c.setAutoCommit(false);
            try {
                T out = work.run(c);
                c.commit();
                return out;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "the DSAR work queue could not be reached ({0})", e.getSQLState());
            throw new RecordsException(Kind.FAILED, "The records store could not be reached.");
        }
    }

    // ------------------------------------------------------------------------------------------------------------------- matching

    /** The terms as a tsquery phrase ({@code 'a' <-> 'b'}), each quoted as tsvector and tsquery write a term; null for no terms. */
    static String phrase(List<String> terms) {
        if (terms == null || terms.isEmpty()) {
            return null;
        }
        StringBuilder b = new StringBuilder();
        for (String t : terms) {
            if (!b.isEmpty()) {
                b.append(" <-> ");
            }
            b.append('\'').append(t.replace("\\", "\\\\").replace("'", "''")).append('\'');
        }
        return b.toString();
    }

    /**
     * A PostgreSQL regular expression (ARE) for {@code name} as a whole between word boundaries: letters and digits as given, any run of white
     * space as one or more, anything else escaped to stand for itself. Matched with {@code ~*}, so case is ignored.
     */
    static String pattern(String name) {
        StringBuilder b = new StringBuilder("(^|[^[:alnum:]])");
        boolean space = false;
        for (int i = 0; i < name.length(); ) {
            int cp = name.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp)) {
                if (!space) {
                    b.append("[[:space:]]+");
                }
                space = true;
                continue;
            }
            space = false;
            if (Character.isLetterOrDigit(cp)) {
                b.appendCodePoint(cp);
            } else {
                b.append('\\').appendCodePoint(cp);
            }
        }
        return b.append("([^[:alnum:]]|$)").toString();
    }

    private static int update(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            RecordsStore.bind(ps, args);
            return ps.executeUpdate();
        }
    }
}
