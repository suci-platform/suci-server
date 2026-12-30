// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.core.CallNumber;
import com.ash.suci.embed.Embedder;
import com.ash.suci.embed.hosted.Canary;
import com.ash.suci.embed.hosted.HostedIdentity;
import com.ash.suci.embed.hosted.OpenAiEmbedder;
import com.ash.suci.hosted.HostedException;
import com.ash.suci.hosted.Residencies;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgVectors;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import javax.sql.DataSource;

/**
 * The model switch's operations (S15 §3), for the API and {@code suci-admin search …}: the models and their coverage, a proposal to add one
 * (taking a hosted model's canary from the endpoint), a proposal to switch, the re-embed alongside, and dropping a model's old vectors. Who may
 * ask is the controller's business; what is done, and its audit line, is this class's. Every field is final; safe on any thread.
 */
public final class SearchModels {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(SearchModels.class);

    public static final String REINDEX = "search.reembed";
    public static final String DROP = "search.model.drop-vectors";
    /** Rows deleted per statement when old vectors are dropped, and how long one request goes on deleting. */
    private static final int DROP_BATCH = 20_000;
    private static final long DROP_MILLIS = 20_000;

    /**
     * Where a model's texts go from this node: {@code host} (empty in this server or the worker) and {@code residency}. From launch settings,
     * never the database.
     */
    public record Reach(String host, String residency) {
        public Reach {
            residency = Residencies.of(residency);
        }
    }

    private final DataSource ds;
    private final EmbedSettings settings;
    private final EmbedderRegistry embedders;
    private final PgAdminChanges changes;
    private final PgAudit audit;

    /** @param embedders the node's embedders, or null where none is built (then a hosted model cannot be checked, and a re-embed is refused) */
    public SearchModels(DataSource ds, EmbedSettings settings, EmbedderRegistry embedders, PgAdminChanges changes, PgAudit audit) {
        this.ds = ds;
        this.settings = settings;
        this.embedders = embedders;
        this.changes = changes;
        this.audit = audit;
    }

    /** Where each model's texts go from a node with these settings: a file model stays local; a hosted one goes to the endpoint named, if any. */
    public static Function<PgVectors.Model, Optional<Reach>> reach(EmbedSettings s) {
        return m -> !m.hosted() ? Optional.of(new Reach("", Residencies.LOCAL))
                : s != null && s.hostedOn() ? Optional.of(new Reach(s.hosted().endpoint().host(), s.hosted().endpoint().residency())) : Optional.empty();
    }

