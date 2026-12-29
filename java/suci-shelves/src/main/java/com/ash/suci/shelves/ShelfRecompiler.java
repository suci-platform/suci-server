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
                LOG.log(System.Logger.Level.WARNING, "Shelves: shelf {0} was not recompiled for the new ontology Edition: {1}", s, e.getMessage());
            }
        }
        return proposed;
    }

    /** Proposes a new version of the Shelf's newest open rule when the newest ontology Editions change its expansion. */
    static boolean recompile(Connection c, TypeExpander types, String node, UUID shelf) throws SQLException {
        Open o = null;
        // the newest open version, locked against a rule change running at the same time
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
