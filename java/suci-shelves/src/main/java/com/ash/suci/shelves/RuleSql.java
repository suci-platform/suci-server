// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import com.ash.suci.graph.model.TermIds;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Compiles a {@link ShelfRule} into one SQL condition over one card ({@code catalog_cards}) at a time: the matcher, the backfill, the preview
 * and the differential oracle all run this one text, so the rule has one meaning. Values are bind parameters, never text in the SQL.
 *
 * <p>Locality holds by construction: each atom reads the card's own row, its Tier 1 and 2 facts, its own Edition graph and its own validation
 * record, and an {@code under} reads the Directory; nothing reads another document, a Domain KG, a search or {@code reader_edition}. Every atom
 * is wrapped so it is true or false, never NULL, which keeps {@code not} exact.
 */
public final class RuleSql {

    private static final Pattern ALIAS = Pattern.compile("[a-z_][a-z0-9_]{0,30}");
    private static final String C = "\u0000c";
    private static final String RDF_TYPE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";

    private RuleSql() {
    }

    /** One bind parameter: {@code text}, {@code numeric}, {@code text[]}, {@code uuid[]} or {@code numeric[]}. */
    record Param(String type, Object value) {
    }

    /**
     * A compiled rule.
     *
     * @param roots       the node ids of the first top-level {@code under}: {@code shelf_rule_roots}, and the read-time check
     * @param nodes       every node an {@code under} names (for the author's and a grantee's visibility checks)
     * @param compiledFor the ontology Editions the type atoms were expanded against, sorted
     */
    public record Compiled(String template, List<Object> params, List<UUID> roots, List<UUID> nodes, List<String> compiledFor) {

        public Compiled {
            params = List.copyOf(params);
            roots = List.copyOf(roots);
            nodes = List.copyOf(nodes);
            compiledFor = List.copyOf(compiledFor);
        }

        /** The condition over the card alias {@code card} (a {@code catalog_cards} row), with {@code ?} for each parameter in order. */
        public String sql(String card) {
            if (!ALIAS.matcher(card).matches()) {
                throw new IllegalArgumentException("not an alias: " + card);
            }
            return template.replace(C, card);
        }

        /** Binds the parameters from position {@code first}; returns the next free position. */
        public int bind(PreparedStatement ps, int first) throws SQLException {
            Connection c = ps.getConnection();
            int i = first;
            for (Object o : params) {
                Param p = (Param) o;
                switch (p.type()) {
                    case "text" -> ps.setString(i, (String) p.value());
                    case "numeric" -> ps.setBigDecimal(i, (BigDecimal) p.value());
                    case "text[]" -> ps.setArray(i, c.createArrayOf("text", (String[]) p.value()));
                    case "uuid[]" -> ps.setArray(i, c.createArrayOf("uuid", (UUID[]) p.value()));
                    case "numeric[]" -> ps.setArray(i, c.createArrayOf("numeric", (BigDecimal[]) p.value()));
                    default -> throw new IllegalStateException(p.type());
                }
                i++;
            }
            return i;
        }
    }

    /**
     * Compiles a rule whose {@code under} nodes are all resolved to ids.
     *
     * @param pinned the ontology Editions to expand type atoms against (a version's {@code compiled_for}); empty for a new rule
     */
    public static Compiled compile(ShelfRule rule, TypeExpander types, List<String> pinned) {
        List<Object> params = new ArrayList<>();
        TreeSet<String> editions = new TreeSet<>();
        String sql = atom(rule, types, pinned == null ? List.of() : pinned, params, editions);
        List<ShelfRule.Under> top = ShelfRule.topUnder(rule);
        if (top.isEmpty()) {
            throw ShelfException.invalid("A rule needs an under at its top level.");
        }
        List<UUID> roots = top.getFirst().nodes().stream().map(n -> Objects.requireNonNull(n.id(), "an under node was not resolved")).distinct().toList();
        return new Compiled(sql, params, roots, ShelfRule.nodeIds(rule), List.copyOf(editions));
    }

