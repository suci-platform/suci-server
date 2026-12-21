// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import javax.sql.DataSource;

/** Finds the card of an Edition by its name. (The first catalogue search was here until Sprint 11.) */
public final class PgCatalogSearch {

    private final DataSource ds;

    public PgCatalogSearch(DataSource ds) {
        this.ds = ds;
    }

    /** The card of an Edition by its name ({@code <Volume>@<n>}). */
    public java.util.Optional<UUID> cardNamed(String editionDn) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT card_id FROM catalog_cards WHERE edition_dn = ?")) {
            ps.setString(1, editionDn);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? java.util.Optional.of(rs.getObject(1, UUID.class)) : java.util.Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("catalogue lookup failed: " + e.getMessage(), e);
        }
    }
}
