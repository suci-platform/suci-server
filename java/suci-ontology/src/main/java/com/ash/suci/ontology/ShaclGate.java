// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ontology;

import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.out.NodeFmtLib;
import org.apache.jena.shacl.ShaclValidator;
import org.apache.jena.shacl.ValidationReport;
import org.apache.jena.shacl.validation.ReportEntry;
import org.apache.jena.sparql.graph.GraphFactory;
import org.apache.jena.sparql.path.P_Link;
import org.apache.jena.vocabulary.RDF;

/**
 * The Dock's gate (Sprint 8): validates an Edition's data graph against the SHACL shapes of every ontology bound where it lives. Each bound
 * ontology is checked on its own slice of the data (its own properties, {@code rdf:type}, and the front-matter keys no bound ontology
 * declares, so its closed shapes refuse them) together with its own {@code rdfs:subClassOf} closure; the Edition conforms only if it
 * conforms to every one. SHACL Core only. Compiled shapes are cached per {@code versionIri} (an ontology Edition never changes).
 *
 * <p>The report is canonical: its results sorted by focus node, path, component and value, written the same way every time (no blank-node
 * labels, no wall-clock time), so the same Edition against the same Editions of its ontologies always gives the same SHA-256.
 */
public final class ShaclGate {

    /** Sūci's own vocabulary (provenance, the report's extras). */
    public static final String SUCI = "urn:suci:vocab:";
    /** Front-matter keys no bound ontology declares. */
    public static final String FM = "urn:suci:fm:";
    private static final String SH = "http://www.w3.org/ns/shacl#";

    /** An ontology Edition's texts, as the store keeps them. */
    public record Source(String ontologyIri, String owl, String shacl) {
    }

    /** The outcome: whether it conforms, how many results, the canonical report (Turtle) and its SHA-256, the Editions checked against. */
    public record Result(boolean conforms, int violations, String reportTtl, String reportSha256, List<String> versionIris) {
    }

    private record Entry(String focus, String path, String component, String value, String severity, String message, String shapes) {
    }

    private static final Comparator<Entry> ORDER = Comparator.comparing(Entry::focus).thenComparing(Entry::path).thenComparing(Entry::component)
            .thenComparing(Entry::value).thenComparing(Entry::shapes).thenComparing(Entry::severity).thenComparing(Entry::message);

    private final Function<String, Source> sources;
    private final Map<String, OntologyModel> cache;

