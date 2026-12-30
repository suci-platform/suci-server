// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.models.ModelGate;
import com.ash.suci.app.profile.ProductionProfile;
import com.ash.suci.app.tier2.EmbedClient;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.embed.Embedder;
import com.ash.suci.embed.ModelFolder;
import com.ash.suci.embed.OnnxEmbedder;
import com.ash.suci.hosted.Residencies;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.persistence.PgVectors;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * The embedder and the embed job (Sprint 11). Mode {@code in-server} (the default) loads the pinned model in the background, so the start is
 * not delayed, and writes one audit line, {@code embed.model.load}: ALLOWED when the verified model is loaded, FAILED with the one sentence
 * that says why not; search then answers by words and concepts, and the next start tries again. Mode {@code worker} is as before S11. A node
 * without an embedder (mode {@code off}, or an in-server one whose models folder is absent at start, and no hosted endpoint) neither queues the
 * job nor takes one.
 *
 * <p>S15: the {@link EmbedderRegistry} ({@link NodeEmbedders}) answers every model, file or hosted, and the job and the query path ask it. A
 * hosted endpoint is used only when {@code suci.search.embed.hosted.base-url} names one (off by default), only for a hosted model the database
 * has in use or is moving to, and only for passages {@link EmbedPolicy} allows. Under the production profile a node with an {@code external}
 * endpoint refuses to start without the owner's allowance, or when the hosted model in use is not covered by the owner's signature.
 */
@Configuration
public class EmbedConfiguration {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(EmbedConfiguration.class);
    public static final String AUDIT_ACTION = "embed.model.load";

    @Bean
    EmbedSettings embedSettings(Environment env) {
        EmbedSettings s = EmbedSettings.from(env::getProperty);
        if (s.remote() && !env.getProperty(EmbedSettings.ALLOW_PLAINTEXT_REMOTE, Boolean.class, false)) {
            String refusal = EmbedSettings.PREFIX + "endpoint " + s.endpoint() + " is not on this host and the connection is plaintext; set "
                    + EmbedSettings.ALLOW_PLAINTEXT_REMOTE + "=true only if the network between them is trusted";
            if (ProductionProfile.production(env)) {
                throw new IllegalStateException(ProductionProfile.message(List.of(refusal)));
            }
            LOG.warn("Embeddings: {} (refused under the production profile)", refusal);
        }
        if (s.hostedOn() && Residencies.EXTERNAL.equals(s.hosted().endpoint().residency()) && !s.hosted().allowExternal()
                && ProductionProfile.production(env)) {
            throw new IllegalStateException(ProductionProfile.message(List.of("the hosted embedding endpoint at " + s.hosted().endpoint().host()
                    + " is external, which is refused in production unless " + EmbedSettings.ALLOW_EXTERNAL + " is true and signed by the owner")));
        }
        return s;
    }

    @Bean(destroyMethod = "close")
    EmbedClient embedClient(EmbedSettings s) {
        return s.worker() ? new EmbedClient(s.endpoint(), s.concurrency(), s.deadline(), s.attempts(), s.backoff()) : null;
    }

    /** What the node's status says about the embedder. */
    @Bean
    EmbedStatus embedStatus(EmbedSettings s, DataSource ds) {
        return new EmbedStatus(s.mode().text, ds);
    }

    /** Whether a passage may be sent to an embedder of a residency (S15 §2): sealed content to local only, then the nearest policy. */
    @Bean
    EmbedPolicy embedPolicy(DataSource ds) {
        return new EmbedPolicy(ds);
    }

    /**
     * Every model this node needs, file or hosted (S15). Under the production profile, a hosted model in use at an external endpoint that the
     * owner's signature does not cover stops the start, in one sentence.
     */
    @Bean(destroyMethod = "close")
    EmbedderRegistry embedderRegistry(EmbedSettings s, ObjectProvider<Embedder> embedder, DataSource ds, PgAudit audit, EmbedStatus status,
            ObjectProvider<ModelGate> gate, SuciConfig config, Environment env) {
        Embedder file = embedder.getIfAvailable();
        Embedder fileQueries = s.inServer() ? file : s.worker() ? new NodeEmbedders.Gated(new WorkerEmbedder(new EmbedClient(s.endpoint(), 4,
                QueryVectors.PATIENCE, 1, java.time.Duration.ofMillis(1)), s.remote()), gate::getIfAvailable) : null;
        boolean production = ProductionProfile.production(env);
        NodeEmbedders registry = new NodeEmbedders(s, file, fileQueries, ds, audit, status, gate::getIfAvailable, production, config.node().id());
        if (production && s.hostedOn()) {
            String refusal;
            try {
                refusal = registry.startRefusal(Jdbc.tx(ds, PgVectors::model));
            } catch (RuntimeException e) {
                refusal = null;                                  // no schema yet: the node's own start checks say so
            }
            if (refusal != null) {
                registry.close();
                throw new IllegalStateException(ProductionProfile.message(List.of(refusal)));
            }
        }
        return registry;
    }

