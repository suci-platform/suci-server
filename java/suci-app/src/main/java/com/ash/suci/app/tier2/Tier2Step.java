// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import com.ash.suci.core.CallNumber;
import com.ash.suci.dock.extract.Tier1;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.TransactionalGraphWriter;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.persistence.PgEditions;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * The Dock's {@code extract2} step when Tier 2 is on for the Edition's subtree (Sprint 9): the mentions go to the {@code extractions} table
 * and, in the same transaction as the step's completion, to the card's own slice {@code urn:kg:mentions/<cardId>} (a DOMAIN graph of no KG; the
 * database derives its card and place from the name). While the worker cannot be reached the step fails and is tried again with growing
 * pauses, so the Edition is not published without its mentions.
 */
public final class Tier2Step {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** What the step did: its detail (JSON) and what it writes in its transaction (null: nothing to write). */
    public record Done(String detailJson, PgDock.Results results) {
    }

    private final Tier2Settings settings;
    private final Tier2Extractor extractor;
    private final Supplier<TransactionalGraphWriter> writer;

    public Tier2Step(Tier2Settings settings, Tier2Client client, Supplier<TransactionalGraphWriter> writer) {
        this.settings = settings;
        this.extractor = new Tier2Extractor(client, settings);
        this.writer = writer;
    }

    public boolean enabledFor(CallNumber volume) {
        return settings.enabledFor(volume);
    }

    /**
     * Reads the document through the worker. {@link Tier2Client.Refused}: the Edition's acquisition must fail; {@link Tier2Client.Unavailable}
     * (or any other exception): the step is retried.
     */
    public Done run(PgEditions.Card card, byte[] document, String contentType) {
        if (!Tier1.reads(contentType)) {
            return skipped("Tier 2 reads text documents; " + (contentType == null ? "this one has no type" : contentType));
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(document)).toString();
        } catch (CharacterCodingException e) {
            return skipped("the document is not UTF-8 text");
        }
        if (text.startsWith("﻿")) {
            text = " " + text.substring(1);                          // as Tier 1: the same offsets in both
        }
        long t0 = System.nanoTime();
        Tier2Extractor.Result r = extractor.extract(text, card.cardId(), card.editionGraphUri());
        Map<String, Object> detail = new TreeMap<>();
        detail.put("tier", 2);
        detail.put("found", Map.of("ENTITY", r.rows().size()));
        detail.put("byLabel", r.found());
        detail.put("windows", r.windows());
        detail.put("labels", settings.labels());
        detail.put("threshold", settings.threshold());
        detail.put("runtime", r.runtime());
        detail.put("tier2_fingerprint", r.fingerprint());
        detail.put("resultSha256", r.resultSha256());
        detail.put("graph", r.graph());
        detail.put("quads", r.quads().size());
        detail.put("sliceSha256", r.sliceSha256());
        detail.put("millis", (System.nanoTime() - t0) / 1_000_000);
        GraphChange change = r.quads().isEmpty() ? null
                : new GraphChange.CreateGraph("mentions:" + card.cardId(), new Term.Iri(r.graph()), GraphTier.DOMAIN, r.quads());
        return new Done(json(detail), c -> {
            PgDock.writeExtractions(c, card.cardId(), 2, r.rows());
            if (change != null) {
                writer.get().apply(c, List.of(change));
            }
        });
    }

    private static Done skipped(String why) {
        return new Done(json(Map.of("skipped", why)), c -> {
        });
    }

    private static String json(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
