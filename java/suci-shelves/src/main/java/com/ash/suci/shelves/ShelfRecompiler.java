// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * A new ontology Edition (S13 §2, FR-07): a rule's {@code type} atoms were expanded against the Editions in its {@code compiled_for}; when the
 * newest Editions give any of its classes other subclasses, the server proposes a new PENDING version of the same rule compiled against them,
 * and queues its backfill. Readers keep the version they have until that backfill switches. A new Edition that leaves every expansion as it
 * was proposes nothing.
 *
 * <p>The new version is written as the rule's author (its {@code created_by}) and audited as {@code system}: the rule text and its nodes are
 * the author's, unchanged, so nothing the author could not see enters it.
 */
final class ShelfRecompiler {

    private static final System.Logger LOG = System.getLogger(ShelfRecompiler.class.getName());

    /** Attempts of one queued recompile before it is given up. */
    static final int MAX_ATTEMPTS = 10;

    private ShelfRecompiler() {
    }

    private record Open(UUID shelf, int version, String name, String description, String mode, String rule, List<String> compiledFor, String author) {
    }

    /** Proposes the new versions, in the caller's transaction; the Shelves it proposed for. */
    static List<UUID> recompileAll(Connection c, TypeExpander types, String node) throws SQLException {
        List<UUID> shelves = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT shelf_id FROM shelf_versions WHERE tx_to IS NULL AND state IN ('ACTIVE', 'PENDING') "
                + "AND cardinality(compiled_for) > 0 ORDER BY shelf_id"); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                shelves.add(rs.getObject(1, UUID.class));
            }
        }
        List<UUID> proposed = new ArrayList<>();
        for (UUID s : shelves) {
            // one Shelf that cannot be recompiled (a rule changed by its editor at this moment) never holds up the rest, nor the matcher
            java.sql.Savepoint sp = c.setSavepoint();
            try {
                if (recompile(c, types, node, s)) {
                    proposed.add(s);
                }
                c.releaseSavepoint(sp);
            } catch (SQLException | RuntimeException e) {
                c.rollback(sp);
                requeue(c, s);
                LOG.log(System.Logger.Level.WARNING, "Shelves: shelf {0} was not recompiled for the new ontology Edition and will be tried again: {1}", s,
                        e.getMessage());
            }
        }
        return proposed;
    }

    /** Queues one Shelf's recompile to be tried again a minute later, unless it already waits; in the caller's transaction. */
    static void requeue(Connection c, UUID shelf) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO work_queue (kind, partition_key, payload, available_at) SELECT ?, ?, "
                + "jsonb_build_object('shelfId', ?::text), now() + interval '1 minute' WHERE NOT EXISTS (SELECT 1 FROM work_queue WHERE kind = ? "
                + "AND partition_key = ? AND state = 'READY')")) {
            ps.setString(1, ShelfVocabulary.RECOMPILE_WORK);
            ps.setString(2, shelf.toString());
            ps.setString(3, shelf.toString());
            ps.setString(4, ShelfVocabulary.RECOMPILE_WORK);
            ps.setString(5, shelf.toString());
            ps.executeUpdate();
        }
    }

    /**
     * Tries one due {@code shelf.recompile} row again, in the caller's transaction, which holds the row ({@code FOR UPDATE SKIP LOCKED}) to
     * its end, so two nodes never run the same one and a node that dies leaves it READY. A recompile that fails again waits a minute more;
     * after {@value #MAX_ATTEMPTS} attempts it is given up as FAILED and audited, and the Shelf keeps the version it has. False when no row
     * was due.
     */
    static boolean retryOne(Connection c, TypeExpander types, String node) throws SQLException {
        long work;
        UUID shelf;
        int attempts;
        try (PreparedStatement ps = c.prepareStatement("SELECT work_id, payload ->> 'shelfId', attempts FROM work_queue WHERE kind = ? AND state = 'READY' "
                + "AND available_at <= now() ORDER BY available_at, work_id LIMIT 1 FOR UPDATE SKIP LOCKED")) {
            ps.setString(1, ShelfVocabulary.RECOMPILE_WORK);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return false;
                }
                work = rs.getLong(1);
                shelf = shelfId(rs.getString(2));
                attempts = rs.getInt(3) + 1;
            }
        }
        if (shelf == null) {
            finish(c, work, "FAILED", attempts, "The queued recompile names no shelf.");
            return true;
        }
        java.sql.Savepoint sp = c.setSavepoint();
        String state = "DONE", error = null;
        try {
            recompile(c, types, node, shelf);
            c.releaseSavepoint(sp);
        } catch (SQLException | RuntimeException e) {
            c.rollback(sp);
            LOG.log(System.Logger.Level.WARNING, "Shelves: shelf {0} was not recompiled again: {1}", shelf, e.getMessage());
            error = "The recompile failed again.";
            if (attempts >= MAX_ATTEMPTS) {
                state = "FAILED";
                ShelfAudit.line(c, node, "shelf.rule.recompile", shelf.toString(), "FAILED");
            } else {
                state = "READY";
            }
        }
        finish(c, work, state, attempts, error);
        return true;
    }

    private static UUID shelfId(String s) {
        try {
            return s == null ? null : UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** The row DONE or FAILED, or READY again a minute later. */
    private static void finish(Connection c, long work, String state, int attempts, String error) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET state = ?, attempts = ?, error = ?, "
                + "available_at = CASE WHEN ? = 'READY' THEN now() + interval '1 minute' ELSE available_at END, "
                + "finished_at = CASE WHEN ? = 'READY' THEN NULL ELSE now() END WHERE work_id = ?")) {
            ps.setString(1, state);
            ps.setInt(2, attempts);
            ps.setString(3, error);
            ps.setString(4, state);
            ps.setString(5, state);
            ps.setLong(6, work);
            ps.executeUpdate();
        }
    }

    /** Proposes a new version of the Shelf's newest open rule when the newest ontology Editions change its expansion. */
    static boolean recompile(Connection c, TypeExpander types, String node, UUID shelf) throws SQLException {
        Open o = null;
        // the Shelf, then its newest open version, locked against a rule change running at the same time (the order ShelfVersions keeps)
        ShelfVersions.lockShelf(c, shelf);
        try (PreparedStatement ps = c.prepareStatement("SELECT version, name, description, mode, rule::text, compiled_for, created_by FROM shelf_versions "
                + "WHERE shelf_id = ? AND tx_to IS NULL AND state IN ('ACTIVE', 'PENDING') ORDER BY version DESC FOR UPDATE")) {
            ps.setObject(1, shelf);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    o = new Open(shelf, rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                            ShelfBackfill.pinned(rs.getArray(6)), rs.getString(7));
                }
            }
        }
        if (o == null || o.rule() == null || o.compiledFor().isEmpty()) {
            return false;
        }
        ShelfRule rule = ShelfRule.parse(o.rule());
        List<String> classes = new ArrayList<>();
        ShelfRule.walk(rule, r -> {
            if (r instanceof ShelfRule.Type t) {
                classes.add(t.classIri());
            }
        });
        boolean changed = false;
        for (String cls : classes) {
            Set<String> before = types.expand(cls, o.compiledFor()).classes();
            Set<String> now;
            try {
                now = types.expand(cls, List.of()).classes();
            } catch (ShelfException gone) {
                // no ontology declares the class any more: the version keeps its pinned meaning rather than lose the atom
                LOG.log(System.Logger.Level.WARNING, "Shelves: shelf {0} keeps version {1}: no current ontology declares {2}", shelf, o.version(), cls);
                return false;
            }
            if (!before.equals(now)) {
                changed = true;
                break;
            }
        }
        if (!changed) {
            return false;
        }
        RuleSql.Compiled compiled = RuleSql.compile(rule, types, List.of());
        ShelfVersions.abandon(c, shelf);
        int next = PgShelves.nextVersion(c, shelf);
        PgShelves.pending(c, shelf, next, o.name(), o.description(), o.mode(), rule, compiled, o.author());
        ShelfAudit.line(c, node, "shelf.rule.recompile", shelf.toString(), "ALLOWED");
        return true;
    }
}
