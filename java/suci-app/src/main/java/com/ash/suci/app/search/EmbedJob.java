// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.dock.DockJob;
import com.ash.suci.app.models.ModelHeld;
import com.ash.suci.app.models.ModelRuns;
import com.ash.suci.core.keys.EditionKey;
import com.ash.suci.core.keys.EditionKeys;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.embed.Embedder;
import com.ash.suci.embed.hosted.HostedIdentity;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.persistence.PgAudit;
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
 * Edition is found by its words only. Each batch is stored as it is answered, so a job killed or failed part-way goes on where it stopped when it
 * is run again, and a passage already stored is never sent again. A passage deleted meanwhile (a shred, search turned off) gets no vector, and
 * the job sends no more of that Edition.
 *
 * <p>S15: the embedder is the one {@link EmbedderRegistry} gives for the model in use, whatever its kind. Before any text is read,
 * {@link EmbedPolicy#allows} decides whether the Edition's passages may go to that embedder's residency: sealed and personal-data Editions go to a
 * {@code local} embedder only, and the nearest policy decides the rest. An Edition kept inside is not queued (or, if policy narrowed after it was
 * queued, is closed without sending), gets no vector, and is counted in {@link EmbedStatus}, not audited one by one. A send to an endpoint is
 * audited once per job, {@code embed.hosted.send}, with counts and hashes and never a text: ALLOWED when its vectors are stored, FAILED when the
 * job stops.
 */
public class EmbedJob implements DockJob {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(EmbedJob.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final EmbedderRegistry embedders;
    private final EmbedPolicy policy;
    private final EmbedStatus status;
    private final PgAudit audit;
    private final String principal;
    private final EditionKeys keys;
    private final DataSource ds;
    private final int batch;

    /**
     * @param embedders the node's embedders; a refusal fails the job for good, a provider's wait holds it without counting an attempt, anything
     *                  else is tried again later
     * @param audit     where a send to an endpoint is recorded, or null (tests)
     */
    public EmbedJob(EmbedderRegistry embedders, EmbedPolicy policy, EmbedStatus status, PgAudit audit, String nodeId, EditionKeys keys, DataSource ds,
            int batch) {
        this.embedders = embedders;
        this.policy = policy;
        this.status = status;
        this.audit = audit;
        this.principal = "node:" + nodeId;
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
        PgVectors.Model model = Jdbc.tx(ds, PgVectors::model);
        Embedder embedder;
        try {
            embedder = embedders.forModel(model);
        } catch (Embedder.Unavailable e) {
            return false;               // no embedder for the model in use on this node: nothing is queued for it
        }
        // an in-server model that failed to load gives no vectors until the next start: nothing is queued for it meanwhile
        if (!embedder.usable() || !Jdbc.tx(ds, c -> PgVectors.anyPassage(c, card.cardId()))) {
            return false;
        }
        if (!policy.allows(card, embedder.info().residency())) {
            status.keptInside();
            return false;
        }
        return true;
    }

    @Override
    public void run(Context ctx) {
        run(ctx, Jdbc.tx(ds, PgVectors::model), true);
    }

    /**
     * Embeds the Edition's passages that have no vector of {@code model}. With {@code readers}, the model in use: the vectors are then put where
     * readers search ({@link PgVectors#finish}). Without, a model being moved to ({@link ReembedJob}, S15 §3.2): its rows are written beside the
     * old ones in {@code chunk_vectors} and readers' copy is not touched, so nothing they see changes. The policy, the audit and the resumption
     * are the same either way.
     */
    void run(Context ctx, PgVectors.Model model, boolean readers) {
        long t0 = System.nanoTime();
        PgEditions.Card card = ctx.card();
        Embedder embedder = embedders.forModel(model);                 // Unavailable: tried again later
        Embedder.Info info = embedder.info();
        if (!policy.allows(card, info.residency())) {
            // policy narrowed after the job was queued: nothing is read, nothing is sent
            status.keptInside();
            Map<String, Object> detail = new TreeMap<>(Map.of("model", model.id(), "keptInside", true, "residency", info.residency()));
            ctx.done(c -> PgVectors.detail(c, ctx.work().id(), json(detail)));
            return;
        }
        List<PgVectors.Passage> todo = Jdbc.tx(ds, c -> PgVectors.missing(c, card.cardId(), model));
        String title = Jdbc.tx(ds, c -> PgVectors.title(c, card.cardId())).orElseGet(() -> card.volume().rdns().getFirst().value());
        EditionKey key = todo.stream().anyMatch(p -> p.sealed() != null) ? key(ctx, card) : null;
        int embedded = 0, truncated = 0;
        Embedder.Facts runtime = null;
        Sent sent = new Sent();
        Embedder.Pin pin = new Embedder.Pin(model.id(), model.sha256(), model.dimensions());
        boolean narrowed = false;
        for (int from = 0; from < todo.size(); from += batch) {
            if (from > 0 && !policy.allows(card, info.residency())) {
                // review L5: a policy narrowed during a long run stops the rest of it; what was stored stays (narrowing deletes nothing)
                status.keptInside();
                narrowed = true;
                break;
            }
            List<PgVectors.Passage> some = todo.subList(from, Math.min(todo.size(), from + batch));
            List<Embedder.Text> texts = new ArrayList<>(some.size());
            for (PgVectors.Passage p : some) {
                String text = p.sealed() == null ? p.content()
                        : new String(Envelope.open(key.dataKey(), p.sealed(), IndexStep.aad(card.cardId(), p.ordinal(), key.keyId())), StandardCharsets.UTF_8);
                // the worker (this installation's own) is told the passage's id; an embedder that sends texts off the host never sends any id
                texts.add(new Embedder.Text(Long.toString(p.chunkId()), input(title, p.heading(), text)));
            }
            Embedder.Answer r;
            try {
                r = embedder.embed(texts, Embedder.Kind.PASSAGE, pin);
            } catch (Embedder.Refused e) {
                sent.failed(texts);
                audit(card, model, info, runtime, sent, "FAILED");
                throw ctx.permanent("The passages got no vectors: " + e.getMessage() + ".");
            } catch (Embedder.Unavailable e) {
                if (ModelHeld.find(e).isPresent()) {
                    throw e;                                    // held by the model gate: nothing was sent, and the wait is not a failure
                }
                sent.failed(texts);
                audit(card, model, info, runtime, sent, "FAILED");
                if (e.retryAfter() != null) {
                    // the provider asked to be left alone: the job waits that long, and the wait is not a failed attempt
                    throw new ModelHeld(ModelHeld.PREFIX + e.getMessage(), e.retryAfter());
                }
                throw e;
            }
            runtime = r.facts();
            truncated += r.truncated();
            sent.answered(texts, r.tokens());
            List<List<Float>> vectors = r.vectors().stream().map(EmbedJob::boxed).toList();
            int stored = Jdbc.tx(ds, c -> PgVectors.store(c, model, some, vectors));
            embedded += stored;
            if (stored < some.size()) {
                break;
            }
        }
        audit(card, model, info, runtime, sent, "ALLOWED");
        Map<String, Object> detail = new TreeMap<>();
        detail.put("model", model.id());
        detail.put("modelSha256", model.sha256());
        detail.put("embedded", embedded);                       // by this run; an earlier one may have stored some
        detail.put("truncated", truncated);
        detail.put("residency", info.residency());
        if (runtime != null) {
            detail.put("path", runtime.path());                // in-server | worker | hosted
            detail.put("runtime", new TreeMap<>(runtime.runtime()));
        }
        if (sent.tokens > 0) {
            detail.put("tokens", sent.tokens);
        }
        detail.put("millis", (System.nanoTime() - t0) / 1_000_000);
        if (!readers) {
            detail.put("alongside", true);
        }
        if (narrowed) {
            detail.put("keptInside", true);
        }
        ctx.done(c -> {
            if (readers) {
                PgVectors.Stored s = PgVectors.finish(c, card.cardId(), card.volumeId(), model);
                detail.put("passages", s.passages());
                detail.put("vectors", s.vectors());
                if (s.sha256() != null) {
                    detail.put("vectorsSha256", s.sha256());
                }
            }
            PgVectors.detail(c, ctx.work().id(), json(detail));
            ModelRuns.record(c, card.cardId(), "EMBED", "EMBED", model.sha256(), null);
        });
    }

    /** What a passage's vector is made from: the document's title and the headings above it say what its text is about. */
    static String input(String title, String heading, String text) {
        return (title.isBlank() ? "" : title.strip() + "\n") + (heading.isBlank() ? "" : heading + "\n") + text;
    }

    /**
     * What one run sent to an endpoint, as counts and hashes: the passages answered and characters, the provider's tokens, and a SHA-256 over
     * each sent text's own SHA-256 in order. Confined to the run's thread.
     */
    static final class Sent {
        int passages, failedPassages;
        long characters, tokens;
        private final StringBuilder hashes = new StringBuilder();

        void answered(List<Embedder.Text> texts, long tokens) {
            add(texts);
            passages += texts.size();
            this.tokens += tokens;
        }

        void failed(List<Embedder.Text> texts) {
            add(texts);
            failedPassages += texts.size();
        }

        private void add(List<Embedder.Text> texts) {
            for (Embedder.Text t : texts) {
                characters += t.text().length();
                hashes.append(HostedIdentity.sha256(t.text()));
            }
        }

        boolean any() {
            return passages + failedPassages > 0;
        }

        String sha256() {
            return HostedIdentity.sha256(hashes.toString());
        }
    }

    /** One {@code embed.hosted.send} per job that reached an endpoint; an embedder in this server or on the worker is not audited here. */
    private void audit(PgEditions.Card card, PgVectors.Model model, Embedder.Info info, Embedder.Facts facts, Sent sent, String outcome) {
        if (audit == null || !sent.any() || !NodeEmbedders.reachesEndpoint(info)) {
            return;
        }
        String host = facts == null ? embedders.endpointHost(model) : facts.runtime().getOrDefault("endpointHost", embedders.endpointHost(model));
        String target = "card=" + card.cardId() + " passages=" + sent.passages + (sent.failedPassages > 0 ? " unanswered=" + sent.failedPassages : "")
                + " chars=" + sent.characters + " tokens=" + sent.tokens + " sha256=" + sent.sha256() + " model=" + model.id() + (host.isEmpty() ? ""
                        : " host=" + host) + " residency=" + info.residency();
        try {
            audit.record(principal, NodeEmbedders.SEND, target, outcome, false);
        } catch (RuntimeException e) {
            LOG.warn("Embeddings: the audit line {} {} was not written: {}", NodeEmbedders.SEND, outcome, e.getMessage());
        }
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
