// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.facts;

import com.ash.suci.app.dock.DockStep;
import com.ash.suci.app.editions.EditionService;
import com.ash.suci.app.graph.GraphStores;
import com.ash.suci.dock.extract.Quantities;
import com.ash.suci.dock.extract.Tier1;
import com.ash.suci.dock.graph.EditionGraphBuilder;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.persistence.PgEditions;
import com.ash.suci.persistence.PgFacts;
import com.ash.suci.trust.sign.Canonical;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * The Dock's {@code facts} step (Sprint 10), after {@code extract2} and before {@code validate}: Tier 1's quantities ({@link Quantities})
 * become rows of {@code facts} and the card's own slice {@code urn:kg:facts/<cardId>} ({@code suci:Quantity}, checked against the closed
 * {@link FactShape}), both in the transaction that records the step. Deterministic: the step's detail carries {@code factsSha256}, the same
 * on every run of the same Edition.
 *
 * <p>Written before {@code validate}, so an Edition the gate holds has facts too; nobody reads them: the facts API and the graph read only
 * through the Edition's publication ({@code ReaderSql.published}), and the lake copies are written only after publication.
 *
 * <p>Ordered first among the {@code facts} steps, so a step a site or a test registers after it takes its place.
 */
@Component("tier1FactsStep")   // not "factsStep": a site's or a test's own bean of that name must not clash with it
@Order(Ordered.HIGHEST_PRECEDENCE)
public class FactsStep implements DockStep {

    static final String SUCI = "urn:suci:vocab:";
    static final String PROV = "http://www.w3.org/ns/prov#";
    static final String QUDT = "http://qudt.org/schema/qudt/";
    static final String XSD = "http://www.w3.org/2001/XMLSchema#";
    /** The software named in every fact's provenance. */
    static final String ACTIVITY = "urn:suci:software:tier1-quantities/" + Quantities.VERSION;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Tier1 tier1;
    private final GraphStores store;

    public FactsStep(Tier1 tier1, GraphStores store) {
        this.tier1 = tier1;
        this.store = store;
    }

    @Override
    public String name() {
        return "facts";
    }

