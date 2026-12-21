// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.graph;

import com.ash.suci.dock.extract.Tier1;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.ontology.ShaclGate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The PROV-O statements that go with an Edition's graph (Sprint 8). Every time in them is the Edition's {@code committed_at}, never the
 * clock when the graph was written, so writing the graph again gives the same statements.
 *
 * <pre>
 * &lt;edition&gt; a prov:Entity, suci:Edition ; prov:wasRevisionOf &lt;previous&gt; ; prov:generatedAtTime committed_at ;
 *     prov:wasAttributedTo &lt;urn:suci:principal:who&gt; ; prov:wasGeneratedBy &lt;activity&gt; ; suci:sha256 "…" ;
 *     dct:conformsTo &lt;each validated versionIri&gt; .
 * &lt;activity&gt; a prov:Activity ; prov:used &lt;urn:suci:content:sha256:…&gt; ; prov:wasAssociatedWith &lt;urn:suci:software:tier1/1&gt; .
 * </pre>
 */
public final class EditionProvenance {

    public static final String PROV = "http://www.w3.org/ns/prov#";
    public static final String DCT = "http://purl.org/dc/terms/";
    private static final Term.Iri TYPE = new Term.Iri(EditionGraphBuilder.RDF_TYPE);

    private EditionProvenance() {
    }

    /** The facts of an Edition that its provenance states. {@code previousIri}: the Edition it revises (null for the first); {@code extractor}: what read its text. */
    public record Facts(UUID cardId, String editionIri, String previousIri, Instant committedAt, String acquiredBy, String sha256,
            List<String> conformsTo, String extractor) {

        /** Of an Edition that came as text. */
        public Facts(UUID cardId, String editionIri, String previousIri, Instant committedAt, String acquiredBy, String sha256, List<String> conformsTo) {
            this(cardId, editionIri, previousIri, committedAt, acquiredBy, sha256, conformsTo, "tier1/" + Tier1.VERSION);
        }
    }

    public static List<Quad> build(Facts f) {
        Term.Iri g = new Term.Iri(f.editionIri());
        Term.Iri e = g;
        Term.Iri activity = new Term.Iri("urn:suci:activity:dock:" + f.cardId());
        List<Quad> q = new ArrayList<>();
        q.add(new Quad(g, e, TYPE, prov("Entity")));
        q.add(new Quad(g, e, TYPE, new Term.Iri(ShaclGate.SUCI + "Edition")));
        if (f.previousIri() != null) {
            q.add(new Quad(g, e, prov("wasRevisionOf"), new Term.Iri(f.previousIri())));
        }
        q.add(new Quad(g, e, prov("generatedAtTime"), new Term.Literal(f.committedAt().toString(),
                new Term.Iri("http://www.w3.org/2001/XMLSchema#dateTime"), null)));
        q.add(new Quad(g, e, prov("wasAttributedTo"), new Term.Iri("urn:suci:principal:" + EditionGraphBuilder.encode(f.acquiredBy()))));
        q.add(new Quad(g, e, prov("wasGeneratedBy"), activity));
        q.add(new Quad(g, e, new Term.Iri(ShaclGate.SUCI + "sha256"), Term.Literal.of(f.sha256())));
        for (String v : f.conformsTo()) {
            q.add(new Quad(g, e, new Term.Iri(DCT + "conformsTo"), new Term.Iri(v)));
        }
        q.add(new Quad(g, activity, TYPE, prov("Activity")));
        q.add(new Quad(g, activity, prov("used"), new Term.Iri("urn:suci:content:sha256:" + f.sha256())));
        q.add(new Quad(g, activity, prov("wasAssociatedWith"), new Term.Iri("urn:suci:software:" + f.extractor())));
        return EditionGraphBuilder.sorted(q);
    }

    private static Term.Iri prov(String local) {
        return new Term.Iri(PROV + local);
    }
}
