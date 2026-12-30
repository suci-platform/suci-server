// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.asof;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.feed.AsOfAccess;
import com.ash.suci.app.graph.GraphScopes;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.Permission;
import com.ash.suci.persistence.ReaderSql;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * The scrubber's marks for one Volume (S14 §5, {@code GET /api/v1/stacks/{volume}/ticks}): the Editions the Time Machine would have shown this
 * reader, each at the first instant it would have. A mark is a fact that something changed then, so marks are only ever Editions:
 * <ul>
 * <li>an Edition is marked at an instant {@code t} only when, scrubbed to {@code validAt = knownAt = t}, this reader would see it there: it is
 * the Edition the as-of rule gives then ({@code ReaderSql.editionAsOf}: the rule then, still readable now), and the reader's scope then and now
 * both reach the Volume;</li>
 * <li>the instants tried are those at which an Edition can begin to be shown: its commit, its effective time, its publication or release, and
 * a change of the document's window. Never an ACL change, a hold, a quarantine or a shred: an Edition first shown to this reader because they
 * were granted the Volume later is not marked at the grant, nor at its own publication (they could not see it then);</li>
 * <li>an Edition hidden now (quarantined or shredded since, held, never published) has no mark at any instant;</li>
 * <li>at most {@link #MOST} marks, the latest; a Shelf or a room gets a plain axis (no marks), as marks over a Shelf would be a count.</li>
 * </ul>
 * A Volume the reader cannot read now, one that does not exist and a node that is no Volume answer the same 404. The work starts from the
 * reader's side: the Volume is checked first and a hidden one costs nothing more; each of its Editions costs one "readable now" probe, and each
 * readable one a {@code reader_edition} probe per instant tried (the residual the leakage suite measures: a visible Volume's hidden Editions).
 *
 * <p>Thread-safe: it holds no state of its own beyond its collaborators; each request's grant history is its own.
 */
@Component
public class Ticks {

    /** The most marks answered: the latest ones. */
    public static final int MOST = 200;

    private final DataSource ds;
    private final Authority authority;
    private final AccessControl access;
    private final GraphScopes scopes;
    private final AsOfScope asOf;

    public Ticks(DataSource ds, Authority authority, AccessControl access, GraphScopes scopes, AsOfScope asOf) {
        this.ds = ds;
        this.authority = authority;
        this.access = access;
        this.scopes = scopes;
        this.asOf = asOf;
    }

    /** One mark: the instant the Edition was first shown to this reader on the scrubber's line, and its version. */
    public record Mark(Instant at, int version) {
    }

    /** The marks of {@code volume}, oldest first: {@code volume}, {@code marks} [{@code at}, {@code version}], {@code truncated}. */
    public Map<String, Object> of(String who, CallNumber volume) {
        Instant now = Instant.now();
        // the reader's scope now, met with every person behind an agent; a request of ticks reaches into the past, so it takes an as-of place
        GraphScopes.Reader reader = scopes.forReader(who, AsOfScope.Pair.now(now));
        boolean standIn = authority.standIn(who);
        try (AsOfScope.Permit permit = asOf.permit(who, new AsOfScope.Pair(now, now, true, false))) {
            boolean seen = !reader.blocked() && reader.rule().map(r -> new SubtreeScope(r.allowed(), r.denied()).covers(volume)).orElse(false);
            List<Mark> marks;
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(false);
                c.setReadOnly(true);
                try {
                    // the node is looked up whatever the scope says, so a hidden Volume and a missing one cost the same; nothing more is read for either
                    UUID id = volumeId(c, volume);
                    if (id == null || !seen) {
                        throw new SuciException(ErrorCode.NOT_FOUND, "there is no volume " + volume);
                    }
                    AsOfAccess then = standIn ? null : new AsOfAccess(authority, access, who, reader.behind());
                    if (then != null) {
                        then.load(c, Instant.EPOCH, now);
                    }
                    marks = marks(c, id, volume, then);
                } finally {
                    c.rollback();
                    c.setReadOnly(false);
                    c.setAutoCommit(true);
                }
            } catch (SQLException e) {
                throw new IllegalStateException("the volume's marks could not be read", e);
            }
            boolean truncated = marks.size() > MOST;
            List<Mark> kept = truncated ? marks.subList(marks.size() - MOST, marks.size()) : marks;
            List<Map<String, Object>> out = new ArrayList<>();
            for (Mark m : kept) {
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("at", m.at().toString());
                one.put("version", m.version());
                out.add(one);
            }
            Map<String, Object> answer = new LinkedHashMap<>();
            answer.put("volume", volume.toString());
            answer.put("marks", out);
            answer.put("truncated", truncated);
            return answer;
        }
    }

    /** The Volume's node id, or null when there is no node of that name or it is not a Volume. */
    private static UUID volumeId(Connection c, CallNumber volume) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT node_id FROM library_nodes WHERE call_number = ? AND node_type = 'VOLUME'")) {
            ps.setString(1, volume.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getObject(1, UUID.class) : null;
            }
        }
    }

    /**
     * The instants each Edition readable now could begin to be shown at, kept where the as-of rule gives that Edition there: one statement.
     * {@code rs_v} binds the Volume once.
     */
    static String candidates() {
        return "WITH rs_v AS (SELECT ?::uuid AS id), "
                + "cards AS MATERIALIZED (SELECT cc.card_id, cc.version_num, cc.committed_at, cc.effective_at FROM catalog_cards cc, rs_v "
                + "WHERE cc.volume_node_id = rs_v.id AND " + ReaderSql.readableNow("cc.card_id") + "), "
                + "times AS MATERIALIZED (SELECT DISTINCT c.card_id, c.version_num, t.at FROM cards c CROSS JOIN LATERAL ("
                + "SELECT c.committed_at AS at "
                + "UNION ALL SELECT c.effective_at WHERE c.effective_at IS NOT NULL "
                + "UNION ALL SELECT e.at FROM edition_events e WHERE e.card_id = c.card_id AND e.kind IN ('PUBLISHED', 'RELEASED') "
                + "UNION ALL SELECT w.effective_at FROM volume_windows w, rs_v WHERE w.volume_node_id = rs_v.id AND w.effective_at IS NOT NULL "
                + "UNION ALL SELECT w.tx_from FROM volume_windows w, rs_v WHERE w.volume_node_id = rs_v.id) t WHERE t.at <= now()) "
                + "SELECT x.card_id, x.version_num, x.at FROM times x, rs_v WHERE " + ReaderSql.editionAsOf("rs_v.id", "x.at", "x.at") + " = x.card_id "
                + "ORDER BY x.version_num, x.at";
    }

    /**
     * Each Edition once, at the first instant tried where it is shown and the reader's scope then reached the Volume ({@code then} null: the
     * development stand-in, whom nothing narrows). Oldest first.
     */
    private static List<Mark> marks(Connection c, UUID id, CallNumber volume, AsOfAccess then) throws SQLException {
        List<Mark> out = new ArrayList<>();
        Set<UUID> marked = new HashSet<>();
        try (PreparedStatement ps = c.prepareStatement(candidates())) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    UUID card = rs.getObject(1, UUID.class);
                    Instant at = rs.getTimestamp(3).toInstant();
                    if (marked.contains(card)) {
                        continue;
                    }
                    if (then == null || then.covers(Permission.READ, volume, at)) {
                        marked.add(card);
                        out.add(new Mark(at, rs.getInt(2)));
                    }
                }
            }
        }
        out.sort((a, b) -> a.at().compareTo(b.at()) != 0 ? a.at().compareTo(b.at()) : Integer.compare(a.version(), b.version()));
        return out;
    }
}
