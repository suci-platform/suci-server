// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.query;

import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Term ids back to terms, in batches, after a query has run (never inside it). */
final class TermDecoder {

    private record Row(short kind, String lexical, String datatype, String lang) {
    }

    private TermDecoder() {
    }

    /** The terms of {@code ids}; {@code known} (synthetic terms of the query) are taken as they are. */
    static Map<Long, Term> decode(Connection c, Set<Long> ids, Map<Long, Term> known) throws SQLException {
        Map<Long, Term> out = new HashMap<>();
        Map<Long, Row> rows = new HashMap<>();
        Set<Long> want = new HashSet<>();
        for (Long id : ids) {
            if (known.containsKey(id)) {
                out.put(id, known.get(id));
            } else {
                want.add(id);
            }
        }
        Set<Long> all = new HashSet<>(want);
        // quoted triples name their parts by id, so a second round may be needed
        while (!want.isEmpty()) {
            fetch(c, want, rows);
            Set<Long> missing = new HashSet<>(want);
            missing.removeAll(rows.keySet());
            if (!missing.isEmpty()) {
                graphIris(c, missing, rows);
                missing.removeAll(rows.keySet());
                if (!missing.isEmpty()) {
                    throw new GraphException(GraphException.Kind.INVALID, "The term dictionary has no term with id " + missing.iterator().next() + ".");
                }
            }
            Set<Long> next = new HashSet<>();
            for (Long id : want) {
                Row r = rows.get(id);
                if (r.kind == 4) {
                    for (String part : r.lexical.split(" ")) {
                        long p = Long.parseLong(part);
                        if (!rows.containsKey(p) && all.add(p)) {
                            next.add(p);
                        }
                    }
                }
            }
            want = next;
        }
        for (Long id : ids) {
            if (!out.containsKey(id)) {
                out.put(id, term(id, rows));
            }
        }
        return out;
    }

    private static void fetch(Connection c, Set<Long> ids, Map<Long, Row> rows) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT t.term_id, t.kind, t.lexical, d.lexical, t.lang FROM rdf_terms t "
                + "LEFT JOIN rdf_terms d ON d.term_id = t.datatype_id WHERE t.term_id = ANY(?)")) {
            ps.setArray(1, c.createArrayOf("bigint", ids.toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.put(rs.getLong(1), new Row(rs.getShort(2), rs.getString(3), rs.getString(4), rs.getString(5)));
                }
            }
        }
    }

    /** A graph bound to a variable whose IRI was loaded without its dictionary entry: found by its computed id (rare; scans rdf_graphs). */
    private static void graphIris(Connection c, Set<Long> ids, Map<Long, Row> rows) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT " + ScopeSql.COMPUTED_IRI_ID + ", g.iri FROM rdf_graphs g WHERE "
                + ScopeSql.COMPUTED_IRI_ID + " = ANY(?)")) {
            ps.setArray(1, c.createArrayOf("bigint", ids.toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.put(rs.getLong(1), new Row((short) 1, rs.getString(2), null, null));
                }
            }
        }
    }

    private static Term term(long id, Map<Long, Row> rows) {
        Row r = rows.get(id);
        return switch (r.kind) {
            case 1 -> new Term.Iri(r.lexical);
            case 2 -> new Term.BlankNode(r.lexical);
            case 3 -> new Term.Literal(r.lexical, new Term.Iri(r.datatype), r.lang);
            case 4 -> {
                String[] p = r.lexical.split(" ");
                Term pr = term(Long.parseLong(p[1]), rows);
                yield new Term.QuotedTriple(term(Long.parseLong(p[0]), rows), (Term.Iri) pr, term(Long.parseLong(p[2]), rows));
            }
            default -> throw new GraphException(GraphException.Kind.INVALID, "The term dictionary has a term of unknown kind " + r.kind + ".");
        };
    }
}
