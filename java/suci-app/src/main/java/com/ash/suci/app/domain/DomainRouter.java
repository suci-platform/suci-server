// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.domain;

import com.ash.suci.dock.graph.NQuads;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.ontology.OntologyModel;
import com.ash.suci.ontology.ShaclGate;
import com.ash.suci.persistence.PgEditions;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.sql.DataSource;

/**
 * The Dock's {@code route} step (Sprint 9, §1): an Edition's slices of the Domain KGs. For each KG defined at the Edition's Volume or above
 * it that routes an ontology the Edition was validated against, the slice {@code urn:kg:<slug>/<cardId>} holds the Edition graph's
 * statements in that ontology's namespace (a predicate it declares) and the {@code rdf:type} statements naming its classes. A slice is a
 * subset of the Edition graph, so it never says more than the document; it is admitted to a reader exactly as the Edition graph is (its card
 * is derived in the database from its IRI), so supersession, holds, windows and shredding need no retraction step.
 *
 * <p>Which KGs and routes apply is decided as of the Edition's {@code committed_at}, as the bindings are (never "now"), so a retried step
 * decides the same. The output is deterministic: the statements are sorted, and {@code sliceSha256} is the SHA-256 of their N-Triples
 * lines. The graph name (it carries the card id) is left out, so the hash depends only on the statements; they name the Edition, so two
 * Editions never share a hash, and the same Edition routed again always gives the same one.
 *
 * <p>A slice is refused, and not written, when one of its subjects is neither the Edition's IRI nor inside it ({@code <edition>#…}): a
 * document may say things about itself and what it names inside itself, never assert facts about other resources into a shared KG. The
 * refusal is logged as a warning, counted ({@code suci.dock.route.refused}) and recorded in the step's detail by count and hash only: the
 * detail outlives a shred (it is copied into the acquisition's events), so it never holds a subject's IRI or any other text of the document.
 */
public final class DomainRouter {

    static final String RDF_TYPE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";
    private static final ObjectMapper JSON = new ObjectMapper();

    /** The changes to write (one CreateGraph per slice) and the step's detail. */
    public record Routed(List<GraphChange> changes, String detailJson) {
    }

    /** A KG that routes at least one of the Edition's validated ontologies, with the ontologies it routes (sorted). */
    record Kg(String slug, String iri, List<String> ontologies) {
    }

    private static final System.Logger LOG = System.getLogger(DomainRouter.class.getName());

    private final DataSource ds;
    private final ShaclGate shacl;
    private final io.micrometer.core.instrument.MeterRegistry meters;

    /** @param meters where refused slices are counted; null: not counted */
    public DomainRouter(DataSource ds, ShaclGate shacl, io.micrometer.core.instrument.MeterRegistry meters) {
        this.ds = ds;
        this.shacl = shacl;
        this.meters = meters;
    }

