// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.dock.DockJob;
import com.ash.suci.app.models.ModelRuns;
import com.ash.suci.embed.Embedder;
import com.ash.suci.core.keys.EditionKey;
import com.ash.suci.core.keys.EditionKeys;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.persistence.PgEditions;
import com.ash.suci.persistence.PgVectors;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.sql.DataSource;

/**
 * The {@code embed} job (Sprint 11): after an Edition is published, the vectors of its passages ({@link PgVectors}). Until it is done the
 * Edition is found by its words only. Each batch is stored as it is answered, so a long document that outlives its claim goes on where it
 * stopped. A passage deleted meanwhile (a shred, search turned off) gets no vector, and the job sends no more of that Edition.
 */
public class EmbedJob implements DockJob {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Embedder embedder;
    private final EditionKeys keys;
    private final DataSource ds;
    private final int batch;

    /** @param embedder in this server or the ML worker; refusals fail the job for good, anything else is tried again later */
    public EmbedJob(Embedder embedder, EditionKeys keys, DataSource ds, int batch) {
        this.embedder = embedder;
        this.keys = keys;
        this.ds = ds;
        this.batch = batch;
    }

    @Override
    public String kind() {
        return EMBED;
    }

    @Override
    public boolean background() {
        return true;
    }

    @Override
    public boolean wanted(PgEditions.Card card) {
        // an in-server model that failed to load gives no vectors until the next start: nothing is queued for it meanwhile
        return embedder.usable() && Jdbc.tx(ds, c -> PgVectors.anyPassage(c, card.cardId()));
    }

    @Override
    public void run(Context ctx) {
        long t0 = System.nanoTime();
        PgEditions.Card card = ctx.card();
        PgVectors.Model model = Jdbc.tx(ds, PgVectors::model);
        List<PgVectors.Passage> todo = Jdbc.tx(ds, c -> PgVectors.missing(c, card.cardId(), model));
        String title = Jdbc.tx(ds, c -> PgVectors.title(c, card.cardId())).orElseGet(() -> card.volume().rdns().getFirst().value());
        EditionKey key = todo.stream().anyMatch(p -> p.sealed() != null) ? key(ctx, card) : null;
        int embedded = 0, truncated = 0;
        Embedder.Facts runtime = null;
        for (int from = 0; from < todo.size(); from += batch) {
            List<PgVectors.Passage> some = todo.subList(from, Math.min(todo.size(), from + batch));
            List<Embedder.Text> texts = new ArrayList<>(some.size());
            for (PgVectors.Passage p : some) {
                String text = p.sealed() == null ? p.content()
                        : new String(Envelope.open(key.dataKey(), p.sealed(), IndexStep.aad(card.cardId(), p.ordinal(), key.keyId())), StandardCharsets.UTF_8);
                texts.add(new Embedder.Text(Long.toString(p.chunkId()), input(title, p.heading(), text)));
            }
            Embedder.Answer r;
            try {
                r = embedder.embed(texts, Embedder.Kind.PASSAGE, model.sha256(), model.dimensions());
            } catch (Embedder.Refused e) {
                throw ctx.permanent("The passages got no vectors: " + e.getMessage() + ".");
            }
            runtime = r.facts();
            truncated += r.truncated();
            List<List<Float>> vectors = r.vectors().stream().map(EmbedJob::boxed).toList();
            int stored = Jdbc.tx(ds, c -> PgVectors.store(c, model, some, vectors));
            embedded += stored;
            if (stored < some.size()) {
                break;
            }
        }
        Map<String, Object> detail = new TreeMap<>();
        detail.put("model", model.id());
        detail.put("modelSha256", model.sha256());
        detail.put("embedded", embedded);                       // by this run; an earlier one may have stored some
        detail.put("truncated", truncated);
        if (runtime != null) {
            detail.put("path", runtime.path());                // in-server | worker
            detail.put("runtime", facts(runtime));
        }
        detail.put("millis", (System.nanoTime() - t0) / 1_000_000);
        ctx.done(c -> {
            PgVectors.Stored s = PgVectors.finish(c, card.cardId(), card.volumeId(), model);
            detail.put("passages", s.passages());
            detail.put("vectors", s.vectors());
            if (s.sha256() != null) {
                detail.put("vectorsSha256", s.sha256());
            }
            PgVectors.detail(c, ctx.work().id(), json(detail));
            ModelRuns.record(c, card.cardId(), "EMBED", "EMBED", model.sha256(), null);
        });
    }

    /** What a passage's vector is made from: the document's title and the headings above it say what its text is about. */
    static String input(String title, String heading, String text) {
        return (title.isBlank() ? "" : title.strip() + "\n") + (heading.isBlank() ? "" : heading + "\n") + text;
    }

    private EditionKey key(Context ctx, PgEditions.Card card) {
        try {
            return keys.open(card.keyId());
        } catch (KeyException e) {
            if (keys.state(card.keyId()).map(s -> !s.equals("ACTIVE")).orElse(true)) {
                throw ctx.permanent("The Edition was shredded, so its passages get no vectors.");
            }
            throw e;
        }
    }

    /** What the vectors depend on besides the model: they are the same only on the same runtime and kind of CPU. */
    private static Map<String, Object> facts(Embedder.Facts r) {
        Map<String, Object> m = new TreeMap<>();
        m.put("tokenizerSha256", r.tokenizerSha256());
        m.put("onnxruntime", r.onnxruntime());
        m.put("graphOptimization", r.graphOptimization());
        m.put("intraOpThreads", r.intraOpThreads());
        m.put("pooling", r.pooling());
        m.put("cpuIsa", r.cpuIsa());
        return m;
    }

    /** What {@link PgVectors#store} takes. */
    private static List<Float> boxed(float[] v) {
        List<Float> out = new ArrayList<>(v.length);
        for (float x : v) {
            out.add(x);
        }
        return out;
    }

    private static String json(Map<String, Object> detail) {
        try {
            return JSON.writeValueAsString(detail);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("the job's detail could not be written", e);
        }
    }
}