    @Bean(destroyMethod = "close")
    Embedder embedder(EmbedSettings s, ObjectProvider<EmbedClient> client, EmbedStatus status, DataSource ds, PgAudit audit, SuciConfig config) {
        return switch (s.mode()) {
            case WORKER -> {
                status.ready(Map.of("endpoint", s.endpoint()));
                yield new WorkerEmbedder(client.getObject(), s.remote());
            }
            case OFF -> {
                status.off();
                yield null;
            }
            case IN_SERVER -> {
                String node = config.node().id();
                String principal = "node:" + node;
                var settings = new OnnxEmbedder.Settings(s.modelsDir(), s.cacheDir(), node, s.queryThreads(), s.passageThreads(), QueryVectors.PATIENCE);
                yield OnnxEmbedder.start(settings, () -> fileModel(ds), new OnnxEmbedder.Outcome() {
                    @Override
                    public void loaded(Embedder.Facts f, ModelFolder.Ready r, long millis) {
                        LOG.info("Embeddings: the model {} was loaded in this server from {} ({}, {} ms; {} query and {} passage threads)", r.model().getParent()
                                .getParent().getFileName(), r.model(), r.joined() ? "joined from its pieces" : "the joined file of an earlier start", millis,
                                s.queryThreads(), s.passageThreads());
                        status.ready(Map.of("model", r.model().getParent().getParent().getFileName().toString(), "modelSha256", f.sha256(),
                                "onnxruntime", f.runtime().getOrDefault("onnxruntime", ""), "queryThreads", s.queryThreads(), "passageThreads",
                                s.passageThreads()));
                        record(audit, principal, r.model().getParent().getParent().getFileName() + " " + f.sha256(), "ALLOWED");
                    }

                    @Override
                    public void failed(String sentence, Throwable cause) {
                        LOG.error("Embeddings: {}", sentence, LOG.isDebugEnabled() ? cause : null);
                        status.failed(sentence);
                        record(audit, principal, sentence, "FAILED");
                    }
                });
            }
        };
    }

    /**
     * The file model this node loads: the model in use when it is a file; while a hosted model is in use, the newest file model (the one a
     * switch back would use), so the in-server path stays ready and nothing is sent twice.
     */
    static OnnxEmbedder.Pin fileModel(DataSource ds) {
        return Jdbc.tx(ds, c -> {
            try (java.sql.PreparedStatement ps = c.prepareStatement("SELECT model_id, sha256 FROM embed_models WHERE kind = 'file' "
                    + "ORDER BY (model_id = embed_model_used()) DESC, added_at DESC, model_id LIMIT 1"); java.sql.ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new java.sql.SQLException("there is no embedding model file in embed_models");
                }
                return new OnnxEmbedder.Pin(rs.getString(1), rs.getString(2));
            }
        });
    }

    private static void record(PgAudit audit, String principal, String target, String outcome) {
        try {
            audit.record(principal, AUDIT_ACTION, target, outcome, false);
        } catch (RuntimeException e) {
            LOG.warn("Embeddings: the audit line {} {} was not written: {}", AUDIT_ACTION, outcome, e.getMessage());
        }
    }

    @Bean(destroyMethod = "close")
    QueryVectors queryVectors(EmbedderRegistry embedders) {
        return new QueryVectors(embedders);
    }

    @Bean
    EmbedJob embedJob(EmbedSettings s, ObjectProvider<Embedder> embedder, EmbedderRegistry embedders, EmbedPolicy policy, EmbedStatus status, PgAudit audit,
            SuciConfig config, PgEditionKeys keys, DataSource ds) {
        Embedder e = embedder.getIfAvailable();
        boolean file = e != null && !(s.inServer() && !Files.isDirectory(s.modelsDir()));
        if (!file && !s.hostedOn()) {
            return null;            // a node without an embedder neither queues the job nor takes one
        }
        return new EmbedJob(embedders, policy, status, audit, config.node().id(), keys, ds, s.batch());
    }
}