    /**
     * The slices of an Edition. {@code validateDetailJson}: the validate step's detail (its {@code ontologies} count only when it
     * {@code conforms}: an Edition released off the Hold Shelf was validated against nothing); {@code edition}: the Edition graph as the
     * graph step wrote it.
     */
    public Routed route(PgEditions.Card card, String validateDetailJson, GraphChange.CreateGraph edition) {
        Map<String, String> versions = validated(validateDetailJson);
        List<Kg> kgs;
        try {
            kgs = versions.isEmpty() ? List.of() : kgs(card, versions.keySet());
        } catch (SQLException e) {
            throw new IllegalStateException("The Domain KG routes could not be read: " + e.getMessage(), e);
        }
        String editionIri = edition.graph().value();
        List<GraphChange> changes = new ArrayList<>();
        List<Map<String, Object>> slices = new ArrayList<>();
        List<Map<String, Object>> refused = new ArrayList<>();
        for (Kg kg : kgs) {
            List<OntologyModel> models = kg.ontologies().stream().map(o -> shacl.model(versions.get(o))).toList();
            Term.Iri graph = new Term.Iri(kg.iri() + "/" + card.cardId());
            List<Quad> quads = slice(edition.quads(), models, graph);
            if (quads.isEmpty()) {
                continue;                                    // nothing of these ontologies in the document: no empty slice
            }
            Map<String, Object> s = new TreeMap<>();
            s.put("kg", kg.iri());
            s.put("ontologies", kg.ontologies());
            List<String> outside = outside(quads, editionIri);
            if (!outside.isEmpty()) {
                s.put("refusedSubjects", outside.size());
                s.put("refusedSubjectSha256", sha256Lines(outside));
                refused.add(s);
                LOG.log(System.Logger.Level.WARNING, "Receiving Dock: the slice of {0} for card {1} was refused: {2} of its subjects are neither "
                        + "the Edition nor inside it.", kg.iri(), card.cardId(), outside.size());
                if (meters != null) {
                    meters.counter("suci.dock.route.refused", "kg", kg.slug()).increment();
                }
                continue;
            }
            s.put("graph", graph.value());
            s.put("quads", quads.size());
            s.put("sliceSha256", sliceSha256(quads));
            slices.add(s);
            changes.add(new GraphChange.CreateGraph("domain-slice:" + kg.slug() + ":" + card.cardId(), graph, GraphTier.DOMAIN, quads));
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("slices", slices);
        detail.put("refusedSlices", refused.size());
        if (!refused.isEmpty()) {
            detail.put("refused", refused);
        }
        return new Routed(List.copyOf(changes), json(detail));
    }

    /** The statements of {@code edition} in these ontologies' namespaces, put in {@code graph}, sorted and without duplicates. */
    static List<Quad> slice(List<Quad> edition, List<OntologyModel> models, Term.Iri graph) {
        TreeMap<String, Quad> out = new TreeMap<>();
        for (Quad q : edition) {
            String p = q.predicate() instanceof Term.Iri i ? i.value() : null;
            boolean in = p != null && models.stream().anyMatch(m -> m.declares(p));
            if (!in && RDF_TYPE.equals(p) && q.object() instanceof Term.Iri c) {
                in = models.stream().anyMatch(m -> m.classNamed(OntologyModel.localName(c.value())).filter(c.value()::equals).isPresent());
            }
            if (in) {
                Quad s = new Quad(graph, q.subject(), q.predicate(), q.object());
                out.putIfAbsent(NQuads.line(s), s);
            }
        }
        return List.copyOf(out.values());
    }

    /** The distinct subjects (as N-Triples terms) that are neither the Edition nor inside it, sorted; empty when there are none. */
    static List<String> outside(List<Quad> quads, String editionIri) {
        TreeSet<String> out = new TreeSet<>();
        for (Quad q : quads) {
            if (!(q.subject() instanceof Term.Iri s) || !(s.value().equals(editionIri) || s.value().startsWith(editionIri + "#"))) {
                String l = NQuads.line(q);
                out.add(l.substring(0, l.indexOf(' ')));
            }
        }
        return List.copyOf(out);
    }

    /** SHA-256 over the slice's statements as sorted N-Triples lines (the graph name left out). */
    static String sliceSha256(List<Quad> quads) {
        TreeSet<String> lines = new TreeSet<>();
        for (Quad q : quads) {
            String l = NQuads.line(q);
            String g = " <" + q.graph().value() + "> .";
            lines.add(l.substring(0, l.length() - g.length()) + " .");
        }
        return sha256Lines(lines);
    }

    /** SHA-256 over these lines, in the order given, each ended by a newline. */
    static String sha256Lines(java.util.Collection<String> lines) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            for (String l : lines) {
                d.update((l + "\n").getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(d.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Ontology IRI to the version validated, from the validate step's detail; empty unless the Edition conformed. */
    static Map<String, String> validated(String validateDetailJson) {
        Map<String, String> out = new TreeMap<>();
        if (validateDetailJson == null) {
            return out;
        }
        JsonNode d;
        try {
            d = JSON.readTree(validateDetailJson);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("the validate step's detail is not JSON", e);
        }
        if (!d.path("conforms").asBoolean(false)) {
            return out;
        }
        for (JsonNode b : d.path("ontologies")) {
            if (b.hasNonNull("ontologyIri") && b.hasNonNull("versionIri")) {
                out.put(b.get("ontologyIri").asText(), b.get("versionIri").asText());
            }
        }
        return out;
    }

    /**
     * The KGs defined at the Volume or above it, as of the Edition's commit and still defined now (a slice is only ever written into a
     * current KG), with the routes they had then among these ontologies.
     */
    private List<Kg> kgs(PgEditions.Card card, java.util.Set<String> ontologies) throws SQLException {
        Map<String, Kg> out = new TreeMap<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT k.slug, k.iri, r.ontology_iri FROM domain_kgs k "
                + "JOIN library_nodes n ON n.node_id = k.node_id JOIN domain_routes r ON r.kg_id = k.kg_id "
                + "WHERE n.ltree_path @> ?::ltree AND k.tx_to IS NULL AND k.tx_from <= ? AND r.tx_from <= ? AND (r.tx_to IS NULL OR r.tx_to > ?) "
                + "AND r.ontology_iri = ANY(?) ORDER BY k.slug, r.ontology_iri")) {
            Timestamp at = Timestamp.from(card.committedAt());
            ps.setString(1, card.volume().ltree());
            ps.setTimestamp(2, at);
            ps.setTimestamp(3, at);
            ps.setTimestamp(4, at);
            ps.setArray(5, c.createArrayOf("text", ontologies.toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String slug = rs.getString(1);
                    String iri = rs.getString(2);
                    out.computeIfAbsent(slug, s -> new Kg(s, iri, new ArrayList<>())).ontologies().add(rs.getString(3));
                }
            }
        }
        return out.values().stream().map(k -> new Kg(k.slug(), k.iri(), List.copyOf(k.ontologies()))).toList();
    }

    private static String json(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
