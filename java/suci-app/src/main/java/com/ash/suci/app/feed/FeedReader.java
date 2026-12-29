// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.feed;

import com.ash.suci.app.feed.FeedSubscriptions.Subscription;
import com.ash.suci.app.graph.GraphScopes;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.epoch.EpochClock.Reading;
import com.ash.suci.persistence.OutboxCursor;
import com.ash.suci.persistence.ReaderSql;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * One page of a subscription's feed: the scope rule (S12 §1 "Visibility", owned by Fable) applied to a fixed window of the log.
 *
 * <p><b>What is told.</b> An event is told only if the subscriber may read its subject now and also could as of the event: a later grant does not
 * back-fill history and a later revocation hides the past. A holder of {@code audit.read} at the node follows the as-of half alone. A shred is
 * judged just before it. A reader hears of a document only when the Edition they see changed (the publication rule, {@link ReaderSql}, before and after), so a
 * held or not-yet-effective Edition says nothing until it shows. An agent reads no more than every active person behind it, at every call.
 *
 * <p><b>What it costs.</b> A call reads the positions of a fixed window (or up to the shared horizon), then the rows of that window the caller
 * may read now, scope first on {@code ltree_path}. Its work follows the log's volume, not what is hidden from the caller; what is left (the
 * global event rate seen through response time) is the residual stated in LIMITS.
 */
@Component
public class FeedReader {

    /** A page: the events told, and where the next call starts. */
    record Page(List<Map<String, Object>> events, long position, OutboxCursor.Pending pending) {
    }

    /** What the subscriber may do now, from one reading of the epochs. */
    record Viewer(String principal, SubtreeScope read, SubtreeScope curate, List<String> behind, boolean blocked, boolean everything, boolean auditor,
            boolean privileged) {
    }

    private static final String READER_KINDS = "'PUBLISHED','RELEASED','QUARANTINED','SUPERSEDED','SHREDDED','WINDOW','WINDOW_OPENED','WINDOW_CLOSED'";
    static final String AUDIT_READ = "audit.read", ACL_MANAGE = "acl.manage", MODEL_APPROVE = "model.approve";

    private final DataSource ds;
    private final Authority authority;
    private final AccessControl access;
    private final GraphScopes scopes;

    public FeedReader(DataSource ds, Authority authority, AccessControl access, GraphScopes scopes) {
        this.ds = ds;
        this.authority = authority;
        this.access = access;
        this.scopes = scopes;
    }

    /** The subscriber's rights now: their Library Cards for READ and CURATE, met with every person behind an agent. */
    Viewer viewer(String principal) {
        Instant now = Instant.now();
        GraphScopes.Reader reader = scopes.forReader(principal, now, now);
        SubtreeScope read = reader.rule().map(r -> new SubtreeScope(r.allowed(), r.denied())).orElse(new SubtreeScope(List.of(), List.of()));
        if (authority.standIn(principal)) {
            return new Viewer(principal, read, read, List.of(), false, true, false, true);
        }
        Reading r = authority.read();
        SubtreeScope curate = authority.scopeNow(r, principal, Permission.CURATE);
        return new Viewer(principal, read, curate, reader.behind(), reader.blocked(), false, authority.power(principal, AUDIT_READ),
                reader.privileged());
    }