    private static String atom(ShelfRule r, TypeExpander types, List<String> pinned, List<Object> params, TreeSet<String> editions) {
        return switch (r) {
            case ShelfRule.And a -> join(a.all(), " AND ", types, pinned, params, editions);
            case ShelfRule.Or o -> join(o.any(), " OR ", types, pinned, params, editions);
            case ShelfRule.Not n -> "(NOT " + atom(n.rule(), types, pinned, params, editions) + ")";
            case ShelfRule.Under u -> {
                params.add(new Param("uuid[]", u.nodes().stream().map(x -> Objects.requireNonNull(x.id(), "an under node was not resolved"))
                        .distinct().toArray(UUID[]::new)));
                yield safe("EXISTS (SELECT 1 FROM library_nodes rv JOIN library_nodes rr ON rv.ltree_path <@ rr.ltree_path WHERE rv.node_id = " + C
                        + ".volume_node_id AND rr.node_id = ANY (?::uuid[]))");
            }
            case ShelfRule.Meta m -> meta(m, params);
            case ShelfRule.Classification c -> {
                params.add(new Param("text[]", c.values().toArray(String[]::new)));
                yield safe(C + ".classification = ANY (?::text[])");
            }
            case ShelfRule.Fact f -> fact(f, params);
            case ShelfRule.Type t -> {
                TypeExpander.Expansion x = types.expand(t.classIri(), pinned);
                if (x.classes().isEmpty()) {
                    throw ShelfException.invalid("No ontology declares the class " + t.classIri() + ".");
                }
                editions.addAll(x.editions());
                params.add(new Param("text", hash(RDF_TYPE)));
                params.add(new Param("text[]", x.classes().stream().sorted().map(RuleSql::hash).toArray(String[]::new)));
                yield safe("EXISTS (SELECT 1 FROM rdf_graphs rg JOIN rdf_quads rq ON rq.g = rg.graph_id AND rq.tx_to IS NULL WHERE rg.card_id = " + C
                        + ".card_id AND rg.tier = 'EDITION' AND rg.dropped_at IS NULL AND rq.p = (SELECT t.term_id FROM rdf_terms t WHERE t.term_hash = "
                        + "decode(?, 'hex')) AND rq.o IN (SELECT t.term_id FROM rdf_terms t WHERE t.term_hash IN (SELECT decode(h, 'hex') FROM unnest(?::text[]) h)))");
            }
            case ShelfRule.ValidatedAgainst v -> {
                params.add(new Param("text", v.ontologyIri()));
                params.add(new Param("text", v.ontologyIri()));
                yield safe("EXISTS (SELECT 1 FROM saga_steps rs WHERE rs.card_id = " + C + ".card_id AND rs.step = 'validate' AND rs.detail @> '{\"conforms\": true}' "
                        + "AND (rs.detail -> 'ontologies' @> jsonb_build_array(jsonb_build_object('ontologyIri', ?::text)) "
                        + "OR rs.detail -> 'ontologies' @> jsonb_build_array(jsonb_build_object('versionIri', ?::text))))");
            }
            case ShelfRule.EffectiveBetween b -> {
                List<String> parts = new ArrayList<>();
                if (b.from() != null) {
                    params.add(new Param("text", b.from().toString()));
                    parts.add("COALESCE(" + C + ".effective_at, " + C + ".committed_at) >= ?::timestamptz");
                }
                if (b.to() != null) {
                    params.add(new Param("text", b.to().toString()));
                    parts.add("COALESCE(" + C + ".effective_at, " + C + ".committed_at) < ?::timestamptz");
                }
                yield safe(String.join(" AND ", parts));
            }
        };
    }

    private static String join(List<ShelfRule> kids, String op, TypeExpander types, List<String> pinned, List<Object> params, TreeSet<String> editions) {
        List<String> parts = new ArrayList<>();
        for (ShelfRule k : kids) {
            parts.add(atom(k, types, pinned, params, editions));
        }
        return "(" + String.join(op, parts) + ")";
    }

