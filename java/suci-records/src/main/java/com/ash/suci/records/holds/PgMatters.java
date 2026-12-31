// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.holds;

import static com.ash.suci.records.store.RecordsStore.exec;
import static com.ash.suci.records.store.RecordsStore.exists;
import static com.ash.suci.records.store.RecordsStore.holds;
import static com.ash.suci.records.store.RecordsStore.holdsAny;
import static com.ash.suci.records.store.RecordsStore.rows;

import com.ash.suci.core.CallNumber;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.RecordsException.Kind;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.Sealed;
import com.ash.suci.records.store.Payload;
import com.ash.suci.records.store.RecordsStore;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Legal matters in PostgreSQL (S17 §3). Opening a matter and adding a scope apply at once (they only keep); release is maker-checker
 * ({@code matter.release}, applied by {@link MatterChanges}). Every call needs hold.manage over the whole installation; reading also allows
 * audit.read. Anyone else hears the 404 of a missing matter, word for word ({@link #NO_MATTER}). The title is sealed and opened only on the
 * matter's own page ({@link #title}); no audit line carries it.
 *
 * <p>A matter's scope takes the hold lock exclusively (matter_scopes_check) and so waits for a destruction already past card_held. That wait
 * is bounded ({@link #LOCK_WAIT}, review L12): past it the opening is refused with {@link #BUSY} and nothing is written. Stateless.
 */
public final class PgMatters implements Matters {

    public static final String NO_MATTER = "There is no such matter.";
    public static final String NO_NODE = "There is no such node.";
    public static final String BUSY = "A destruction is finishing; open the matter again in a moment.";
    /** How long opening a matter waits for a destruction already past its hold check. */
    static final String LOCK_WAIT = "10s";
    private static final Pattern CODE = Pattern.compile("^[A-Z0-9][A-Z0-9._-]{0,39}$");

    private final RecordsStore store;
    private final PgAdminChanges changes;

    public PgMatters(RecordsStore store, PgAdminChanges changes) {
        this.store = store;
        this.changes = changes;
    }

    /** The AAD a matter's title is sealed under. */
    static String titleAad(UUID matter) {
        return "suci-matter/title/" + matter;
    }

    @Override
    public UUID open(String code, String title, List<MatterScope> scopes, List<String> custodians, String actor) {
        String c0 = code == null ? "" : code.strip();
        UUID id = UUID.randomUUID();
        return store.act(RecordsVocabulary.AUDIT_MATTER_OPEN, id.toString(), actor, c -> {
            manager(c, actor);
            // the right first, then the value (B2)
            if (!CODE.matcher(c0).matches()) {
                throw new RecordsException(Kind.INVALID, "A matter's code is 1 to 40 capital letters, digits, dots, dashes or underscores.");
            }
            String t = RecordsStore.sentence(title, "A matter's title");
            bounded(c);
            if (exists(c, "SELECT 1 FROM legal_matters WHERE code = ?", c0)) {
                throw new RecordsException(Kind.REFUSED, "A matter with this code already exists.");
            }
            Sealed s = store.seal(c, titleAad(id), t);
            exec(c, "INSERT INTO legal_matters (matter_id, code, title_enc, key_enc, opened_by) VALUES (?, ?, ?, ?, ?)", id, c0, s.enc(), s.keyEnc(), actor);
            Set<String> notify = new LinkedHashSet<>();
            for (MatterScope scope : scopes == null ? List.<MatterScope>of() : scopes) {
                if (scope == null) {
                    throw new RecordsException(Kind.INVALID, "A scope is NODE, VOLUME, CARD or CUSTODIAN, with what it names.");
                }
                insertScope(c, id, scope, actor);
                if (scope instanceof MatterScope.Custodian x) {
                    notify.add(x.principalId());
                }
            }
            if (custodians != null) {
                custodians.stream().filter(p -> p != null && !p.isBlank()).map(String::strip).forEach(notify::add);
            }
            for (String p : notify) {
                notice(c, id, p);
            }
            HoldEvents.sync(c, id, actor);
            audited(c, id, actor, RecordsVocabulary.AUDIT_MATTER_OPEN, null);
            return id;
        });
    }

    @Override
    public void addScope(UUID matter, MatterScope scope, String actor) {
        store.act(RecordsVocabulary.AUDIT_MATTER_SCOPE, String.valueOf(matter), actor, c -> {
            manager(c, actor);
            if (scope == null) {
                throw new RecordsException(Kind.INVALID, "A scope is NODE, VOLUME, CARD or CUSTODIAN, with what it names.");
            }
            bounded(c);
            String state = state(c, matter);
            if (!"OPEN".equals(state)) {
                throw new RecordsException(Kind.REFUSED, "A released matter holds nothing more.");
            }
            insertScope(c, matter, scope, actor);
            if (scope instanceof MatterScope.Custodian x) {
                notice(c, matter, x.principalId());
            }
            HoldEvents.sync(c, matter, actor);
            audited(c, matter, actor, RecordsVocabulary.AUDIT_MATTER_SCOPE, kindOf(scope));
            return null;
        });
    }

    @Override
    public UUID proposeRelease(UUID matter, String reason, String actor) {
        return store.act("change.propose", String.valueOf(matter), actor, c -> {
            manager(c, actor);
            if (!"OPEN".equals(state(c, matter))) {
                throw new RecordsException(Kind.REFUSED, "The matter is already released.");
            }
            if (exists(c, "SELECT 1 FROM admin_changes WHERE kind = ? AND state = 'PROPOSED' AND payload ->> 'matter' = ?", RecordsVocabulary.CHANGE_MATTER_RELEASE,
                    matter.toString())) {
                throw new RecordsException(Kind.REFUSED, "A release of this matter is already waiting for a second person.");
            }
            String why = RecordsStore.sentence(reason, "A release's reason");
            try {
                return changes.propose(c, RecordsVocabulary.CHANGE_MATTER_RELEASE, Payload.of("matter", matter.toString()), why, actor);
            } catch (PgAdminChanges.Refusal e) {
                throw new RecordsException(e.status() == 404 ? Kind.MISSING : e.status() == 400 ? Kind.INVALID : Kind.REFUSED, sentence(e.getMessage()));
            }
        });
    }

    @Override
    public void acknowledge(UUID matter, String actor) {
        store.act("matter.acknowledge", String.valueOf(matter), actor, c -> {
            if (exec(c, "UPDATE matter_custodians SET acknowledged_at = now() WHERE matter_id = ? AND principal_id = ? AND acknowledged_at IS NULL",
                    matter, actor) != 1) {
                throw new RecordsException(Kind.MISSING, NO_MATTER);
            }
            for (String task : RecordsStore.strings(c, "SELECT task_id FROM tasks WHERE kind = ? AND subject_id = ? AND assignee_principal = ? AND state = 'OPEN'",
                    RecordsVocabulary.TASK_HOLD_NOTICE, matter, actor)) {
                store.closeTask(c, UUID.fromString(task), actor, "DONE", "Acknowledged: I will keep what this matter holds.");
            }
            store.audit(c, actor, "matter.acknowledge", matter.toString(), "ALLOWED", null);
            return null;
        });
    }

    @Override
    public Optional<Matter> matter(UUID matter, String actor) {
        return store.read(c -> {
            if (!holdsAny(c, actor, RecordsVocabulary.HOLD_MANAGE, RecordsVocabulary.AUDIT_READ)) {
                return Optional.empty();
            }
            List<Matter> m = load(c, "WHERE m.matter_id = ?", matter);
            return m.isEmpty() ? Optional.<Matter>empty() : Optional.of(m.getFirst());
        });
    }

    @Override
    public List<Matter> matters(String actor) {
        return store.read(c -> {
            if (!holdsAny(c, actor, RecordsVocabulary.HOLD_MANAGE, RecordsVocabulary.AUDIT_READ)) {
                return List.<Matter>of();
            }
            return load(c, "");
        });
    }

    /** Whether {@code actor} may read matters at all (hold.manage or audit.read): the door answers anyone else with the 404 of a missing one. */
    public boolean mayRead(String actor) {
        return store.read(c -> holdsAny(c, actor, RecordsVocabulary.HOLD_MANAGE, RecordsVocabulary.AUDIT_READ));
    }

    /** The matter's title, opened on its own page for hold.manage; anyone else hears {@link #NO_MATTER}. Audited, never with the title. */
    public String title(UUID matter, String actor) {
        return store.act("matter.title", String.valueOf(matter), actor, c -> {
            manager(c, actor);
            List<String> out = rows(c, "SELECT title_enc, key_enc FROM legal_matters WHERE matter_id = ?",
                    rs -> store.open(c, titleAad(matter), rs.getBytes(1), rs.getBytes(2)), matter);
            if (out.isEmpty()) {
                throw new RecordsException(Kind.MISSING, NO_MATTER);
            }
            store.audit(c, actor, "matter.title", matter.toString(), "ALLOWED", null);
            return out.getFirst();
        });
    }

    /** The custodians of a matter and whether each acknowledged, for hold.manage or audit.read; anyone else hears {@link #NO_MATTER}. */
    public List<Custodian> custodians(UUID matter, String actor) {
        return store.read(c -> {
            if (!holdsAny(c, actor, RecordsVocabulary.HOLD_MANAGE, RecordsVocabulary.AUDIT_READ) || !exists(c, "SELECT 1 FROM legal_matters WHERE matter_id = ?", matter)) {
                throw new RecordsException(Kind.MISSING, NO_MATTER);
            }
            return rows(c, "SELECT principal_id, notified_at, acknowledged_at FROM matter_custodians WHERE matter_id = ? ORDER BY principal_id",
                    rs -> new Custodian(rs.getString(1), RecordsStore.instant(rs, 2), RecordsStore.instant(rs, 3)), matter);
        });
    }

    /** A custodian of a matter: when they were told, and when they acknowledged (null until then). */
    public record Custodian(String principalId, java.time.Instant notifiedAt, java.time.Instant acknowledgedAt) {
    }

    /** The matters whose notice {@code actor} has not acknowledged yet: their ids and codes only, never a document. */
    public List<String[]> notices(String actor) {
        return store.read(c -> rows(c, "SELECT m.matter_id::text, m.code FROM matter_custodians mc JOIN legal_matters m ON m.matter_id = mc.matter_id "
                + "WHERE mc.principal_id = ? AND mc.acknowledged_at IS NULL AND m.state = 'OPEN' ORDER BY m.opened_at", rs -> new String[] {rs.getString(1), rs.getString(2)}, actor));
    }

    // ------------------------------------------------------------------------------------------------------------------------ helpers

    /** hold.manage over the whole installation, or the 404 of a missing matter. */
    private static void manager(Connection c, String actor) throws SQLException {
        if (!holds(c, actor, RecordsVocabulary.HOLD_MANAGE, "")) {
            throw new RecordsException(Kind.MISSING, NO_MATTER);
        }
    }

    /**
     * The audit line of an opened matter or an added scope (B4): when Editions it covers were already destroyed before it, the line says so
     * ({@code already-destroyed} with how many, never which), so a matter that lost the race to a destruction is on the record.
     */
    private void audited(Connection c, UUID matter, String actor, String action, String kind) throws SQLException {
        long gone = Long.parseLong(RecordsStore.one(c, "SELECT count(*) FROM matter_cards(?) m WHERE EXISTS (SELECT 1 FROM edition_events e "
                + "WHERE e.card_id = m AND e.kind = 'SHREDDED')", matter));
        if (gone > 0) {
            store.audit(c, actor, action, matter.toString(), "ALLOWED", kind == null ? "already-destroyed" : kind + ".already-destroyed", "destroyed", gone);
        } else {
            store.audit(c, actor, action, matter.toString(), "ALLOWED", kind);
        }
    }

    private static void bounded(Connection c) throws SQLException {
        RecordsStore.one(c, "SELECT set_config('lock_timeout', ?, true)", LOCK_WAIT);
    }

    private static String state(Connection c, UUID matter) throws SQLException {
        String s = RecordsStore.one(c, "SELECT state FROM legal_matters WHERE matter_id = ? FOR UPDATE", matter);
        if (s == null) {
            throw new RecordsException(Kind.MISSING, NO_MATTER);
        }
        return s;
    }

    private static void insertScope(Connection c, UUID matter, MatterScope scope, String actor) throws SQLException {
        try {
            switch (scope) {
                case MatterScope.Node x -> exec(c, "INSERT INTO matter_scopes (matter_id, kind, node_id, added_by) VALUES (?, 'NODE', ?, ?)", matter, nodeId(c, x.node(), false), actor);
                case MatterScope.Volume x -> exec(c, "INSERT INTO matter_scopes (matter_id, kind, node_id, added_by) VALUES (?, 'VOLUME', ?, ?)", matter, nodeId(c, x.volume(), true), actor);
                case MatterScope.Card x -> {
                    if (!exists(c, "SELECT 1 FROM catalog_cards WHERE card_id = ?", x.cardId())) {
                        throw new RecordsException(Kind.MISSING, "There is no such Edition.");
                    }
                    exec(c, "INSERT INTO matter_scopes (matter_id, kind, card_id, added_by) VALUES (?, 'CARD', ?, ?)", matter, x.cardId(), actor);
                }
                case MatterScope.Custodian x -> {
                    if (!RecordsStore.person(c, x.principalId())) {
                        throw new RecordsException(Kind.INVALID, "A custodian is a person.");
                    }
                    exec(c, "INSERT INTO matter_scopes (matter_id, kind, principal_id, added_by) VALUES (?, 'CUSTODIAN', ?, ?)", matter, x.principalId(), actor);
                }
            }
        } catch (SQLException e) {
            if ("55P03".equals(e.getSQLState())) {
                throw new RecordsException(Kind.REFUSED, BUSY, e);
            }
            throw e;
        }
    }

    private static UUID nodeId(Connection c, CallNumber cn, boolean volume) throws SQLException {
        RecordsStore.Node n = cn == null ? null : RecordsStore.node(c, cn);
        if (n == null) {
            throw new RecordsException(Kind.MISSING, NO_NODE);
        }
        if (volume && !"VOLUME".equals(n.type())) {
            throw new RecordsException(Kind.INVALID, "A Volume scope names a Volume.");
        }
        return n.id();
    }

    /** A custodian's notice: the row and a hold.notice task with the matter's code and the instruction to keep; no document. */
    private static void notice(Connection c, UUID matter, String principal) throws SQLException {
        if (!RecordsStore.person(c, principal)) {
            throw new RecordsException(Kind.INVALID, "A custodian is a person.");
        }
        exec(c, "INSERT INTO matter_custodians (matter_id, principal_id) VALUES (?, ?) ON CONFLICT DO NOTHING", matter, principal);
        exec(c, "INSERT INTO tasks (kind, subject_id, assignee_principal) VALUES (?, ?, ?) ON CONFLICT DO NOTHING", RecordsVocabulary.TASK_HOLD_NOTICE, matter,
                principal);
    }

    private static String kindOf(MatterScope s) {
        return switch (s) {
            case MatterScope.Node x -> "NODE";
            case MatterScope.Volume x -> "VOLUME";
            case MatterScope.Card x -> "CARD";
            case MatterScope.Custodian x -> "CUSTODIAN";
        };
    }

    private static List<Matter> load(Connection c, String where, Object... args) throws SQLException {
        record Head(UUID id, String code, String state, String openedBy, java.time.Instant openedAt, java.time.Instant releasedAt) {
        }
        List<Head> heads = rows(c, "SELECT m.matter_id, m.code, m.state, m.opened_by, m.opened_at, m.released_at FROM legal_matters m " + where
                + " ORDER BY m.opened_at DESC, m.code", rs -> new Head(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4),
                RecordsStore.instant(rs, 5), RecordsStore.instant(rs, 6)), args);
        List<Matter> out = new ArrayList<>();
        for (Head h : heads) {
            List<MatterScope> scopes = rows(c, "SELECT s.kind, n.call_number, s.card_id, s.principal_id FROM matter_scopes s LEFT JOIN library_nodes n "
                    + "ON n.node_id = s.node_id WHERE s.matter_id = ? AND s.tx_to IS NULL ORDER BY s.tx_from, s.scope_id", PgMatters::scope, h.id());
            out.add(new Matter(h.id(), h.code(), MatterState.valueOf(h.state()), scopes, h.openedBy(), h.openedAt(), h.releasedAt()));
        }
        return out;
    }

    private static MatterScope scope(ResultSet rs) throws SQLException {
        return switch (rs.getString(1)) {
            case "NODE" -> new MatterScope.Node(CallNumber.parse(rs.getString(2)));
            case "VOLUME" -> new MatterScope.Volume(CallNumber.parse(rs.getString(2)));
            case "CARD" -> new MatterScope.Card(rs.getObject(3, UUID.class));
            default -> new MatterScope.Custodian(rs.getString(4));
        };
    }

    static String sentence(String m) {
        String s = m == null || m.isBlank() ? "The change could not be proposed" : m.strip();
        s = Character.toUpperCase(s.charAt(0)) + s.substring(1);
        return s.endsWith(".") ? s : s + ".";
    }
}
