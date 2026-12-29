// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgDirectory;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * A small Library for the Shelves tests: Risk (Credit with A, B, C; Secret with S1) and Ops (Pay with P1). Rita reads Risk but not Secret; Cara
 * curates Risk; Olga reads Ops only; bot is Rita's agent; team is a group Rita is in. Viewers are built here directly, as the API builds them
 * from Authority.
 */
final class ShelfWorld {

    static final CallNumber BANK = CallNumber.parse("o=Bank"), RISK = CallNumber.parse("ou=Risk,o=Bank"), CREDIT = CallNumber.parse("ou=Credit,ou=Risk,o=Bank"),
            SECRET = CallNumber.parse("ou=Secret,ou=Risk,o=Bank"), OPS = CallNumber.parse("ou=Ops,o=Bank"), PAY = CallNumber.parse("ou=Pay,ou=Ops,o=Bank"),
            A = CREDIT.child("cn", "A"), B = CREDIT.child("cn", "B"), C = CREDIT.child("cn", "C"), S1 = SECRET.child("cn", "S1"), P1 = PAY.child("cn", "P1");

    final DataSource ds;

    ShelfWorld(DataSource ds) throws SQLException {
        this.ds = ds;
        PgDirectory dir = new PgDirectory(ds);
        dir.add(BANK, NodeType.LIBRARY, "Bank");
        dir.add(RISK, NodeType.WING, "Risk");
        dir.add(OPS, NodeType.WING, "Ops");
        dir.add(CREDIT, NodeType.STACK, "Credit");
        dir.add(SECRET, NodeType.STACK, "Secret");
        dir.add(PAY, NodeType.STACK, "Pay");
        for (CallNumber v : List.of(A, B, C, S1, P1)) {
            dir.add(v, NodeType.VOLUME, "Doc " + v.rdns().getFirst().value());
        }
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
            st.execute("INSERT INTO principals (principal_id, kind, display_name) VALUES ('cara', 'USER', 'Cara'), ('rita', 'USER', 'Rita'), "
                    + "('olga', 'USER', 'Olga'), ('team', 'GROUP', 'Team'), ('system', 'SERVICE', 'System')");
            st.execute("INSERT INTO principals (principal_id, kind, display_name, sponsor) VALUES ('bot', 'AGENT', 'Bot', 'rita')");
            st.execute("INSERT INTO group_members (group_id, member_id) VALUES ('team', 'rita')");
            st.execute("INSERT INTO key_rings (ring_id, provider, master_ref, scope_path, created_by) VALUES ('r', 'LOCAL', 'k', 'Bank', 'test')");
        }
    }

    static Viewer.Permits all() {
        return (p, n) -> true;
    }

    static Viewer rita() {
        return Viewer.person("rita", NodeScope.of(List.of(RISK), List.of(SECRET)), NodeScope.NONE, false, all());
    }

    static Viewer cara() {
        return Viewer.person("cara", NodeScope.of(List.of(RISK), List.of()), NodeScope.of(List.of(RISK), List.of()), false, all());
    }

    static Viewer olga() {
        return Viewer.person("olga", NodeScope.of(List.of(OPS), List.of()), NodeScope.NONE, false, all());
    }

    static Viewer auditor() {
        return Viewer.person("olga", NodeScope.of(List.of(OPS), List.of()), NodeScope.NONE, true, all());
    }

    /** Rita's agent: its scope is already met with Rita's. */
    static Viewer bot() {
        return new Viewer("bot", true, List.of("rita"), NodeScope.of(List.of(RISK), List.of(SECRET)), NodeScope.NONE, false, all());
    }

    UUID nodeId(CallNumber cn) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT node_id FROM library_nodes WHERE ltree_path = ?::ltree")) {
            ps.setString(1, cn.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getObject(1, UUID.class);
            }
        }
    }

    /** A committed Edition (not yet published): its card id. */
    UUID card(CallNumber vol, int v, String collectedMeta, String classification, boolean envelope) throws SQLException {
        try (Connection c = ds.getConnection()) {
            String key = null;
            if (envelope) {
                key = "k-" + UUID.randomUUID();
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO edition_keys (key_id, ring_id, key_scope, wrapped_key) VALUES (?, 'r', 'EDITION', '\\x00')")) {
                    ps.setString(1, key);
                    ps.executeUpdate();
                }
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, "
                    + "signed_manifest, protection, key_id, lake_format, lake_snapshot_ref, edition_graph_uri, collected_meta, extracted_meta, classification) "
                    + "VALUES (?, ?, ?, repeat('a', 64), '\\x00', 'sk-test', '{}', ?, ?, 'delta', 's', ?, ?::jsonb, ?::jsonb, ?) RETURNING card_id")) {
                ps.setObject(1, nodeId(vol));
                ps.setInt(2, v);
                ps.setString(3, "v=" + v + "," + vol);
                ps.setString(4, envelope ? "ENVELOPE" : "NONE");
                ps.setString(5, key);
                ps.setString(6, "urn:dn:" + vol + "@" + v);
                ps.setString(7, collectedMeta == null ? "{}" : collectedMeta);
                ps.setString(8, collectedMeta == null ? "{}" : collectedMeta);
                ps.setString(9, classification == null ? "INTERNAL" : classification);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getObject(1, UUID.class);
                }
            }
        }
    }

    void event(UUID card, String kind) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO edition_events (card_id, kind, actor) VALUES (?, ?, 'test')")) {
            ps.setObject(1, card);
            ps.setString(2, kind);
            ps.executeUpdate();
        }
    }

    UUID published(CallNumber vol, int v, String meta) throws SQLException {
        UUID card = card(vol, v, meta, null, false);
        event(card, "PUBLISHED");
        return card;
    }

    void exec(String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    long count(String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