    private static String meta(ShelfRule.Meta m, List<Object> params) {
        String doc = C + (m.source().equals("collected") ? ".collected_meta" : ".extracted_meta");
        // an ENVELOPE Edition's extracted keys are read from its sealed text: a rule never sees them
        String guard = m.source().equals("extracted") ? C + ".protection <> 'ENVELOPE' AND " : "";
        String key = "?";
        String cond = switch (m.op()) {
            case "exists" -> {
                params.add(new Param("text", m.key()));
                yield "(" + doc + " -> " + key + ") IS NOT NULL";
            }
            case "eq" -> {
                params.add(new Param("text", m.key()));
                params.add(new Param("text", json(m.values().getFirst())));
                yield "(" + doc + " -> " + key + ") = ?::jsonb";
            }
            case "in" -> {
                params.add(new Param("text", m.key()));
                params.add(new Param("text[]", m.values().stream().map(RuleSql::json).toArray(String[]::new)));
                yield "(" + doc + " -> " + key + ") = ANY (?::text[]::jsonb[])";
            }
            case "prefix" -> {
                params.add(new Param("text", m.key()));
                params.add(new Param("text", m.key()));
                params.add(new Param("text", (String) m.values().getFirst()));
                yield "jsonb_typeof(" + doc + " -> ?) = 'string' AND starts_with(" + doc + " ->> ?, ?)";
            }
            case "lt", "gt" -> {
                String cmp = m.op().equals("lt") ? " < " : " > ";
                Object v = m.values().getFirst();
                params.add(new Param("text", m.key()));
                params.add(new Param("text", m.key()));
                if (v instanceof BigDecimal b) {
                    params.add(new Param("numeric", b));
                    yield "jsonb_typeof(" + doc + " -> ?) = 'number' AND (" + doc + " ->> ?)::numeric" + cmp + "?";
                }
                params.add(new Param("text", (String) v));
                yield "jsonb_typeof(" + doc + " -> ?) = 'string' AND (" + doc + " ->> ?) COLLATE \"C\"" + cmp + "?::text COLLATE \"C\"";
            }
            default -> throw new IllegalStateException(m.op());
        };
        return safe(guard + cond);
    }

    private static String fact(ShelfRule.Fact f, List<Object> params) {
        StringBuilder sb = new StringBuilder("EXISTS (SELECT 1 FROM facts rf WHERE rf.card_id = " + C + ".card_id AND rf.tier IN (1, 2)");
        if (f.concept() != null) {
            params.add(new Param("text", f.concept()));
            sb.append(" AND rf.concept_iri = ?");
        }
        if (f.kind() != null) {
            params.add(new Param("text", f.kind()));
            sb.append(" AND rf.kind = ?");
        }
        if (f.currency() != null) {
            params.add(new Param("text", f.currency()));
            sb.append(" AND rf.currency = ?");
        }
        switch (f.op()) {
            case "exists" -> {
            }
            case "eq" -> {
                params.add(new Param("numeric", f.values().getFirst()));
                sb.append(" AND rf.value = ?");
            }
            case "lt" -> {
                params.add(new Param("numeric", f.values().getFirst()));
                sb.append(" AND rf.value < ?");
            }
            case "gt" -> {
                params.add(new Param("numeric", f.values().getFirst()));
                sb.append(" AND rf.value > ?");
            }
            case "in" -> {
                params.add(new Param("numeric[]", f.values().toArray(BigDecimal[]::new)));
                sb.append(" AND rf.value = ANY (?::numeric[])");
            }
            default -> throw new IllegalStateException(f.op());
        }
        return safe(sb.append(")").toString());
    }

    private static String safe(String cond) {
        return "COALESCE((" + cond + "), FALSE)";
    }

    private static String json(Object o) {
        return switch (o) {
            case String s -> {
                try {
                    yield ShelfRule.JSON.writeValueAsString(s);
                } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                    throw new IllegalStateException(e);
                }
            }
            case BigDecimal b -> b.toPlainString();
            case Boolean b -> b.toString();
            default -> throw new IllegalStateException("not a scalar");
        };
    }

    /** An IRI's {@code term_hash}, in hex, as {@code TermIds} computes it for the dictionary. */
    static String hash(String iri) {
        byte[] d = TermIds.digest(TermIds.canonical(TermIds.IRI, iri, null, null));
        return HexFormat.of().formatHex(Arrays.copyOf(d, TermIds.HASH_BYTES));
    }
}
