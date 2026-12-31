// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;

import com.ash.suci.core.CallNumber;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * The Hold Shelf's storage (Sprint 8): the Editions the Dock's validate step refused, and how each was resolved. A hold is evidence: once
 * written only its resolution and note are filled in, once and together (the schema's trigger), and shredding the Edition empties its
 * report. Each resolution is one transaction with everything it starts: revalidated or released, the Edition's saga goes on to its
 * {@code graph} step, and its {@code publish} step ends the quarantine (RELEASED), so readers never see an Edition whose graph is not
 * written yet; withdrawn, the acquisition fails and the Edition is never shown.
 */
public final class PgHoldShelf {

    /** A hold, with its Edition and where it lives. {@code reportTtl} is null in lists, and once the Edition is shredded. */
    public record Hold(UUID holdId, UUID cardId, CallNumber volume, String volumeName, String editionDn, String reason, int violations,
            Instant heldAt, String bindingsJson, String reportTtl, String reportSha256, String resolution, Instant resolvedAt, String resolvedBy,
            String note, UUID acquisitionId, String acquiredBy) {
        public boolean open() {
            return resolution == null;
        }
    }

    private static final String SELECT = "SELECT h.hold_id, h.card_id, v.call_number, v.display_name, c.edition_dn, h.reason, h.violations, h.held_at, "
            + "h.bindings::text, %s, h.report_sha256, h.resolution, h.resolved_at, h.resolved_by, h.note, a.acquisition_id, a.acquired_by "
            + "FROM hold_shelf h JOIN catalog_cards c ON c.card_id = h.card_id JOIN library_nodes v ON v.node_id = c.volume_node_id "
            + "JOIN acquisitions a ON a.card_id = h.card_id ";

    private final DataSource ds;

    public PgHoldShelf(DataSource ds) {
        this.ds = ds;
    }

    /** The open holds of Editions in Volumes at or under {@code under}, newest first (the caller filters by what each person may review). */
    public List<Hold> open(CallNumber under) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement(String.format(SELECT, "NULL") + "WHERE h.resolved_at IS NULL AND v.ltree_path <@ ?::ltree "
                    + "ORDER BY h.held_at DESC, h.hold_id")) {
                bind(ps, under.ltree());
                return holds(ps);
            }
        });
    }

    /** One hold, with its report. */
    public Optional<Hold> get(UUID holdId) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement(String.format(SELECT, "h.report_ttl") + "WHERE h.hold_id = ?")) {
                bind(ps, holdId);
                List<Hold> one = holds(ps);
                return one.isEmpty() ? Optional.empty() : Optional.of(one.getFirst());
            }
        });
    }

    /** Validated again and passed: the hold resolves REVALIDATED, the validate step is recorded with {@code validateDetailJson}, graph is queued. */
    public boolean revalidated(UUID holdId, String by, String validateDetailJson) {
        return resolve(holdId, "REVALIDATED", by, null, (c, h) -> goOn(c, h, by, validateDetailJson, "REVALIDATED"));
    }

    /**
     * Released by a curator: the hold resolves RELEASED and graph is queued. The Edition's RELEASED event is written by the publish step, once
     * its graph is, as for a revalidated hold (see {@link PgDock#releasedFromHold}).
     */
    public boolean released(UUID holdId, String by, String reason) {
        return resolve(holdId, "RELEASED", by, reason, (c, h) -> {
            // released as it is: it conforms to nothing, but its graph is still built against the bindings it was held under
            String detail = PgDock.json("releasedBy", by, "holdId", holdId);
            goOn(c, h, by, detail.substring(0, detail.length() - 1) + ",\"conforms\":false,\"ontologies\":" + h.bindingsJson() + "}", "RELEASED");
        });
    }

    /** Withdrawn: the hold resolves WITHDRAWN and the acquisition fails; the quarantine stays, so the Edition is never shown. */
    public boolean withdrawn(UUID holdId, String by, String reason) {
        return withdrawn(holdId, by, reason, c -> {
        });
    }

    /** {@link #withdrawn(UUID, String, String)} with {@code also} in the same transaction (a REVIEW hold's workflow run ends WITHDRAWN). */
    public boolean withdrawn(UUID holdId, String by, String reason, PgDock.Results also) {
        return resolve(holdId, "WITHDRAWN", by, reason, (c, h) -> {
            also.write(c);
            PgDock.exec(c, "UPDATE acquisitions SET state = 'FAILED', finished_at = now(), error = ? WHERE acquisition_id = ?",
                    "withdrawn from the Hold Shelf by " + by, h.acquisitionId());
            PgDock.event(c, h.acquisitionId(), PgDock.json("step", "REVIEW".equals(h.reason()) ? "review" : "validate", "state", "WITHDRAWN", "by", by, "holdId", holdId));
            PgDock.event(c, h.acquisitionId(), PgDock.json("state", "FAILED", "error", "withdrawn from the Hold Shelf"));
        });
    }

    /**
     * The last approval of a review (S17 §7), in the approval's transaction: the Edition's open REVIEW hold resolves RELEASED, the acquisition
     * runs again and the graph step is queued; the publish step writes RELEASED and credits {@code by}. False: there is no open REVIEW hold.
     */
    public static boolean approvedByWorkflow(Connection c, UUID card, String by) throws SQLException {
        Hold h;
        try (PreparedStatement ps = c.prepareStatement(String.format(SELECT, "NULL") + "WHERE h.card_id = ? AND h.resolved_at IS NULL AND h.reason = 'REVIEW' "
                + "FOR UPDATE OF h")) {
            bind(ps, card);
            List<Hold> one = holds(ps);
            if (one.isEmpty()) {
                return false;
            }
            h = one.getFirst();
        }
        PgDock.exec(c, "UPDATE hold_shelf SET resolved_at = GREATEST(now(), held_at), resolution = 'RELEASED', resolved_by = ?, note = ? WHERE hold_id = ?",
                by, "Approved by its review workflow.", h.holdId());
        PgDock.exec(c, "UPDATE acquisitions SET state = 'RUNNING', finished_at = NULL, error = NULL WHERE acquisition_id = ?", h.acquisitionId());
        PgDock.event(c, h.acquisitionId(), PgDock.json("state", "RUNNING", "resolution", "RELEASED", "by", by));
        PgDock.enqueue(c, h.acquisitionId(), h.cardId(), "graph");
        return true;
    }

    private static void goOn(Connection c, Hold h, String by, String validateDetailJson, String resolution) throws SQLException {
        PgDock.exec(c, "INSERT INTO saga_steps (card_id, step, node_id, detail) VALUES (?, 'validate', ?, ?::jsonb) ON CONFLICT DO NOTHING",
                h.cardId(), "holdshelf:" + by, validateDetailJson);
        PgDock.exec(c, "UPDATE acquisitions SET state = 'RUNNING', finished_at = NULL, error = NULL WHERE acquisition_id = ?", h.acquisitionId());
        PgDock.event(c, h.acquisitionId(), "{\"step\":\"validate\",\"state\":\"DONE\",\"node\":\"holdshelf\",\"detail\":" + validateDetailJson + "}");
        PgDock.event(c, h.acquisitionId(), PgDock.json("state", "RUNNING", "resolution", resolution, "by", by));
        PgDock.enqueue(c, h.acquisitionId(), h.cardId(), "graph");
    }

    private interface Then {
        void run(Connection c, Hold h) throws SQLException;
    }

    /** Resolves the hold if it is still open (false: it was resolved already, by someone else perhaps), and does what follows in the same transaction. */
    private boolean resolve(UUID holdId, String resolution, String by, String note, Then then) {
        return tx(c -> {
            Hold h;
            try (PreparedStatement ps = c.prepareStatement(String.format(SELECT, "NULL") + "WHERE h.hold_id = ? AND h.resolved_at IS NULL FOR UPDATE OF h")) {
                bind(ps, holdId);
                List<Hold> one = holds(ps);
                if (one.isEmpty()) {
                    return false;
                }
                h = one.getFirst();
            }
            if ("REVIEW".equals(h.reason()) && !"WITHDRAWN".equals(resolution)) {
                return false;                                  // only its workflow releases it (S17 §7)
            }
            PgDock.exec(c, "UPDATE hold_shelf SET resolved_at = GREATEST(now(), held_at), resolution = ?, resolved_by = ?, note = ? WHERE hold_id = ?",
                    resolution, by, note, holdId);
            then.run(c, h);
            return true;
        });
    }

    /** Shredding: the reports of the Editions' holds quote their content, so they are emptied (their SHA-256 stays as the proof). */
    public static int emptyReports(Connection c, List<UUID> cards) throws SQLException {
        int n = 0;
        for (UUID card : cards) {
            try (PreparedStatement ps = c.prepareStatement("UPDATE hold_shelf SET report_ttl = NULL WHERE card_id = ? AND report_ttl IS NOT NULL")) {
                bind(ps, card);
                n += ps.executeUpdate();
            }
        }
        return n;
    }

    private static List<Hold> holds(PreparedStatement ps) throws SQLException {
        List<Hold> out = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new Hold(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), CallNumber.parse(rs.getString(3)), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getInt(7), instant(rs.getTimestamp(8)), rs.getString(9), rs.getString(10), rs.getString(11),
                        rs.getString(12), instant(rs.getTimestamp(13)), rs.getString(14), rs.getString(15), rs.getObject(16, UUID.class), rs.getString(17)));
            }
        }
        return out;
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private <T> T tx(PgDock.Work2<T> work) {
        try (Connection c = ds.getConnection()) {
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
            throw new IllegalStateException("Hold Shelf storage failed: " + e.getMessage(), e);
        }
    }
}