    /** Every model, the one in use first marked; with {@code coverage}, how many of the passages policy lets go to it have its vector. */
    public List<Map<String, Object>> list(boolean coverage) {
        Function<PgVectors.Model, Optional<Reach>> reach = reach(settings);
        return Jdbc.tx(ds, c -> {
            String inUse = PgVectors.model(c).id();
            List<Map<String, Object>> out = new ArrayList<>();
            java.util.function.Supplier<EmbedPolicies.Counts> all = new java.util.function.Supplier<>() {
                private EmbedPolicies.Counts counted;                 // every passage, counted once per list, confined to this call

                @Override
                public EmbedPolicies.Counts get() {
                    if (counted == null) {
                        try {
                            counted = EmbedPolicies.allowed(c, Residencies.LOCAL, null);
                        } catch (SQLException e) {
                            LOG.warn("Search: the passages could not be counted: {}", e.getMessage());
                            throw new IllegalStateException("The passages could not be counted.", e);
                        }
                    }
                    return counted;
                }
            };
            for (PgVectors.Model m : PgVectors.all(c)) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("modelId", m.id());
                row.put("kind", m.kind());
                row.put("dimensions", m.dimensions());
                row.put("sha256", m.sha256());
                row.put("inUse", m.id().equals(inUse));
                Optional<Reach> r = reach.apply(m);
                row.put("residency", r.map(Reach::residency).orElse(null));     // null: this node reaches no endpoint for it
                row.put("host", r.map(Reach::host).filter(h -> !h.isEmpty()).orElse(null));
                if (coverage && r.isPresent()) {
                    EmbedPolicies.Counts n = EmbedPolicies.allowed(c, r.get().residency(), m.id());
                    row.put("passagesAllowed", n.passages());
                    row.put("covered", n.covered());
                    row.put("coveragePercent", n.percent());
                    row.put("tokensEstimated", n.tokens() * (n.passages() - n.covered()) / Math.max(1, n.passages()));
                    // passages policy or the sealed-content rule keeps from this model: they get no vector of it (review L8)
                    row.put("passagesKeptInside", all.get().passages() - n.passages());
                }
                out.add(row);
            }
            return out;
        });
    }

    /**
     * Proposes {@code search.model.add} for a hosted model: its identity, hashed as the server hashes it ({@link HostedIdentity}), and its
     * canary taken now from this node's endpoint ({@link OpenAiEmbedder#takeCanary}: the eight public sentences and nothing else). The
     * caller has checked that {@code who} may propose it, so nothing is sent for someone who may not.
     *
     * @throws IllegalArgumentException an identity Sūci cannot run (400)
     * @throws IllegalStateException    no endpoint on this node, or it gave no canary (409)
     */
    public UUID proposeHosted(String modelId, String identityJson, String licence, String reason, String who) {
        HostedIdentity identity = HostedIdentity.parse(identityJson);
        if (!settings.hostedOn()) {
            throw new IllegalStateException("No hosted endpoint is named on this node (suci.search.embed.hosted.base-url), so its canary cannot be taken.");
        }
        List<float[]> canary;
        try {
            canary = OpenAiEmbedder.takeCanary(settings.hosted().endpoint(), identity, settings.hostedSettings());
        } catch (HostedException | Embedder.Unavailable | Embedder.Refused e) {
            LOG.warn("Embeddings: no canary for the proposed model {}: {}", modelId, e.getMessage());
            throw new IllegalStateException("The endpoint gave no canary for " + modelId + ", so it was not proposed; the node's log says why.");
        }
        return changes.propose(SearchModelChange.ADD, SearchModelChange.Add.hosted(modelId, identity.canonical(), Canary.json(canary), licence), reason, who);
    }

    /** Proposes {@code search.model.add} for a model file. */
    public UUID proposeFile(String modelId, String sha256, int dimensions, String licence, String reason, String who) {
        return changes.propose(SearchModelChange.ADD, SearchModelChange.Add.file(modelId, sha256, dimensions, licence), reason, who);
    }

    /** Proposes {@code search.model.set}. */
    public UUID proposeUse(String modelId, String reason, String who) {
        return changes.propose(SearchModelChange.SET, SearchModelChange.Use.payload(modelId), reason, who);
    }

    /**
     * The re-embed alongside (S15 §3.2): checks the model now ({@link EmbedderRegistry#check}: a hosted model embeds its canary again and is
     * refused if it moved), then queues {@code search.reembed} for every Edition at or under each node with a passage that lacks the model's
     * vector and that policy lets go to it, skipping those already queued. Returns how many were queued; audited {@code search.reindex}.
     *
     * @throws IllegalArgumentException no such model (400)
     * @throws IllegalStateException    the model cannot be reached from this node, or its canary moved (409): nothing is queued
     */
    public int reindex(String modelId, List<CallNumber> nodes, String who) {
        String target = "model=" + modelId + " under=" + String.join(";", nodes.stream().map(CallNumber::toString).toList());
        PgVectors.Model model = Jdbc.tx(ds, c -> PgVectors.byId(c, modelId)).orElseThrow(() -> {
            audit.record(who, REINDEX, target, "FAILED", false);          // nobody was refused a right: the model is not there (review L15)
            return new IllegalArgumentException("There is no embedding model " + modelId + ".");
        });
        Optional<Reach> r = reach(settings).apply(model);
        try {
            if (embedders == null || r.isEmpty()) {
                throw new Embedder.Unavailable("This node cannot embed with " + modelId + ".");
            }
            embedders.check(model);                                         // the canary, before anything is queued (S15 §1)
        } catch (Embedder.Unavailable | Embedder.Refused e) {
            audit.record(who, REINDEX, target, "FAILED", false);
            LOG.warn("Embeddings: the re-embed with {} was not started: {}", modelId, e.getMessage());
            throw new IllegalStateException("The re-embed with " + modelId + " was not started, because this node cannot reach the model or its canary moved.");
        }
        int queued = 0;
        try {
            for (CallNumber n : nodes) {
                queued += queue(model, r.get().residency(), n, who);
            }
        } catch (RuntimeException e) {
            audit.record(who, REINDEX, target, "FAILED", false);
            throw e;
        }
        audit.record(who, REINDEX, target + " queued=" + queued, "ALLOWED", false);
        return queued;
    }

    private int queue(PgVectors.Model model, String residency, CallNumber under, String who) {
        int rank = Residencies.rank(residency);
        return Jdbc.tx(ds, c -> {
            int n;
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO work_queue (kind, partition_key, payload) SELECT ?, cc.card_id::text, "
                    + "jsonb_build_object('card', cc.card_id, 'kind', ?::text, 'model', ?::text, 'by', ?::text) FROM catalog_cards cc "
                    + "JOIN library_nodes n ON n.node_id = cc.volume_node_id JOIN chunk_state s ON s.card_id = cc.card_id "
                    + "WHERE n.ltree_path <@ ?::ltree AND s.passages > 0"
                    // rule 1, then the node's policy: an Edition kept inside is not queued (the job would close it unsent anyway)
                    + com.ash.suci.persistence.PgEmbedPolicies.allowed(rank)
                    + " AND EXISTS (SELECT 1 FROM catalog_chunks k WHERE k.card_id = cc.card_id AND NOT EXISTS (SELECT 1 FROM chunk_vectors v "
                    + "WHERE v.chunk_id = k.chunk_id AND v.model_id = ?)) "
                    + "AND NOT EXISTS (SELECT 1 FROM work_queue q WHERE q.partition_key = cc.card_id::text AND q.kind = ? AND q.state IN ('READY','CLAIMED') "
                    + "AND q.payload ->> 'model' = ?) ORDER BY cc.card_no")) {
                ps.setString(1, ReembedJob.KIND);
                ps.setString(2, ReembedJob.KIND);
                ps.setString(3, model.id());
                ps.setString(4, who);
                ps.setString(5, under.ltree());
                ps.setString(6, model.id());
                ps.setString(7, ReembedJob.KIND);
                ps.setString(8, model.id());
                n = ps.executeUpdate();
            }
            if (n > 0) {
                try (PreparedStatement notify = c.prepareStatement("SELECT pg_notify('suci_work', ?)")) {
                    notify.setString(1, ReembedJob.KIND);
                    notify.execute();
                }
            }
            return n;
        });
    }

    /** What one drop request did: rows deleted, and whether any remain (ask again). */
    public record Dropped(long dropped, boolean more) {
    }

    /**
     * Deletes a model's old vectors from {@code chunk_vectors}, in batches, for up to 20 seconds; the model stays in {@code embed_models}, so a
     * re-embed can make them again. Refused for the model in use. Audited {@code search.model.drop-vectors} with the count.
     */
    public Dropped dropVectors(String modelId, String who) {
        PgVectors.Model model = Jdbc.tx(ds, c -> PgVectors.byId(c, modelId)).orElseThrow(() -> new IllegalArgumentException("There is no embedding model "
                + modelId + "."));
        if (Jdbc.tx(ds, c -> PgVectors.model(c).id()).equals(model.id())) {
            audit.record(who, DROP, "model=" + modelId, "DENIED", false);
            throw new IllegalStateException("The vectors of " + modelId + " are in use; switch to another model before dropping them.");
        }
        long dropped = 0;
        long until = System.nanoTime() + DROP_MILLIS * 1_000_000;
        boolean more = true;
        try {
            while (more && System.nanoTime() - until < 0) {
                int n = Jdbc.tx(ds, c -> delete(c, model.id()));
                dropped += n;
                more = n == DROP_BATCH;
            }
        } catch (RuntimeException e) {
            audit.record(who, DROP, "model=" + modelId + " dropped=" + dropped, "FAILED", false);
            throw e;
        }
        audit.record(who, DROP, "model=" + modelId + " dropped=" + dropped + (more ? " more" : ""), "ALLOWED", false);
        return new Dropped(dropped, more);
    }

    private static int delete(Connection c, String model) throws SQLException {
        // the switch could have been approved between the check and here: the model in use is asked again in the same statement
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM chunk_vectors WHERE model_id = ? AND model_id <> (SELECT embed_model_used()) AND chunk_id IN "
                + "(SELECT chunk_id FROM chunk_vectors WHERE model_id = ? LIMIT " + DROP_BATCH + ")")) {
            ps.setString(1, model);
            ps.setString(2, model);
            return ps.executeUpdate();
        }
    }

    /** Whether a model is in {@code embed_models} (for 404 against 400 in the controller). */
    public boolean exists(String modelId) {
        return Jdbc.tx(ds, c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM embed_models WHERE model_id = ?")) {
                ps.setString(1, modelId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        });
    }
}