    /** {@code sources}: an ontology Edition's texts by {@code versionIri}; {@code maxCached}: compiled Editions kept. */
    public ShaclGate(Function<String, Source> sources, int maxCached) {
        this.sources = sources;
        this.cache = new LinkedHashMap<>(16, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<String, OntologyModel> eldest) {
                return size() > maxCached;
            }
        };
    }

    /** The compiled Edition (cached). */
    public OntologyModel model(String versionIri) {
        synchronized (cache) {
            OntologyModel m = cache.get(versionIri);
            if (m != null) {
                return m;
            }
        }
        Source s = sources.apply(versionIri);
        if (s == null) {
            throw new IllegalStateException("there is no ontology Edition " + versionIri);
        }
        OntologyModel m = OntologyModel.compile(s.ontologyIri(), versionIri, s.owl(), s.shacl());
        synchronized (cache) {
            cache.putIfAbsent(versionIri, m);
            return cache.get(versionIri);
        }
    }

    /** Validates the data (an Edition's graph, no blank nodes) against every bound ontology, each on its own slice. */
    public Result validate(List<Quad> data, List<OntologyModel> bound) {
        List<Entry> entries = new ArrayList<>();
        for (OntologyModel m : bound) {
            Graph g = GraphFactory.createDefaultGraph();
            for (Quad q : data) {
                String p = q.predicate().value();
                if (p.equals(RDF.type.getURI()) || p.startsWith(FM) || m.declares(p)) {
                    g.add(Triple.create(node(q.subject()), NodeFactory.createURI(p), node(q.object())));
                }
            }
            m.subClassClosure().forEach(g::add);
            ValidationReport r = ShaclValidator.get().validate(m.shapes(), g);
            for (ReportEntry e : r.getEntries()) {
                entries.add(new Entry(nt(e.focusNode()), path(e), nt(e.sourceConstraintComponent()), nt(e.value()),
                        e.severity() == null ? "" : nt(e.severity().level()), message(e.message()), m.versionIri()));
            }
        }
        return result(entries, bound.stream().map(OntologyModel::versionIri).toList());
    }

    /** The Edition names a class (or none it can name) that no bound ontology declares: one result, on {@code rdf:type}. */
    public static Result unknownClass(String edition, String given, List<String> versionIris) {
        return result(List.of(new Entry(nt(NodeFactory.createURI(edition)), nt(RDF.type.asNode()), "<" + SUCI + "UnknownClassConstraintComponent>",
                given == null ? "" : nt(NodeFactory.createLiteralString(given)), "<" + SH + "Violation>",
                "the class " + (given == null ? "given" : "'" + given + "'") + " is declared by no ontology bound here", "")), versionIris);
    }

    /** The Edition's front matter cannot be read, so nothing can be checked. */
    public static Result unparseable(String edition, String why, List<String> versionIris) {
        return result(List.of(new Entry(nt(NodeFactory.createURI(edition)), "", "<" + SUCI + "UnparseableFrontMatterConstraintComponent>", "",
                "<" + SH + "Violation>", why, "")), versionIris);
    }

    private static Result result(List<Entry> entries, List<String> versionIris) {
        List<Entry> sorted = new ArrayList<>(entries);
        sorted.sort(ORDER);
        List<String> po = new ArrayList<>();
        po.add("a sh:ValidationReport");
        po.add("sh:conforms " + sorted.isEmpty());
        for (String v : versionIris.stream().sorted().toList()) {
            po.add("<" + SUCI + "validatedAgainst> <" + v + ">");
        }
        if (!sorted.isEmpty()) {
            List<String> results = new ArrayList<>();
            for (Entry e : sorted) {
                List<String> r = new ArrayList<>();
                r.add("sh:focusNode " + e.focus());
                if (!e.path().isEmpty()) {
                    r.add("sh:resultPath " + e.path());
                }
                if (!e.value().isEmpty()) {
                    r.add("sh:value " + e.value());
                }
                r.add("sh:sourceConstraintComponent " + e.component());
                if (!e.shapes().isEmpty()) {
                    r.add("<" + SUCI + "shapesGraph> <" + e.shapes() + ">");
                }
                r.add("sh:resultSeverity " + e.severity());
                r.add("sh:resultMessage " + nt(NodeFactory.createLiteralString(e.message())));
                results.add("[\n\t\t" + String.join(" ;\n\t\t", r) + "\n\t]");
            }
            po.add("sh:result " + String.join(" , ", results));
        }
        String ttl = "@prefix sh: <" + SH + "> .\n[] " + String.join(" ;\n\t", po) + " .\n";
        return new Result(sorted.isEmpty(), sorted.size(), ttl, OntologyBundle.sha256(ttl.getBytes(StandardCharsets.UTF_8)), List.copyOf(versionIris));
    }

    private static String path(ReportEntry e) {
        if (e.resultPath() == null) {
            return "";
        }
        if (e.resultPath() instanceof P_Link link) {
            return nt(link.getNode());
        }
        return nt(NodeFactory.createLiteralString(e.resultPath().toString()));
    }

    /** Jena's message, without blank-node labels (they differ from one parse of the shapes to the next). */
    private static String message(String m) {
        return m == null ? "" : m.replaceAll("_:[A-Za-z0-9_-]+", "_:b").replaceAll("\\s+", " ").strip();
    }

    private static String nt(Node n) {
        if (n == null) {
            return "";
        }
        if (n.isBlank()) {
            return "[]";
        }
        return NodeFmtLib.strNT(n);
    }

    static Node node(Term t) {
        return switch (t) {
            case Term.Iri i -> NodeFactory.createURI(i.value());
            case Term.Literal l -> l.lang() != null ? NodeFactory.createLiteralLang(l.lexical(), l.lang())
                    : NodeFactory.createLiteralDT(l.lexical(), org.apache.jena.datatypes.TypeMapper.getInstance().getSafeTypeByName(l.datatype().value()));
            case Term.BlankNode b -> NodeFactory.createBlankNode(b.label());
            case Term.QuotedTriple q -> NodeFactory.createTripleTerm(node(q.subject()), node(q.predicate()), node(q.object()));
        };
    }
}
