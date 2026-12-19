// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;
import static com.ash.suci.persistence.PgAccessControl.instant;

import com.ash.suci.core.CallNumber;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.sql.DataSource;

/**
 * Two views of the catalogue, kept apart on purpose (need-to-know):
 * <ul>
 * <li>{@link #manage}: for administrators. The nodes under a node with the facts needed to run them (type, editions, the latest version,
 * its windows, protection and classification) and never what a document says (no extracted metadata, no graph, no body).</li>
 * <li>{@link #editions}: for readers. A Volume's editions with what was extracted from them: this is content, so the caller checks the
 * Library Card first and writes the audit line.</li>
 * </ul>
 */
public final class PgCatalog {

    /** A node as an administrator sees it. */
    public record ManagedNode(String callNumber, String type, String name, int children, int editions, Integer latestVersion,
            Instant latestCommittedAt, Instant effectiveAt, Instant expiresAt, String protection, String classification) {
    }

    /** An edition as a reader sees it. */
    public record Edition(int version, String editionDn, Instant committedAt, Instant effectiveAt, Instant expiresAt, String protection,
            String classification, String sha256, String extractedMeta) {
    }

    private final DataSource ds;

    public PgCatalog(DataSource ds) {
        this.ds = ds;
    }

    /** The node and the nodes directly under it, for administration. */
    public List<ManagedNode> manage(CallNumber under) {
        List<ManagedNode> out = new ArrayList<>();
        query("SELECT n.call_number, n.node_type, n.display_name, "
                + "(SELECT count(*) FROM library_nodes k WHERE k.ltree_path ~ (n.ltree_path::text || '.*{1}')::lquery), "
                + "(SELECT count(*) FROM catalog_cards cc WHERE cc.volume_node_id = n.node_id), "
                + "l.version_num, l.committed_at, l.effective_at, l.expires_at, l.protection, l.classification "
                + "FROM library_nodes n LEFT JOIN LATERAL (SELECT * FROM catalog_cards cc WHERE cc.volume_node_id = n.node_id "
                + "ORDER BY cc.version_num DESC LIMIT 1) l ON TRUE "
                + "WHERE n.ltree_path = ?::ltree OR n.ltree_path ~ (?::text || '.*{1}')::lquery ORDER BY nlevel(n.ltree_path), n.display_name",
                rs -> out.add(new ManagedNode(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getInt(5),
                        (Integer) rs.getObject(6), instant(rs, 7), instant(rs, 8), instant(rs, 9), rs.getString(10), rs.getString(11))),
                under.ltree(), under.ltree());
        return out;
    }

    /** The Libraries, for administration over the whole installation. */
    public List<CallNumber> libraries() {
        List<CallNumber> out = new ArrayList<>();
        query("SELECT ltree_path::text, rdn_types FROM library_nodes WHERE node_type = 'LIBRARY' ORDER BY display_name",
                rs -> out.add(CallNumber.fromLtree(rs.getString(1), Arrays.asList((String[]) ((Array) rs.getArray(2)).getArray()))));
        return out;
    }

    /**
     * A Volume's editions with their extracted metadata: content. A reader sees only the edition visible now (its windows, see
     * {@code reader_edition}); a curator ({@code all}) sees every edition, hidden ones included.
     */
    public List<Edition> editions(CallNumber volume, boolean all) {
        List<Edition> out = new ArrayList<>();
        query("SELECT cc.version_num, cc.edition_dn, cc.committed_at, cc.effective_at, cc.expires_at, cc.protection, cc.classification, cc.sha256, "
                + "cc.extracted_meta::text FROM catalog_cards cc JOIN library_nodes n ON n.node_id = cc.volume_node_id "
                + "WHERE n.ltree_path = ?::ltree AND (? OR cc.card_id = " + ReaderSql.editionNow("n.node_id") + ") ORDER BY cc.version_num", rs -> out.add(new Edition(rs.getInt(1), rs.getString(2), instant(rs, 3),
                instant(rs, 4), instant(rs, 5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9))), volume.ltree(), all);
        return out;
    }

    interface Row {
        void read(ResultSet rs) throws SQLException;
    }

    private void query(String sql, Row row, Object... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    row.read(rs);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the catalogue could not be read: " + e.getMessage(), e);
        }
    }
}
