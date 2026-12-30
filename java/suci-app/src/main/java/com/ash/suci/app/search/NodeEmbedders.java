// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.models.ModelGate;
import com.ash.suci.app.models.ModelHeld;
import com.ash.suci.embed.Embedder;
import com.ash.suci.embed.hosted.Canary;
import com.ash.suci.embed.hosted.EmbedAllowance;
import com.ash.suci.embed.hosted.HostedIdentity;
import com.ash.suci.embed.hosted.OpenAiEmbedder;
import com.ash.suci.hosted.HostedException;
import com.ash.suci.hosted.HostedSettings;
import com.ash.suci.hosted.Residencies;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgVectors;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import javax.sql.DataSource;

/**
 * The node's {@link EmbedderRegistry} (S15 §1). A file model is answered by the node's embedder (in this server or the worker, already behind the
 * model gate) and, for queries, by the worker's own query client when there is one. A hosted model is answered by an {@link OpenAiEmbedder} built
 * the first time it is asked for, at the endpoint {@code suci.search.embed.hosted.*} names, and kept: one per hosted model, so the model in use
 * and the one being moved to can both be reached during a switch.
 *
 * <p>Building one sends nothing. It refuses, each with one sentence: no endpoint named; an identity whose hash is not the model's; under the
 * production profile, residency {@code external} without the owner's signature over this host, residency and identity ({@link EmbedAllowance}).
 * Its first canary runs on a virtual thread; until it passes, queries are not sent and the passage path checks first.
 *
 * <p>Every hosted embedder is put behind the model gate (an APPROVED card for its identity hash in production), as the bean is.
 *
 * <p>Thread-safe: the built embedders are in a {@link ConcurrentHashMap} ({@code computeIfAbsent} builds each once); every other field is final.
 */
public final class NodeEmbedders implements EmbedderRegistry {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(NodeEmbedders.class);
    /** The audit action of a hosted model whose canary moved. */
    public static final String DRIFT = "embed.model.drift";
    /** The audit action of passages sent to a hosted endpoint (one per job), and of a key the endpoint refused. */
    public static final String SEND = "embed.hosted.send";

    /** A hosted model's embedder, and what callers get: the same behind the gate. */
    private record Built(OpenAiEmbedder raw, Embedder gated) {
    }

    private final EmbedSettings settings;
    private final Embedder file;
    private final Embedder fileQueries;
    private final DataSource ds;
    private final PgAudit audit;
    private final EmbedStatus status;
    private final Supplier<ModelGate> gate;
    private final boolean production;
    private final String principal;
    private final ConcurrentHashMap<String, Built> hosted = new ConcurrentHashMap<>();
    /** The last refusal said for each hosted model that could not be built. */
    private final ConcurrentHashMap<String, String> refusals = new ConcurrentHashMap<>();

    /**
     * @param file        the node's file embedder (behind the gate), or null in mode off
     * @param fileQueries the embedder for queries of the file model (the worker's own client, or {@code file} itself), or null; closed here
     *                    when it is not {@code file}
     * @param gate        the model gate, or null (tests)
     */
    public NodeEmbedders(EmbedSettings settings, Embedder file, Embedder fileQueries, DataSource ds, PgAudit audit, EmbedStatus status,
            Supplier<ModelGate> gate, boolean production, String nodeId) {
        this.settings = settings;
        this.file = file;
        this.fileQueries = fileQueries;
        this.ds = ds;
        this.audit = audit;
        this.status = status;
        this.gate = gate;
        this.production = production;
        this.principal = "node:" + nodeId;
    }

    @Override
    public Embedder forModel(PgVectors.Model model) {
        if (!model.hosted()) {
            if (file == null) {
                throw new Embedder.Unavailable("This node runs no embedding model file (suci.search.embed.mode is off).");
            }
            return file;
        }
        return hosted(model).gated();
    }

    @Override
    public Embedder forQueries(PgVectors.Model model) {
        if (!model.hosted()) {
            if (fileQueries == null) {
                throw new Embedder.Unavailable("This node runs no embedding model file (suci.search.embed.mode is off).");
            }
            return fileQueries;
        }
        return hosted(model).gated();
    }

    @Override
    public String endpointHost(PgVectors.Model model) {
        return model.hosted() && settings.hostedOn() ? settings.hosted().endpoint().host() : "";
    }