    @Override
    public boolean run(Context ctx) {
        EditionService.Opened opened = ctx.open();
        if (!Tier1.reads(opened.contentType())) {
            return ctx.skipped("Tier 1 reads text documents; " + (opened.contentType() == null ? "this one has no type" : opened.contentType()));
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(opened.content())).toString();
        } catch (CharacterCodingException e) {
            return ctx.skipped("the document is not UTF-8 text");
        }
        if (text.startsWith("﻿")) {
            text = " " + text.substring(1);                          // as Tier 1: the same offsets in both
        }
        long t0 = System.nanoTime();
        Built b = build(ctx.card(), text, tier1);
        Map<String, Object> detail = new TreeMap<>();
        detail.put("tier", 1);
        detail.put("extractor", Quantities.EXTRACTOR);
        detail.put("found", b.found());
        detail.put("factsSha256", b.factsSha256());
        detail.put("graph", b.graph());
        detail.put("quads", b.quads().size());
        detail.put("sliceSha256", EditionGraphBuilder.sha256(b.quads()));
        detail.put("millis", (System.nanoTime() - t0) / 1_000_000);
        GraphChange change = b.quads().isEmpty() ? null
                : new GraphChange.CreateGraph("facts:" + ctx.card().cardId(), new Term.Iri(b.graph()), GraphTier.DOMAIN, b.quads());
        var writer = store.writer();
        return ctx.finish(json(detail), c -> {
            PgFacts.write(c, ctx.card().cardId(), 1, b.rows());
            if (change != null) {
                writer.apply(c, List.of(change));
            }
        });
    }

    /** What one Edition's text gives: its fact rows, its slice and their hash. */
    record Built(List<PgFacts.Row> rows, List<Quad> quads, String graph, String factsSha256, Map<String, Integer> found) {
    }

    /**
     * The facts of an Edition's text. A fact the document dates ("as at 31 December 2026") is DOCUMENT-based; any other, when the Edition
     * says when it takes effect, is dated by that (EDITION_EFFECTIVE); otherwise it has no as-of date.
     */
    static Built build(PgEditions.Card card, String text, Tier1 tier1) {
        List<Quantities.Fact> facts = Quantities.find(text, tier1.extract(text).extracts());
        LocalDate effective = card.effectiveAt() == null ? null : LocalDate.ofInstant(card.effectiveAt(), ZoneOffset.UTC);
        String edition = card.editionGraphUri();
        List<PgFacts.Row> rows = new ArrayList<>();
        Map<String, Integer> found = new TreeMap<>();
        for (int i = 0; i < facts.size(); i++) {
            Quantities.Fact f = facts.get(i);
            LocalDate asOf = f.asOf() != null ? f.asOf() : effective;
            String basis = f.asOf() != null ? "DOCUMENT" : effective != null ? "EDITION_EFFECTIVE" : null;
            rows.add(new PgFacts.Row(1, i, f.kind().name(), f.subject() == null ? null : edition + "#" + f.subject(), f.concept(), f.op(),
                    f.value() == null ? null : f.value().stripTrailingZeros(), f.valueHi() == null ? null : f.valueHi().stripTrailingZeros(),
                    f.valueText(), f.valueDate(), f.unitUcum(), f.currency(), asOf, basis, f.spanRef(), f.tableRef(), Quantities.EXTRACTOR,
                    f.confidence(), null));
            found.merge(f.kind().name(), 1, Integer::sum);
        }
        String graph = "urn:kg:facts/" + card.cardId();
        List<Quad> quads = EditionGraphBuilder.sorted(quads(graph, edition, rows));
        List<String> bad = FactShape.violations(quads);
        if (!bad.isEmpty()) {
            throw new IllegalStateException("the facts do not conform to suci:FactShape: " + bad.getFirst());
        }
        return new Built(rows, quads, graph, sha256(rows), found);
    }

    static List<Quad> quads(String graph, String edition, List<PgFacts.Row> rows) {
        Term.Iri g = new Term.Iri(graph);
        Term.Iri activity = new Term.Iri(ACTIVITY), source = new Term.Iri(edition);
        List<Quad> out = new ArrayList<>();
        for (PgFacts.Row r : rows) {
            Term.Iri q = new Term.Iri(edition + "#q" + r.ordinal());
            out.add(new Quad(g, q, new Term.Iri(EditionGraphBuilder.RDF_TYPE), new Term.Iri(SUCI + "Quantity")));
            out.add(new Quad(g, q, new Term.Iri(SUCI + "kind"), Term.Literal.of(r.kind())));
            out.add(new Quad(g, q, new Term.Iri(SUCI + "op"), Term.Literal.of(r.op())));
            if (r.value() != null) {
                out.add(new Quad(g, q, new Term.Iri(QUDT + "numericValue"), decimal(r.value())));
            }
            if (r.valueHi() != null) {
                out.add(new Quad(g, q, new Term.Iri(SUCI + "valueHi"), decimal(r.valueHi())));
            }
            out.add(new Quad(g, q, new Term.Iri(SUCI + "valueText"), Term.Literal.of(r.valueText())));
            if (r.valueDate() != null) {
                out.add(new Quad(g, q, new Term.Iri(SUCI + "valueDate"), new Term.Literal(r.valueDate().toString(), new Term.Iri(XSD + "date"), null)));
            }
            if (r.unitUcum() != null) {
                out.add(new Quad(g, q, new Term.Iri(SUCI + "unitUcum"), Term.Literal.of(r.unitUcum())));
            }
            if (r.currency() != null) {
                out.add(new Quad(g, q, new Term.Iri(SUCI + "currency"), Term.Literal.of(r.currency())));
            }
            if (r.conceptIri() != null) {
                out.add(new Quad(g, q, new Term.Iri(SUCI + "concept"), new Term.Iri(r.conceptIri())));
            }
            if (r.subjectIri() != null) {
                out.add(new Quad(g, q, new Term.Iri(SUCI + "subject"), new Term.Iri(r.subjectIri())));
            }
            if (r.asOf() != null) {
                out.add(new Quad(g, q, new Term.Iri(SUCI + "asOf"), new Term.Literal(r.asOf().toString(), new Term.Iri(XSD + "date"), null)));
                out.add(new Quad(g, q, new Term.Iri(SUCI + "asOfBasis"), Term.Literal.of(r.asOfBasis())));
            }
            out.add(new Quad(g, q, new Term.Iri(SUCI + "span"), Term.Literal.of(r.spanRef())));
            if (r.tableRef() != null) {
                out.add(new Quad(g, q, new Term.Iri(SUCI + "table"), Term.Literal.of(r.tableRef())));
            }
            out.add(new Quad(g, q, new Term.Iri(PROV + "wasGeneratedBy"), activity));
            out.add(new Quad(g, q, new Term.Iri(PROV + "wasDerivedFrom"), source));
        }
        return out;
    }

    private static Term.Literal decimal(java.math.BigDecimal v) {
        return new Term.Literal(v.stripTrailingZeros().toPlainString(), new Term.Iri(XSD + "decimal"), null);
    }

    /**
     * Over the rows as stored, with each subject named within its Edition ({@code #t1r2}): the same document, with the same effective date,
     * always gives this same value, whichever Edition holds it (Tier 1 is bit-identical).
     */
    static String sha256(List<PgFacts.Row> rows) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            for (PgFacts.Row r : rows) {
                Map<String, Object> m = new TreeMap<>();
                m.put("o", r.ordinal());
                m.put("k", r.kind());
                m.put("s", r.subjectIri() == null ? null : r.subjectIri().substring(r.subjectIri().indexOf('#')));
                m.put("c", r.conceptIri());
                m.put("op", r.op());
                m.put("v", Quantities.plain(r.value()));
                m.put("h", Quantities.plain(r.valueHi()));
                m.put("t", r.valueText());
                m.put("d", r.valueDate() == null ? null : r.valueDate().toString());
                m.put("u", r.unitUcum());
                m.put("cur", r.currency());
                m.put("a", r.asOf() == null ? null : r.asOf().toString());
                m.put("b", r.asOfBasis());
                m.put("span", r.spanRef());
                m.put("tab", r.tableRef());
                m.put("x", r.extractor());
                m.put("p", r.confidence() == null ? null : String.valueOf(r.confidence()));
                d.update(Canonical.json(m).getBytes(StandardCharsets.UTF_8));
                d.update((byte) '\n');
            }
            return HexFormat.of().formatHex(d.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String json(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
