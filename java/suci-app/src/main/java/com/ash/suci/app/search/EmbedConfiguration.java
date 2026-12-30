// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.profile.ProductionProfile;
import com.ash.suci.app.tier2.EmbedClient;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.embed.Embedder;
import com.ash.suci.embed.ModelFolder;
import com.ash.suci.embed.OnnxEmbedder;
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
 * without an embedder (mode {@code off}, or an in-server one whose models folder is absent at start) neither queues the job nor takes one.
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
        return s;
    }

    @Bean(destroyMethod = "close")
    EmbedClient embedClient(EmbedSettings s) {
        return s.worker() ? new EmbedClient(s.endpoint(), s.concurrency(), s.deadline(), s.attempts(), s.backoff()) : null;
    }

    /** What the node's status says about the embedder. */
    @Bean
    EmbedStatus embedStatus(EmbedSettings s) {
        return new EmbedStatus(s.mode().text);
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
                yield OnnxEmbedder.start(settings, () -> {
                    PgVectors.Model m = Jdbc.tx(ds, PgVectors::model);
                    return new OnnxEmbedder.Pin(m.id(), m.sha256());
                }, new OnnxEmbedder.Outcome() {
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

    private static void record(PgAudit audit, String principal, String target, String outcome) {
        try {
            audit.record(principal, AUDIT_ACTION, target, outcome, false);
        } catch (RuntimeException e) {
            LOG.warn("Embeddings: the audit line {} {} was not written: {}", AUDIT_ACTION, outcome, e.getMessage());
        }
    }

    @Bean(destroyMethod = "close")
    QueryVectors queryVectors(EmbedSettings s, ObjectProvider<Embedder> embedder) {
        return new QueryVectors(s, s.inServer() ? embedder.getIfAvailable() : null);
    }

    @Bean
    EmbedJob embedJob(EmbedSettings s, ObjectProvider<Embedder> embedder, PgEditionKeys keys, DataSource ds) {
        Embedder e = embedder.getIfAvailable();
        if (e == null || s.inServer() && !Files.isDirectory(s.modelsDir())) {
            return null;            // a node without an embedder neither queues the job nor takes one
        }
        return new EmbedJob(e, keys, ds, s.batch());
    }
}