    @Override
    public boolean on() {
        return file != null && file.usable() || settings.hostedOn();
    }

    @Override
    public void check(PgVectors.Model model) {
        if (model.hosted()) {
            hosted(model).raw().verify();
        } else {
            forModel(model);
        }
    }

    /**
     * Under the production profile, why the hosted model in use may not run here (residency external without the owner's signature over it), or
     * null. Checked at start, so such a node refuses to start; a model being moved to is checked when it is first asked for.
     */
    String startRefusal(PgVectors.Model inUse) {
        if (!production || !inUse.hosted() || !settings.hostedOn()) {
            return null;
        }
        EmbedSettings.Hosted h = settings.hosted();
        if (!Residencies.EXTERNAL.equals(h.endpoint().residency())) {
            return null;
        }
        return EmbedAllowance.refusal(h.allowExternal(), h.allowExternalSignature(), h.ownerPublicKeyFile(), h.endpoint().host(), Residencies.EXTERNAL,
                inUse.sha256());
    }

    /** Whether an embedder sends its texts to a hosted endpoint (whose sends are audited one line per job). */
    static boolean reachesEndpoint(Embedder.Info info) {
        return OpenAiEmbedder.PATH.equals(info.path());
    }

    private Built hosted(PgVectors.Model model) {
        Built b = hosted.get(model.id());
        return b != null ? b : hosted.computeIfAbsent(model.id(), id -> build(model));
    }

    /** Builds a hosted model's embedder, or refuses with one sentence (nothing is stored, so the next ask tries again). */
    private Built build(PgVectors.Model model) {
        EmbedSettings.Hosted h = settings.hosted();
        if (h == null) {
            throw new Embedder.Unavailable("No hosted endpoint is named on this node (suci.search.embed.hosted.base-url), so the hosted model " + model.id()
                    + " embeds nothing here.");
        }
        HostedSettings endpoint = h.endpoint();
        HostedIdentity identity;
        List<float[]> canary;
        try {
            identity = HostedIdentity.parse(model.identity());
            if (!identity.sha256().equals(model.sha256()) || identity.dimensions() != model.dimensions()) {
                throw new IllegalArgumentException("The hosted model " + model.id() + "'s identity is not the one its hash and size pin.");
            }
            canary = Canary.parse(canary(model.id()), identity.dimensions());
        } catch (IllegalArgumentException e) {
            refused(model, e.getMessage());
            throw new Embedder.Unavailable(e.getMessage());
        }
        if (production && Residencies.EXTERNAL.equals(endpoint.residency())) {
            String why = EmbedAllowance.refusal(h.allowExternal(), h.allowExternalSignature(), h.ownerPublicKeyFile(), endpoint.host(), Residencies.EXTERNAL,
                    identity.sha256());
            if (why != null) {
                refused(model, why);
                throw new Embedder.Unavailable(why);
            }
        }
        OpenAiEmbedder raw;
        try {
            raw = OpenAiEmbedder.open(endpoint, identity, canary, settings.hostedSettings(), events(model, endpoint));
        } catch (HostedException e) {
            refused(model, e.getMessage());
            throw new Embedder.Unavailable(e.getMessage());
        }
        status.hosted(Map.of("path", OpenAiEmbedder.PATH, "residency", endpoint.residency(), "host", endpoint.host(), "model", model.id(),
                "identitySha256", identity.sha256(), "dimensions", identity.dimensions()));
        LOG.info("Embeddings: the hosted model {} is reached at {} ({}); its canary is checked before anything else is sent", model.id(), endpoint.host(),
                endpoint.residency());
        Thread.ofVirtual().name("embed-canary-" + model.id()).start(() -> {
            try {
                raw.verify();
            } catch (Embedder.Unavailable e) {
                LOG.warn("Embeddings: the hosted model {} was not checked at start: {}", model.id(), e.getMessage());
            }
        });
        refusals.remove(model.id());
        return new Built(raw, gate == null ? raw : new Gated(raw, gate));
    }

    /** Said once per model and sentence: a refusal is asked again on every publish, and is not logged every time. */
    private void refused(PgVectors.Model model, String sentence) {
        if (!sentence.equals(refusals.put(model.id(), sentence))) {
            LOG.error("Embeddings: the hosted model {} cannot be used: {}", model.id(), sentence);
            status.hostedFailed(sentence);
        }
    }

