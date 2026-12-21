// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.dock.DockStep;
import com.ash.suci.app.editions.EditionService;
import com.ash.suci.core.keys.EditionKey;
import com.ash.suci.core.keys.EditionKeys;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.dock.chunk.Chunk;
import com.ash.suci.dock.chunk.Chunker;
import com.ash.suci.dock.extract.Tier1;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.persistence.PgChunks;
import com.ash.suci.persistence.PgEditions;
import com.ash.suci.persistence.SearchSwitch;
import com.ash.suci.query.lexical.Analyzer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * The Dock's {@code index} step (Sprint 11), after {@code route} and before {@code publish}: the Edition's text as passages ({@link Chunker})
 * in {@code catalog_chunks}, in the transaction that records the step. The step's detail carries {@code chunksSha256}, the same on every run
 * of the same document. The text of an Edition with a key is sealed under it, so shredding covers it.
 */
@Component("chunkIndexStep")
@Order(Ordered.HIGHEST_PRECEDENCE)
public class IndexStep implements DockStep {

    /**
     * What an Edition's passages depend on besides its text: a change makes every Edition's be made again. The last part is raised when more
     * kinds of document can be read, so those passed over are tried again.
     */
    static final String VERSION = Chunker.VERSION + "/" + Analyzer.VERSION + "/1";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final EditionKeys keys;
    private final DataSource ds;
    private final String defaultLanguage;

    /** @param defaultLanguage of a document whose front matter names none ({@code und}: unknown, so its words are not reduced to stems) */
    public IndexStep(EditionKeys keys, DataSource ds, @Value("${suci.search.default-language:und}") String defaultLanguage) {
        this.keys = keys;
        this.ds = ds;
        if (!defaultLanguage.matches("[a-z]{2,3}")) {
            throw new IllegalArgumentException("suci.search.default-language is a language code, such as en.");
        }
        this.defaultLanguage = defaultLanguage;
    }

    @Override
    public String name() {
        return "index";
    }

    @Override
    public boolean run(Context ctx) {
        if (Jdbc.tx(ds, c -> SearchSwitch.offAt(c, ctx.card().volume())).isPresent()) {
            return ctx.skipped("search is turned off here");
        }
        Passages made = passages(ctx.card(), ctx.open(), ctx::permanent);
        if (made.skipped() != null) {
            return ctx.skipped(made.skipped());
        }
        return ctx.finish(json(made.detail()), c -> PgChunks.write(c, ctx.card().cardId(), made.rows(), VERSION));
    }

    /** An Edition's passages and the step's detail, or why it has none ({@code skipped}). */
    record Passages(String skipped, List<PgChunks.Row> rows, Map<String, Object> detail) {
        static Passages none(String why) {
            return new Passages(why, List.of(), Map.of("skipped", why));
        }
    }

    /** What this step and the {@code reindex} job write for an Edition. {@code permanent} makes the exception that ends the work for good. */
    Passages passages(PgEditions.Card card, EditionService.Opened opened, Function<String, RuntimeException> permanent) {
        if (!Tier1.reads(opened.contentType())) {
            return Passages.none("there is no text to index yet; " + (opened.contentType() == null ? "this document has no type" : opened.contentType()));
        }
        Optional<String> text = Tier1.text(opened.content());
        if (text.isEmpty()) {
            return Passages.none("the document is not UTF-8 text");
        }
        long t0 = System.nanoTime();
        List<Chunk> chunks = Chunker.chunks(text.get());
        String named = Chunker.language(text.get()), lang = named.equals("und") ? defaultLanguage : named;
        List<PgChunks.Row> rows = rows(permanent, card, chunks, lang, card.volume().rdns().getFirst().value() + "\n" + Chunker.title(text.get()));
        Map<String, Object> detail = new TreeMap<>();
        detail.put("chunker", Chunker.VERSION);
        detail.put("chunks", chunks.size());
        detail.put("chunksSha256", Chunker.sha256(chunks));
        detail.put("analyzer", Analyzer.VERSION);
        detail.put("lang", lang);
        detail.put("words", chunks.stream().mapToInt(Chunk::words).sum());
        detail.put("millis", (System.nanoTime() - t0) / 1_000_000);
        return new Passages(null, rows, detail);
    }

    private List<PgChunks.Row> rows(Function<String, RuntimeException> permanent, PgEditions.Card card, List<Chunk> chunks, String lang, String title) {
        EditionKey key = "NONE".equals(card.protection()) || chunks.isEmpty() ? null : key(permanent, card);
        List<PgChunks.Row> out = new ArrayList<>(chunks.size());
        for (Chunk k : chunks) {
            byte[] sealed = key == null ? null
                    : Envelope.seal(key.dataKey(), k.text().getBytes(StandardCharsets.UTF_8), aad(card.cardId(), k.ordinal(), key.keyId()));
            out.add(new PgChunks.Row(k.ordinal(), k.kind().name(), lang, k.heading(), k.spanRef(), k.words(), k.sha256(), Chunker.VERSION,
                    key == null ? k.text() : null, sealed,
                    Analyzer.of(lang).terms((k.ordinal() == 0 ? title + "\n" : "") + k.heading() + "\n" + k.text())));
        }
        return out;
    }

    private EditionKey key(Function<String, RuntimeException> permanent, PgEditions.Card card) {
        try {
            return keys.open(card.keyId());
        } catch (KeyException e) {
            if (keys.state(card.keyId()).map(s -> !s.equals("ACTIVE")).orElse(true)) {
                throw permanent.apply("The Edition was shredded, so its text is not indexed.");
            }
            throw e;
        }
    }

    /** What a sealed passage is bound to: it opens only as this passage of this Edition. */
    public static String aad(UUID card, int ordinal, String keyId) {
        return "chunk|" + card + "|" + ordinal + "|" + keyId;
    }

    static String json(Map<String, Object> detail) {
        try {
            return JSON.writeValueAsString(detail);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("the step's detail could not be written", e);
        }
    }
}
