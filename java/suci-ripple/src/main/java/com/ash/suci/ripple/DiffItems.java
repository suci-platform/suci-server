// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import com.ash.suci.diff.Cause;
import com.ash.suci.diff.DiffItem;
import com.ash.suci.diff.ItemKind;
import com.ash.suci.diff.Ref;
import com.ash.suci.diff.Section;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** Reads a stored diff's items that may ripple ({@link DiffItem#ripples()}) from {@code edition_diff_items}, references only. */
final class DiffItems {

    private DiffItems() {
    }

    /** The diff's CHANGED and REMOVED numbers and triples caused by the document, in section and ordinal order. */
    static List<DiffItem> rippling(Connection c, UUID diff) throws SQLException {
        List<DiffItem> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT section, ordinal, kind, cause, under, a_tier, a_ordinal, a_sha256, a_quad, b_tier, b_ordinal, "
                + "b_sha256, b_quad FROM edition_diff_items WHERE diff_id = ? AND section IN ('NUMBERS', 'TRIPLES') AND cause = 'CONTENT' "
                + "AND kind IN ('CHANGED', 'REMOVED')")) {
            ps.setObject(1, diff);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Section section = Section.valueOf(rs.getString(1));
                    Integer under = (Integer) rs.getObject(5);
                    DiffItem item = new DiffItem(section, rs.getInt(2), ItemKind.valueOf(rs.getString(3)), Cause.valueOf(rs.getString(4)),
                            side(section, rs, 6), side(section, rs, 10), under);
                    if (item.ripples()) {
                        out.add(item);
                    }
                }
            }
        }
        out.sort(Comparator.comparing(DiffItem::section).thenComparingInt(DiffItem::ordinal));
        return out;
    }

    /** One side's reference from its four columns (tier, ordinal, sha256, quad) starting at {@code at}, or null when absent. */
    private static Ref side(Section section, ResultSet rs, int at) throws SQLException {
        Object tier = rs.getObject(at), ordinal = rs.getObject(at + 1);
        String sha = rs.getString(at + 2);
        Array quad = rs.getArray(at + 3);
        return switch (section) {
            case NUMBERS -> tier == null ? null : new Ref.Fact(((Number) tier).intValue(), ((Number) ordinal).intValue());
            case TEXT -> sha == null ? null : new Ref.Passage(((Number) ordinal).intValue(), sha);
            case TRIPLES -> {
                if (quad == null) {
                    yield null;
                }
                Object[] q = (Object[]) quad.getArray();
                yield new Ref.Quad(((Number) q[0]).longValue(), ((Number) q[1]).longValue(), ((Number) q[2]).longValue(), ((Number) q[3]).longValue());
            }
        };
    }
}