    private String canary(String modelId) {
        return Jdbc.tx(ds, c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT canary::text FROM embed_models WHERE model_id = ?")) {
                ps.setString(1, modelId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            }
        });
    }

    /** What the hosted embedder tells the node: status, audit (hashes and counts, never text) and usage. */
    private OpenAiEmbedder.Events events(PgVectors.Model model, HostedSettings endpoint) {
        String where = "model=" + model.id() + " sha256=" + model.sha256() + " host=" + endpoint.host() + " residency=" + endpoint.residency();
        return new OpenAiEmbedder.Events() {
            @Override
            public void used(Embedder.Kind kind, int requests, int texts, long tokens, int failures) {
                Thread.ofVirtual().start(() -> usage(model.id(), kind, requests, texts, tokens, failures));
            }

            @Override
            public void unauthorized(String sentence) {
                LOG.error("Embeddings: {}", sentence);
                status.hostedFailed(sentence);
                record(SEND, where + " key=refused", "FAILED");
            }

            @Override
            public void failed(String sentence) {
                LOG.warn("Embeddings: {}", sentence);
                status.hostedFailed(sentence);
            }

            @Override
            public void verified(double least) {
                LOG.info("Embeddings: the hosted model {} gave its canary's vectors (least cosine {})", model.id(), String.format(java.util.Locale.ROOT,
                        "%.5f", least));
                status.hostedWell();
            }

            @Override
            public void drifted(double least, String sentence) {
                LOG.error("Embeddings: {}", sentence);
                status.hostedFailed(sentence);
                record(DRIFT, where + " least=" + String.format(java.util.Locale.ROOT, "%.5f", least), "FAILED");
            }
        };
    }

    private void record(String action, String target, String outcome) {
        try {
            audit.record(principal, action, target, outcome, false);
        } catch (RuntimeException e) {
            LOG.warn("Embeddings: the audit line {} {} was not written: {}", action, outcome, e.getMessage());
        }
    }

    private void usage(String modelId, Embedder.Kind kind, int requests, int texts, long tokens, int failures) {
        try {
            Jdbc.tx(ds, c -> {
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO embed_usage (day, model_id, kind, requests, texts, tokens, failures) "
                        + "VALUES ((now() AT TIME ZONE 'UTC')::date, ?, ?, ?, ?, ?, ?) ON CONFLICT (day, model_id, kind) DO UPDATE SET "
                        + "requests = embed_usage.requests + EXCLUDED.requests, texts = embed_usage.texts + EXCLUDED.texts, "
                        + "tokens = embed_usage.tokens + EXCLUDED.tokens, failures = embed_usage.failures + EXCLUDED.failures")) {
                    ps.setString(1, modelId);
                    ps.setString(2, kind.name());
                    ps.setLong(3, requests);
                    ps.setLong(4, texts);
                    ps.setLong(5, tokens);
                    ps.setLong(6, failures);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (RuntimeException e) {
            LOG.debug("Embeddings: usage was not counted: {}", e.getMessage());
        }
    }

    @Override
    public void close() {
        hosted.values().forEach(b -> b.raw().close());
        hosted.clear();
        if (fileQueries != null && fileQueries != file) {
            fileQueries.close();
        }
    }

    /** Embeds nothing under a model with no APPROVED card in production; the hold travels as the cause, so a query falls back and a job waits. */
    static final class Gated implements Embedder {
        private final Embedder delegate;
        private final Supplier<ModelGate> gate;

        Gated(Embedder delegate, Supplier<ModelGate> gate) {
            this.delegate = delegate;
            this.gate = gate;
        }

        @Override
        public Answer embed(List<Text> texts, Kind kind, Pin pin) {
            ModelGate g = gate.get();
            if (g != null) {
                try {
                    g.require("EMBED", pin.sha256(), "embedding model");
                } catch (ModelHeld h) {
                    throw new Unavailable(h.getMessage(), h.retryAfter(), h);
                }
            }
            return delegate.embed(texts, kind, pin);
        }

        @Override
        public Info info() {
            return delegate.info();
        }

        @Override
        public boolean usable() {
            return delegate.usable();
        }

        @Override
        public void close() {
            delegate.close();
        }
    }
}
