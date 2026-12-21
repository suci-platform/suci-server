// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.dock;

import com.ash.suci.app.editions.EditionService;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.dock.extract.Tier1;
import com.ash.suci.dock.graph.EditionGraphBuilder;
import com.ash.suci.dock.graph.EditionProvenance;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.TransactionalGraphWriter;
import com.ash.suci.ontology.OntologyModel;
import com.ash.suci.ontology.ShaclGate;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.persistence.PgEditions;
import com.ash.suci.persistence.PgOntologies;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * The Dock's Sprint 8 steps: which ontologies apply to an Edition ({@code resolve}), whether its front matter conforms to them
 * ({@code validate}), and the graph it writes ({@code graph}). Shared by the Dock's workers and the Hold Shelf's revalidation, so both decide
 * the same way.
 */
public final class Gate {

    /** Why an Edition is held (hold_shelf.reason). */
    public static final String SHACL = "SHACL", UNKNOWN_CLASS = "UNKNOWN_CLASS", UNPARSEABLE = "UNPARSEABLE";

    /** An ontology Edition that applies, and the node whose binding it is. */
    public record Binding(String ontologyIri, String versionIri, String version, String from) {
        Map<String, Object> json() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ontologyIri", ontologyIri);
            m.put("versionIri", versionIri);
            m.put("version", version);
            m.put("from", from);
            return m;
        }
    }

    /** The outcome of validating: the bindings used, the data graph, the report, and why it fails (null: it passes). */
    public record Checked(List<Binding> bindings, EditionGraphBuilder.Built graph, ShaclGate.Result result, String failure) {
        public boolean passed() {
            return failure == null;
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PgOntologies ontologies;
    private final ShaclGate shacl;
    private final PgDock dock;
    private final Supplier<TransactionalGraphWriter> writer;
    private final java.util.function.Function<CallNumber, PgOntologies.View> bindingsNow;

    /** {@code bindingsNow}: the bindings at a node now (the epoch cache, Sprint 10); as-of questions go to {@code ontologies}. */
    public Gate(PgOntologies ontologies, ShaclGate shacl, PgDock dock, Supplier<TransactionalGraphWriter> writer,
            java.util.function.Function<CallNumber, PgOntologies.View> bindingsNow) {
        this.ontologies = ontologies;
        this.bindingsNow = bindingsNow;
        this.shacl = shacl;
        this.dock = dock;
        this.writer = writer;
    }

    /** The graph store's writer, opened on first use. */
    public TransactionalGraphWriter writer() {
        return writer.get();
    }

    /** The effective bindings at a Volume as they stood at {@code at} (valid and known then); null: now. */
    public List<Binding> resolve(CallNumber volume, Instant at) {
        PgOntologies.View v = at == null ? bindingsNow.apply(volume) : ontologies.view(volume, new AsOf(at, at));
        List<Binding> out = new ArrayList<>();
        for (PgOntologies.Binding b : v.effective()) {
            String version = ontologies.edition(b.versionIri()).map(PgOntologies.Edition::version).orElse(null);
            out.add(new Binding(b.ontologyIri(), b.versionIri(), version, b.from().toString()));
        }
        out.sort(Comparator.comparing(Binding::ontologyIri));
        return out;
    }

    /** The resolve step's detail: {@code {ontologies:[{ontologyIri, versionIri, version, from}]}}. */
    public static String resolveDetail(List<Binding> bindings) {
        return DockService.json(Map.of("ontologies", bindings.stream().map(Binding::json).toList()));
    }

    public static String bindingsJson(List<Binding> bindings) {
        return DockService.json(bindings.stream().map(Binding::json).toList());
    }

    /** The bindings a step recorded ({@code ontologies} in its detail). */
    public static List<Binding> bindingsOf(String detailJson) {
        List<Binding> out = new ArrayList<>();
        for (JsonNode b : DockService.parse(detailJson).path("ontologies")) {
            out.add(new Binding(b.path("ontologyIri").asText(), b.path("versionIri").asText(), b.path("version").isNull() ? null
                    : b.path("version").asText(null), b.path("from").asText(null)));
        }
        return out;
    }

    /** Validates an Edition against these bindings. */
    public Checked check(PgEditions.Card card, List<Binding> bindings) {
        Map<String, Object> frontMatter = new TreeMap<>();
        for (PgDock.Extraction e : dock.extractions(card.cardId())) {
            if (e.tier() == 1 && "FRONTMATTER".equals(e.kind())) {
                frontMatter.put(e.label(), plain(e.valueJson()));
            }
        }
        List<OntologyModel> models = bindings.stream().map(b -> shacl.model(b.versionIri())).toList();
        EditionGraphBuilder.Built built = EditionGraphBuilder.build(card.editionGraphUri(), frontMatter, models);
        List<String> versions = bindings.stream().map(Binding::versionIri).toList();
        if (bindings.isEmpty()) {                                         // nothing applies here: nothing to check
            return new Checked(bindings, built, shacl.validate(built.quads(), List.of()), null);
        }
        String unreadable = dock.stepDetail(card.cardId(), "extract").map(d -> {
            for (JsonNode w : DockService.parse(d).path("warnings")) {
                if (w.asText().startsWith("the front matter")) {
                    return w.asText();
                }
            }
            return null;
        }).orElse(null);
        if (unreadable != null) {
            return new Checked(bindings, built, ShaclGate.unparseable(card.editionGraphUri(), unreadable, versions), UNPARSEABLE);
        }
        if (built.typed() == EditionGraphBuilder.Typed.UNKNOWN_CLASS) {
            return new Checked(bindings, built, ShaclGate.unknownClass(card.editionGraphUri(), built.typeGiven(), versions), UNKNOWN_CLASS);
        }
        ShaclGate.Result r = shacl.validate(built.quads(), models);
        return new Checked(bindings, built, r, r.conforms() ? null : SHACL);
    }

    /** The validate step's detail when it passes. */
    public static String validateDetail(Checked k) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("conforms", true);
        m.put("ontologies", k.bindings().stream().map(Binding::json).toList());
        m.put("class", k.graph().classIri());
        m.put("graphSha256", k.graph().graphSha256());
        m.put("reportSha256", k.result().reportSha256());
        return DockService.json(m);
    }

    /** The graph step's change: the Edition graph (its data, as validated, and its provenance), created once. */
    public GraphChange.CreateGraph graph(PgEditions.Card card, String acquiredBy, String validateDetailJson) {
        JsonNode vd = DockService.parse(validateDetailJson);
        List<Binding> bindings = bindingsOf(validateDetailJson);
        Map<String, Object> frontMatter = new TreeMap<>();
        for (PgDock.Extraction e : dock.extractions(card.cardId())) {
            if (e.tier() == 1 && "FRONTMATTER".equals(e.kind())) {
                frontMatter.put(e.label(), plain(e.valueJson()));
            }
        }
        List<OntologyModel> models = bindings.stream().map(b -> shacl.model(b.versionIri())).toList();
        EditionGraphBuilder.Built built = EditionGraphBuilder.build(card.editionGraphUri(), frontMatter, models);
        boolean conforms = vd.path("conforms").asBoolean(false);           // a released Edition conforms to nothing
        String dn = card.editionDn();
        String previous = card.version() > 1 ? EditionService.graphUri(dn.substring(0, dn.lastIndexOf('@') + 1) + (card.version() - 1)) : null;
        List<Quad> prov = EditionProvenance.build(new EditionProvenance.Facts(card.cardId(), card.editionGraphUri(), previous, card.committedAt(),
                acquiredBy, card.sha256(), conforms ? bindings.stream().map(Binding::versionIri).sorted().toList() : List.of(), extractor(card)));
        List<Quad> all = new ArrayList<>(built.quads());
        all.addAll(prov);
        return new GraphChange.CreateGraph("edition-graph:" + card.cardId(), new Term.Iri(card.editionGraphUri()), GraphTier.EDITION,
                EditionGraphBuilder.sorted(all));
    }

    /** What read the Edition's text, as its extract step recorded it (only a reader other than the text one is recorded). */
    private String extractor(PgEditions.Card card) {
        return dock.stepDetail(card.cardId(), "extract").map(d -> DockService.parse(d).path("extractor").asText("")).filter(e -> !e.isEmpty())
                .orElse("tier1/" + Tier1.VERSION);
    }

    private static Object plain(String json) {
        try {
            return JSON.readValue(json, Object.class);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("an extraction is not JSON: " + e.getMessage(), e);
        }
    }
}
