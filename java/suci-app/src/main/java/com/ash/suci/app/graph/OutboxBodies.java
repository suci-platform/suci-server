// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphChange;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.lang.LabelToNode;
import org.apache.jena.riot.out.NodeFmtLib;
import org.apache.jena.riot.system.StreamRDFBase;

/**
 * The text of {@code graph_outbox.body}: the change as N-Quads, gzip-compressed. A dropped graph carries its reason in one comment line
 * ({@code # drop: reason}) and no statements. An empty body means the body was erased (the Edition was shredded): there is nothing left to
 * apply, and the relay passes over such a change without applying it.
 */
public final class OutboxBodies {

    private static final String DROP = "# drop: ";

    private OutboxBodies() {
    }

    public static byte[] encode(GraphChange change) {
        StringBuilder sb = new StringBuilder();
        switch (change) {
            case GraphChange.CreateGraph c -> c.quads().forEach(q -> line(sb, q));
            case GraphChange.AddQuads a -> a.quads().forEach(q -> line(sb, q));
            case GraphChange.RemoveQuads r -> r.quads().forEach(q -> line(sb, q));
            case GraphChange.DropGraph d -> sb.append(DROP).append(d.reason().replace('\n', ' ')).append('\n');
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    /** The change, or null when the body was erased. */
    public static GraphChange decode(String changeId, String kind, String graphIri, byte[] body) {
        if (body == null || body.length == 0) {
            return null;
        }
        String text;
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(body))) {
            text = new String(gz.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("the outbox change " + changeId + " cannot be read: " + e.getMessage(), e);
        }
        // Only a whole-graph change names its graph; a quad change's graph is in each quad, and its graph_iri column is a record only.
        if (kind.equals("DROP_GRAPH")) {
            String first = text.lines().findFirst().orElse("");
            return new GraphChange.DropGraph(changeId, new Term.Iri(graphIri), first.startsWith(DROP) ? first.substring(DROP.length()) : "");
        }
        List<Quad> quads = new ArrayList<>();
        RDFParser.create().source(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8))).lang(Lang.NQUADS)
                .labelToNode(LabelToNode.createUseLabelEncoded()).build().parse(new StreamRDFBase() {
                    @Override
                    public void quad(org.apache.jena.sparql.core.Quad q) {
                        quads.add(new Quad(new Term.Iri(q.getGraph().getURI()), term(q.getSubject()), new Term.Iri(q.getPredicate().getURI()), term(q.getObject())));
                    }
                });
        return switch (kind) {
            case "CREATE_GRAPH" -> new GraphChange.CreateGraph(changeId, new Term.Iri(graphIri), tier(graphIri), quads);
            case "ADD_QUADS" -> new GraphChange.AddQuads(changeId, quads);
            case "REMOVE_QUADS" -> new GraphChange.RemoveQuads(changeId, quads);
            default -> throw new IllegalStateException("the outbox change " + changeId + " has an unknown kind " + kind);
        };
    }

    static GraphTier tier(String graphIri) {
        return graphIri.startsWith("urn:dn:") ? GraphTier.EDITION : graphIri.startsWith("urn:focus:") ? GraphTier.SHELF : GraphTier.DOMAIN;
    }

    private static void line(StringBuilder sb, Quad q) {
        sb.append(NodeFmtLib.strNT(node(q.subject()))).append(' ').append(NodeFmtLib.strNT(NodeFactory.createURI(q.predicate().value()))).append(' ')
                .append(NodeFmtLib.strNT(node(q.object()))).append(' ').append(NodeFmtLib.strNT(NodeFactory.createURI(q.graph().value()))).append(" .\n");
    }

    private static Node node(Term t) {
        return switch (t) {
            case Term.Iri i -> NodeFactory.createURI(i.value());
            case Term.BlankNode b -> NodeFactory.createBlankNode(b.label());
            case Term.Literal l -> l.lang() != null ? NodeFactory.createLiteralLang(l.lexical(), l.lang())
                    : NodeFactory.createLiteralDT(l.lexical(), org.apache.jena.datatypes.TypeMapper.getInstance().getSafeTypeByName(l.datatype().value()));
            case Term.QuotedTriple q -> throw new IllegalArgumentException("RDF-star terms are not written to the outbox in this release");
        };
    }

    private static Term term(Node n) {
        if (n.isURI()) {
            return new Term.Iri(n.getURI());
        }
        if (n.isBlank()) {
            return new Term.BlankNode(n.getBlankNodeLabel());
        }
        if (n.isLiteral()) {
            String lang = n.getLiteralLanguage();
            return new Term.Literal(n.getLiteralLexicalForm(), new Term.Iri(n.getLiteralDatatypeURI()), lang == null || lang.isEmpty() ? null : lang);
        }
        throw new IllegalArgumentException("RDF-star terms are not read from the outbox in this release");
    }
}
