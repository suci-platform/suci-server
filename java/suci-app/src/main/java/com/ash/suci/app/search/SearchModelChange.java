// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.embed.hosted.Canary;
import com.ash.suci.embed.hosted.HostedIdentity;
import com.ash.suci.hosted.Residencies;
import com.ash.suci.llm.LlmGateway;
import com.ash.suci.persistence.PgVectors;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The two maker-checker kinds of a model switch (S15 §3), each proposed by someone holding {@code llm.manage} over the whole installation (as
 * {@code llm.policy.set} is) and applied when a second person approves. Both apply to the whole installation: one model is in use, never two.
 * <ul>
 * <li>{@link Add} ({@code search.model.add}): a model joins {@code embed_models}, a file pinned by its SHA-256 or a hosted model pinned by its
 * identity's hash ({@link HostedIdentity#canonical}, {@link HostedIdentity#sha256}) and its canary, which the proposal took from the endpoint
 * ({@link SearchModels#proposeAdd}) and which the checker is shown. Approval makes the model's index, empty. Nothing is embedded yet.</li>
 * <li>{@link Use} ({@code search.model.set}): the model readers search with. Refused while under 99% of the passages policy lets that model be
 * sent have its vector ({@code suci-admin search reindex --model}). On approval {@code embed_model_in_use} changes, and the
 * {@link ChunkIndexSweeper} refills readers' copy one document at a time. Going back is another {@code search.model.set}: old vectors stay
 * until an administrator drops them, so nothing is sent twice.</li>
 * </ul>
 * Where a model's texts go is the node's launch setting, never the database's, so the handlers are given {@link SearchModels.Reach}.
 */
public final class SearchModelChange {

    public static final String ADD = "search.model.add";
    public static final String SET = "search.model.set";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern MODEL_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,99}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    private SearchModelChange() {
    }

    /** A model as proposed: what {@code embed_models} will hold. {@code identity} and {@code canary} are JSON (hosted only). */
    public record Proposed(String modelId, String kind, String sha256, int dimensions, String identity, String canary, String licence) {
        public boolean hosted() {
            return PgVectors.Model.HOSTED.equals(kind);
        }

        public PgVectors.Model model() {
            return new PgVectors.Model(modelId, sha256, dimensions, kind, identity);
        }
    }

    /** {@code search.model.add}. */
    public static final class Add implements ChangeHandler {

        private static final Set<String> FIELDS = Set.of("modelId", "kind", "sha256", "dimensions", "identity", "canary", "licence");
        private final Function<PgVectors.Model, Optional<SearchModels.Reach>> reach;

        public Add(Function<PgVectors.Model, Optional<SearchModels.Reach>> reach) {
            this.reach = reach;
        }

        @Override
        public String kind() {
            return ADD;
        }

        @Override
        public String proposePermission() {
            return LlmGateway.MANAGE;
        }

        @Override
        public CallNumber scope(String payloadJson) {
            read(payloadJson);
            return null;
        }

        @Override
        public Optional<String> subject(String payloadJson) {
            return Optional.empty();
        }

        @Override
        public Description describe(Connection c, String payloadJson) throws SQLException {
            Proposed p = read(payloadJson);
            fresh(c, p);
            Map<String, Object> after = new LinkedHashMap<>();
            after.put("modelId", p.modelId());
            after.put("kind", p.kind());
            after.put("sha256", p.sha256());
            after.put("dimensions", p.dimensions());
            after.put("licence", p.licence());
            String where = "";
            Optional<SearchModels.Reach> r = reach.apply(p.model());
            if (p.hosted()) {
                after.put("identity", tree(p.identity()));
                after.put("canary", Canary.SENTENCES.size() + " vectors");
                if (r.isPresent()) {
                    // the token estimate for the passages policy lets go there now (S15 §3.1); counts for the whole installation only
                    EmbedPolicies.Counts n = EmbedPolicies.allowed(c, r.get().residency(), null);
                    after.put("host", r.get().host());
                    after.put("residency", r.get().residency());
                    after.put("passagesAllowed", n.passages());
                    after.put("tokensEstimated", n.tokens());
                    where = " at " + r.get().host() + " (" + r.get().residency() + "), about " + n.tokens() + " tokens for the " + n.passages()
                            + " passages policy lets go there now";
                }
            }
            return new Description("Add the " + p.kind() + " embedding model " + p.modelId() + " (" + p.dimensions() + " dimensions)" + where
                    + "; a hosted model is sent passage text unredacted, and text sent cannot be recalled.", write(Map.of("before", Map.of(), "after", after)));
        }

        /** Every model's id and hash: a model added meanwhile under the same name or hash makes the approval stale. */
        @Override
        public String basis(Connection c, String payloadJson) throws SQLException {
            StringBuilder b = new StringBuilder();
            for (PgVectors.Model m : PgVectors.all(c)) {
                b.append(m.id()).append(':').append(m.sha256()).append('\n');
            }
            return HostedIdentity.sha256(b.toString());
        }

        @Override
        public void apply(Connection c, String payloadJson, String approver) throws SQLException {
            Proposed p = read(payloadJson);
            fresh(c, p);
            ChangeHandler.Applying applying = ChangeHandler.applying(c);
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO embed_models (model_id, kind, sha256, identity, canary, dimensions, licence, added_by, "
                    + "change_id) VALUES (?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, ?, ?)")) {
                ps.setString(1, p.modelId());
                ps.setString(2, p.kind());
                ps.setString(3, p.sha256());
                ps.setString(4, p.identity());
                ps.setString(5, p.canary());
                ps.setInt(6, p.dimensions());
                ps.setString(7, p.licence());
                ps.setString(8, applying.proposer());
                ps.setObject(9, applying.changeId());
                ps.executeUpdate();
            }
            // the model's own HNSW index, empty: it holds off writes to chunk_index while it reads the table once (review L6; LIMITS says so). An
            // approval that cannot take the lock in 5 s (a bulk load is running) fails and is proposed again, so publishing never queues behind it
            try (java.sql.Statement st = c.createStatement()) {
                st.execute("SET LOCAL lock_timeout = '5s'");
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT embed_model_index(?)")) {
                ps.setString(1, p.modelId());
                ps.execute();
            }
        }

        /** Neither the name nor the hash is in use (IllegalStateException otherwise). */
        private static void fresh(Connection c, Proposed p) throws SQLException {
            try (PreparedStatement ps = c.prepareStatement("SELECT model_id FROM embed_models WHERE model_id = ? OR sha256 = ? LIMIT 1")) {
                ps.setString(1, p.modelId());
                ps.setString(2, p.sha256());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        throw new IllegalStateException("The embedding model " + rs.getString(1) + " already has this name or pins the same model.");
                    }
                }
            }
        }

        /** The payload of a file model. */
        public static String file(String modelId, String sha256, int dimensions, String licence) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("modelId", modelId);
            m.put("kind", PgVectors.Model.FILE);
            m.put("sha256", sha256);
            m.put("dimensions", dimensions);
            m.put("licence", licence);
            return write(m);
        }

        /** The payload of a hosted model: its identity as given, and the canary taken from the endpoint ({@link Canary#json}). */
        public static String hosted(String modelId, String identityJson, String canaryJson, String licence) {
            try {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("modelId", modelId);
                m.put("kind", PgVectors.Model.HOSTED);
                m.put("identity", JSON.readTree(identityJson));
                m.put("canary", JSON.readTree(canaryJson));
                m.put("licence", licence);
                return write(m);
            } catch (JsonProcessingException e) {
                throw new IllegalArgumentException("A hosted model's identity and canary are JSON.");
            }
        }

        /**
         * Reads a payload, or refuses it in one sentence (IllegalArgumentException). A hosted model's hash and size are its identity's, computed
         * here, never taken from the proposer.
         */
        public static Proposed read(String payloadJson) {
            JsonNode n = tree(payloadJson);
            for (var it = n.fieldNames(); it.hasNext();) {
                String f = it.next();
                if (!FIELDS.contains(f)) {
                    throw new IllegalArgumentException("A proposed embedding model has no field " + f + ".");
                }
            }
            String id = n.path("modelId").asText("");
            if (!MODEL_ID.matcher(id).matches()) {
                throw new IllegalArgumentException("modelId is 1 to 100 letters, digits, dots, dashes or underscores, starting with a letter or digit.");
            }
            String licence = n.path("licence").asText("").strip();
            if (licence.isEmpty() || licence.length() > 200) {
                throw new IllegalArgumentException("A proposed embedding model names its licence.");
            }
            String kind = n.path("kind").asText("");
            if (PgVectors.Model.FILE.equals(kind)) {
                if (n.has("identity") || n.has("canary")) {
                    throw new IllegalArgumentException("A file model has no identity or canary: its file's hash pins it.");
                }
                String sha = n.path("sha256").asText("");
                JsonNode d = n.path("dimensions");
                if (!SHA256.matcher(sha).matches()) {
                    throw new IllegalArgumentException("A file model is pinned by its file's SHA-256, 64 lower-case hex digits.");
                }
                if (!d.isIntegralNumber() || !d.canConvertToInt() || d.intValue() < 128 || d.intValue() > 2000) {
                    throw new IllegalArgumentException("An embedding model has 128 to 2,000 dimensions.");
                }
                return new Proposed(id, kind, sha, d.intValue(), null, null, licence);
            }
            if (PgVectors.Model.HOSTED.equals(kind)) {
                if (n.has("sha256") || n.has("dimensions")) {
                    throw new IllegalArgumentException("A hosted model's hash and size are its identity's; do not give them.");
                }
                if (!n.path("identity").isObject()) {
                    throw new IllegalArgumentException("A hosted model is given by its identity, a JSON object.");
                }
                HostedIdentity identity = HostedIdentity.parse(n.get("identity").toString());
                String canary = n.path("canary").toString();
                Canary.parse(canary, identity.dimensions());            // eight vectors of the model's size, or refused
                return new Proposed(id, kind, identity.sha256(), identity.dimensions(),
                        identity.canonical(), canary, licence);
            }
            throw new IllegalArgumentException("An embedding model's kind is file or hosted.");
        }
    }

    /** {@code search.model.set}. */
    public static final class Use implements ChangeHandler {

        private final Function<PgVectors.Model, Optional<SearchModels.Reach>> reach;

        public Use(Function<PgVectors.Model, Optional<SearchModels.Reach>> reach) {
            this.reach = reach;
        }

        @Override
        public String kind() {
            return SET;
        }

        @Override
        public String proposePermission() {
            return LlmGateway.MANAGE;
        }

        @Override
        public CallNumber scope(String payloadJson) {
            modelId(payloadJson);
            return null;
        }

        @Override
        public Optional<String> subject(String payloadJson) {
            return Optional.empty();
        }

        @Override
        public Description describe(Connection c, String payloadJson) throws SQLException {
            String id = modelId(payloadJson);
            PgVectors.Model next = PgVectors.byId(c, id).orElseThrow(() -> new IllegalArgumentException("There is no embedding model " + id + "."));
            PgVectors.Model now = PgVectors.model(c);
            if (now.id().equals(next.id())) {
                throw new IllegalStateException("The embedding model " + id + " is already in use.");
            }
            SearchModels.Reach r = reach.apply(next).orElseThrow(() -> new IllegalStateException("This node reaches no endpoint for the hosted model "
                    + id + ", so the switch cannot be judged here."));
            EmbedPolicies.Counts n = EmbedPolicies.allowed(c, r.residency(), next.id());
            long keptInside = EmbedPolicies.allowed(c, Residencies.LOCAL, null).passages() - n.passages();
            if (n.passages() == 0 && keptInside > 0) {
                // review L5: no passage may go to it, so meaning would find nothing while every query is sent
                throw new IllegalStateException("No passage may be sent to " + id + " under the policies in force, so a switch to it would find nothing by "
                        + "meaning; widen a policy first.");
            }
            if (!n.enough()) {
                throw new IllegalStateException("Only " + n.percent() + "% of the passages that may go to " + id + " have its vector, under the 99% a switch "
                        + "needs; re-embed first with suci-admin search reindex --model " + id + ".");
            }
            Map<String, Object> before = new LinkedHashMap<>(), after = new LinkedHashMap<>();
            before.put("modelId", now.id());
            before.put("dimensions", now.dimensions());
            after.put("modelId", next.id());
            after.put("dimensions", next.dimensions());
            after.put("kind", next.kind());
            after.put("residency", r.residency());
            after.put("passagesAllowed", n.passages());
            after.put("covered", n.covered());
            after.put("coveragePercent", n.percent());
            after.put("passagesKeptInside", keptInside);
            String queries = "";
            if (next.hosted() || !Residencies.LOCAL.equals(r.residency())) {
                after.put("host", r.host());
                // owner decision 4 and ruling 7, in one sentence on the approval screen
                queries = " Every reader's query text will be sent to " + r.host() + " (" + r.residency() + ").";
            }
            return new Description("Search every reader's queries with " + next.id() + " in place of " + now.id() + "; " + n.percent()
                    + "% of the " + n.passages() + " passages that may go to it have its vector, and " + keptInside + " are kept inside and get none."
                    + queries, write(Map.of("before", before, "after", after)));
        }

        /**
         * The model in use, and where the model switched to sends from this node (review L6): a switch approved meanwhile, or an approver's node
         * naming another endpoint than the one the approval screen showed, makes this one stale. Every node names the same endpoint (LIMITS).
         */
        @Override
        public String basis(Connection c, String payloadJson) throws SQLException {
            String id = modelId(payloadJson);
            String where = PgVectors.byId(c, id).flatMap(reach).map(r -> r.host() + "|" + r.residency()).orElse("unreached");
            return HostedIdentity.sha256(PgVectors.model(c).id() + "\n" + id + "\n" + where);
        }

        @Override
        public void apply(Connection c, String payloadJson, String approver) throws SQLException {
            describe(c, payloadJson);                                // still there, still covered, still reachable from here
            try (PreparedStatement ps = c.prepareStatement("UPDATE embed_model_in_use SET model_id = ?, since = clock_timestamp(), change_id = ?")) {
                ps.setString(1, modelId(payloadJson));
                ps.setObject(2, ChangeHandler.applying(c).changeId());
                ps.executeUpdate();
            }
        }

        public static String payload(String modelId) {
            return write(Map.of("modelId", modelId));
        }

        static String modelId(String payloadJson) {
            JsonNode n = tree(payloadJson);
            if (n.size() == 1 && n.path("modelId").isTextual() && MODEL_ID.matcher(n.get("modelId").asText()).matches()) {
                return n.get("modelId").asText();
            }
            throw new IllegalArgumentException("A switch names one embedding model by its id.");
        }
    }

    private static JsonNode tree(String json) {
        try {
            JsonNode n = JSON.readTree(json);
            if (n != null && n.isObject()) {
                return n;
            }
        } catch (JsonProcessingException e) {
            // refused below
        }
        throw new IllegalArgumentException("The change's payload is a JSON object.");
    }

    private static String write(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