    /** The page after {@code after} (with the gap {@code pending} waited out), at most {@code limit} events. */
    Page page(Subscription s, Viewer v, long after, OutboxCursor.Pending pending, int limit, int window) throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            OutboxCursor.Horizon h = OutboxCursor.horizon(c, FeedSubscriptions.LOG, after, window, pending);
            if (h.upTo() == after || v.blocked()) {
                return new Page(List.of(), h.upTo(), h.pending());
            }
            List<Row> rows = rows(c, s, v, after, h.upTo());
            AsOfAccess asOf = new AsOfAccess(authority, access, v.principal(), v.behind());
            if (!rows.isEmpty() && !v.everything()) {
                Instant lo = rows.stream().map(Row::at).min(Instant::compareTo).orElseThrow().minus(2, ChronoUnit.MICROS);
                Instant hi = rows.stream().map(Row::at).max(Instant::compareTo).orElseThrow();
                asOf.load(c, lo, hi);
            }
            List<Map<String, Object>> out = new ArrayList<>();
            Map<String, Boolean> nowHolds = new HashMap<>();
            for (Row row : rows) {
                List<Map<String, Object>> told = tell(s, v, asOf, nowHolds, row);
                if (told.isEmpty()) {
                    continue;
                }
                if (!out.isEmpty() && out.size() + told.size() > limit) {
                    return new Page(out, lastPosition(out), h.pending());
                }
                out.addAll(told);
            }
            return new Page(out, h.upTo(), h.pending());
        }
    }

    private static long lastPosition(List<Map<String, Object>> out) {
        return (Long) out.getLast().get(POSITION);
    }

    /** The position, kept on an event until it is given its id (never sent). */
    static final String POSITION = "\u0000position";

    private record Row(long position, String kind, Instant at, CallNumber volume, Integer editionNo, CallNumber node, boolean installation,
            String subject, boolean last, Integer before, Integer after) {
    }

    private List<Row> rows(Connection c, Subscription s, Viewer v, long after, long upTo) throws SQLException {
        Set<String> kinds = FeedKind.logKinds(s.kinds());
        boolean readerKind = s.kinds().contains(FeedKind.VOLUME_EDITION_CHANGED);
        boolean auditor = v.auditor();
        // documents only where the caller may read now, scope first (an auditor follows the as-of half alone, so their rows are judged one by one)
        String scope = v.everything() || auditor ? "TRUE" : v.read().allowed().isEmpty() ? "FALSE"
                : "(v.ltree_path <@ ?::ltree[] AND NOT (v.ltree_path <@ ?::ltree[]))";
        String under = s.under() == null ? "TRUE" : "((l.volume_node_id IS NOT NULL AND v.ltree_path <@ ?::ltree) OR (l.node_id IS NOT NULL AND g.ltree_path <@ ?::ltree))";
        // a reader hears of a document once per transaction (and boundary): at the last of its rows that can change what readers see
        String last = readerKind ? "(l.kind IN (" + READER_KINDS + ") AND NOT EXISTS (SELECT 1 FROM publication_log q WHERE q.volume_node_id = l.volume_node_id "
                + "AND q.tx_id = l.tx_id AND q.at = l.at AND q.position > l.position AND q.kind IN (" + READER_KINDS + ")))" : "FALSE";
        String sql = "WITH r AS (SELECT l.position, l.kind, l.at, l.volume_node_id, v.call_number AS volume, cc.version_num, g.call_number AS node, "
                + "l.subject, " + last + " AS last FROM publication_log l LEFT JOIN library_nodes v ON v.node_id = l.volume_node_id "
                + "LEFT JOIN catalog_cards cc ON cc.card_id = l.card_id LEFT JOIN library_nodes g ON g.node_id = l.node_id "
                + "WHERE l.position > ? AND l.position <= ? AND l.kind = ANY (?) AND (l.volume_node_id IS NULL OR " + scope + ") AND " + under + ") "
                + "SELECT r.position, r.kind, r.at, r.volume, r.version_num, r.node, r.subject, r.last, "
                + "CASE WHEN r.last THEN (SELECT b.version_num FROM catalog_cards b WHERE b.card_id = "
                + ReaderSql.editionOf("r.volume_node_id", "r.at - interval '1 microsecond'", "r.at - interval '1 microsecond'") + ") END, "
                + "CASE WHEN r.last THEN (SELECT a.version_num FROM catalog_cards a WHERE a.card_id = " + ReaderSql.editionOf("r.volume_node_id", "r.at", "r.at")
                + ") END "
                + "FROM r ORDER BY r.position";
        List<Row> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            ps.setLong(i++, after);
            ps.setLong(i++, upTo);
            ps.setArray(i++, c.createArrayOf("text", kinds.toArray()));
            if (scope.startsWith("(")) {
                ps.setArray(i++, c.createArrayOf("text", v.read().allowed().stream().map(CallNumber::ltree).toArray()));
                ps.setArray(i++, c.createArrayOf("text", v.read().denied().stream().map(CallNumber::ltree).toArray()));
            }
            if (s.under() != null) {
                ps.setString(i++, s.under().ltree());
                ps.setString(i++, s.under().ltree());
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String kind = rs.getString(2);
                    String volume = rs.getString(4), node = rs.getString(6);
                    boolean governance = "ACL_CHANGED".equals(kind) || "ROLE_CHANGED".equals(kind);
                    if (s.under() != null && !FeedKind.DOCUMENT.contains(kind) && !(governance && node != null)) {
                        continue;                          // not under any node: an ontology, a card, an exam or the whole installation
                    }
                    out.add(new Row(rs.getLong(1), kind, rs.getTimestamp(3).toInstant(), volume == null ? null : CallNumber.parse(volume),
                            (Integer) rs.getObject(5), node == null ? null : CallNumber.parse(node), governance && node == null, rs.getString(7),
                            rs.getBoolean(8), (Integer) rs.getObject(9), (Integer) rs.getObject(10)));
                }
            }
        }
        return out;
    }

    /** The events one row tells this subscriber: none, its audience's own, the reader's, or (for a curator who also reads) both. */
    private List<Map<String, Object>> tell(Subscription s, Viewer v, AsOfAccess asOf, Map<String, Boolean> nowHolds, Row row) {
        List<Map<String, Object>> out = new ArrayList<>(2);
        FeedKind direct = FeedKind.direct(row.kind()).orElse(null);
        if (row.volume() != null) {
            // a shred is judged just before it: who could read the document then
            Instant judged = "SHREDDED".equals(row.kind()) ? row.at().minus(1, ChronoUnit.MICROS) : row.at();
            boolean auditor = v.auditor() && holdsNow(nowHolds, v, AUDIT_READ, row.volume());
            if (direct != null && s.kinds().contains(direct)
                    && (v.everything() || ((auditor || v.curate().covers(row.volume())) && asOf.covers(Permission.CURATE, row.volume(), judged)))) {
                out.add(event(row, direct, body("callNumber", row.volume().toString(), "editionNo", row.editionNo())));
            }
            if (s.kinds().contains(FeedKind.VOLUME_EDITION_CHANGED) && row.last() && !Objects.equals(row.before(), row.after())
                    && (v.everything() || ((auditor || v.read().covers(row.volume())) && asOf.covers(Permission.READ, row.volume(), judged)))) {
                out.add(event(row, FeedKind.VOLUME_EDITION_CHANGED, body("callNumber", row.volume().toString(), "from", row.before(), "to", row.after())));
            }
            return out;
        }
        if (direct == null || !s.kinds().contains(direct)) {
            return out;
        }
        switch (direct.audience) {
            case GOVERNANCE -> {
                CallNumber node = row.installation() ? null : row.node();
                boolean now = v.everything() || holdsNow(nowHolds, v, AUDIT_READ, node) || holdsNow(nowHolds, v, ACL_MANAGE, node);
                if (now && (v.everything() || asOf.holds(AUDIT_READ, node, row.at()) || asOf.holds(ACL_MANAGE, node, row.at()))) {
                    out.add(event(row, direct, body("callNumber", node == null ? null : node.toString())));
                }
            }
            case MODELS -> {
                if (v.everything() || (holdsNow(nowHolds, v, MODEL_APPROVE, null) && asOf.holds(MODEL_APPROVE, null, row.at()))) {
                    out.add(event(row, direct, body("subject", row.subject())));
                }
            }
            case READER -> {
                if (v.everything() || (!v.read().allowed().isEmpty() && asOf.any(Permission.READ, row.at()))) {
                    out.add(event(row, direct, body("subject", row.subject())));
                }
            }
            default -> {
            }
        }
        return out;
    }

    private boolean holdsNow(Map<String, Boolean> cache, Viewer v, String permission, CallNumber node) {
        return cache.computeIfAbsent(permission + "|" + node, k -> authority.holds(v.principal(), permission, node));
    }

    /** A body in the order given; a value may be null (a window event names no Edition). */
    private static Map<String, Object> body(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static Map<String, Object> event(Row row, FeedKind kind, Map<String, Object> body) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put(POSITION, row.position());
        e.put("kind", kind.wire);
        e.put("at", row.at().toString());
        e.putAll(body);
        return e;
    }
}
