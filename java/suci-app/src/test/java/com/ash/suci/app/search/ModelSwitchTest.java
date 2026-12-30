// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.embed.Embedder;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgEditions;
import com.ash.suci.persistence.PgVectors;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * S15 §2 and §3 against a database built from the one schema file: embedding policies (nearest wins, a lock caps what is below it, none means
 * local), widening only through maker-checker and narrowing at once; a model added and switched to through maker-checker, refused under 99%
 * coverage, swept into readers' copy one document at a time with the "partial" flag while documents are left, and switched back with nothing
 * sent; a passage with no vector of the model in use losing the old one; the re-embed refused, queuing nothing, when the model's canary moved;
 * and dropping a model's old vectors. No embedder runs: vectors are planted.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ModelSwitchTest {

    static final String E5 = "multilingual-e5-small", M128 = "m-128";
    static final CallNumber BANK = CallNumber.parse("o=Bank"), RISK = CallNumber.parse("ou=Risk,o=Bank"), DESK = CallNumber.parse("ou=Desk,ou=Risk,o=Bank"),
            OPS = CallNumber.parse("ou=Ops,o=Bank"), A = CallNumber.parse("cn=A,ou=Desk,ou=Risk,o=Bank"), B = CallNumber.parse("cn=B,ou=Pay,ou=Ops,o=Bank");
    static SearchDb db;
    static PgAdminChanges changes;
    static PgAudit audit;
    static UUID volA, volB;

    /** A hosted model is reached at a bank gateway; a file model stays local. */
    static final Function<PgVectors.Model, Optional<SearchModels.Reach>> REACH = m -> Optional.of(m.hosted() ? new SearchModels.Reach("gw.bank.example",
            "bank-cloud") : new SearchModels.Reach("", "local"));

    @BeforeAll
    static void build() throws SQLException {
        db = SearchDb.create();
        db.node("o=Bank", NodeType.LIBRARY);
        db.node("ou=Risk,o=Bank", NodeType.WING);
        db.node("ou=Desk,ou=Risk,o=Bank", NodeType.STACK);
        db.node("ou=Ops,o=Bank", NodeType.WING);
        db.node("ou=Pay,ou=Ops,o=Bank", NodeType.STACK);
        volA = db.node(A.toString(), NodeType.VOLUME);
        volB = db.node(B.toString(), NodeType.VOLUME);
        try (Connection c = db.ds.getConnection()) {
            db.publish(c, volA, "en", List.of(List.of("capital", "ratio"), List.of("tier", "one"), List.of("leverage")));
            db.publish(c, volB, "en", List.of(List.of("payments", "limits"), List.of("settlement")));
            plant(c, E5, 384, null);
        }
        PgAccessControl ac = new PgAccessControl(db.ds);
        Instant past = Instant.now().minusSeconds(60);
        ac.addPrincipal("maker", PrincipalKind.USER, "maker");
        ac.addPrincipal("checker", PrincipalKind.USER, "checker");
        ac.assignRole("maker", "system-admin", null, past, "setup");
        ac.assignRole("checker", "compliance-officer", null, past, "setup");
        changes = new PgAdminChanges(db.ds, List.of(new SearchModelChange.Add(REACH), new SearchModelChange.Use(REACH), new EmbedPolicyChange()), "n1", true);
        audit = new PgAudit(db.ds, "n1");
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @AfterEach
    void noPolicies() throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            SearchDb.run(c, "DELETE FROM embed_policies");
        }
    }

    /** A vector of {@code dims} for every passage (but {@code except}), unit length, distinct per passage; then readers' copy refreshed. */
    static void plant(Connection c, String model, int dims, Long except) throws SQLException {
        SearchDb.run(c, "INSERT INTO chunk_vectors (chunk_id, model_id, embedding) SELECT k.chunk_id, '" + model + "', ('[' || array_to_string(array_agg("
                + "CASE WHEN g = 1 + (k.chunk_id % " + dims + ") THEN 1 ELSE 0 END ORDER BY g), ',') || ']')::halfvec FROM catalog_chunks k "
                + "CROSS JOIN generate_series(1, " + dims + ") g" + (except == null ? "" : " WHERE k.chunk_id <> " + except)
                + " GROUP BY k.chunk_id ON CONFLICT DO NOTHING");
        SearchDb.run(c, "SELECT chunk_index_refresh(node_id) FROM library_nodes WHERE node_type = 'VOLUME'");
    }

    static String one(String sql) throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            return SearchDb.one(c, sql);
        }
    }

    static PgEditions.Card card(CallNumber volume, String protection) {
        return new PgEditions.Card(UUID.randomUUID(), UUID.randomUUID(), volume, UUID.randomUUID(), 1, volume + ";v=1", null, null, null, "a".repeat(64),
                new byte[] {0}, "sk-test", "{}", protection, null, "delta", "s", null, "urn:g", null, null, null, 0, null);
    }

    static void set(CallNumber node, String residency, boolean locked) {
        Jdbc.tx(db.ds, c -> {
            EmbedPolicies.set(c, node, new EmbedPolicies.Policy(residency, locked), "maker", null);
            return null;
        });
    }

    static int status(Runnable r) {
        return assertThrows(PgAdminChanges.Refusal.class, r::run).status();
    }

    // ---------------------------------------------------------------------------------------------------------------- §2 data rules

    @Test
    @Order(1)
    void theNearestPolicyWinsALockCapsWhatIsBelowAndNoneMeansLocal() {
        EmbedPolicy policy = new EmbedPolicy(db.ds);
        PgEditions.Card a = card(A, "NONE"), sealed = card(A, "ENVELOPE");
        assertEquals("local", Jdbc.tx(db.ds, c -> EmbedPolicies.furthest(c, A)), "no policy: local, so approving a model sends nothing");
        assertFalse(policy.allows(a, "bank-cloud"));
        set(BANK, "external", false);
        assertEquals("external", Jdbc.tx(db.ds, c -> EmbedPolicies.furthest(c, A)));
        set(RISK, "bank-cloud", true);
        set(DESK, "external", false);
        EmbedPolicies.Effective e = Jdbc.tx(db.ds, c -> EmbedPolicies.effective(c, A));
        assertEquals("bank-cloud", e.furthest(), "the lock at Risk caps the wider policy at Desk");
        assertEquals(Optional.of(DESK.toString()), e.from());
        assertEquals(Optional.of(RISK.toString()), e.lockedAt());
        assertTrue(policy.allows(a, "bank-cloud"));
        assertFalse(policy.allows(a, "external"));
        assertFalse(policy.allows(sealed, "bank-cloud"), "sealed content never leaves, whatever the policy");
        assertEquals("external", Jdbc.tx(db.ds, c -> EmbedPolicies.furthest(c, B)), "Ops is not under the lock");
        EmbedPolicies.Counts ext = Jdbc.tx(db.ds, c -> EmbedPolicies.allowed(c, "external", null));
        EmbedPolicies.Counts cloud = Jdbc.tx(db.ds, c -> EmbedPolicies.allowed(c, "bank-cloud", null));
        EmbedPolicies.Counts local = Jdbc.tx(db.ds, c -> EmbedPolicies.allowed(c, "local", E5));
        assertEquals(2, ext.passages(), "B's two passages only");
        assertEquals(5, cloud.passages());
        assertEquals(5, local.passages());
        assertEquals(5, local.covered());
        assertTrue(ext.tokens() > 0);
    }

    @Test
    @Order(2)
    void wideningWaitsForASecondPersonAndNarrowingAppliesAtOnce() throws SQLException {
        UUID id = changes.propose(EmbedPolicyChange.KIND, EmbedPolicyChange.payload(RISK, new EmbedPolicies.Policy("bank-cloud", false)), "gateway pilot",
                "maker");
        assertEquals("local", Jdbc.tx(db.ds, c -> EmbedPolicies.furthest(c, A)), "proposed is not applied");
        assertEquals(403, status(() -> changes.approve(id, "maker", null, EmbedPolicyChange.KIND)), "never by its proposer");
        changes.approve(id, "checker", null, EmbedPolicyChange.KIND);
        assertEquals("bank-cloud", Jdbc.tx(db.ds, c -> EmbedPolicies.furthest(c, A)));
        assertEquals(id.toString(), one("SELECT change_id FROM embed_policies WHERE scope_path = '" + RISK.ltree() + "' AND tx_to IS NULL"));
        // narrowing: not a widening, so applied at once by one person, and no vector is deleted
        EmbedPolicies.Policy narrow = EmbedPolicies.Policy.LOCAL;
        assertFalse(Jdbc.<Boolean>tx(db.ds, c -> EmbedPolicies.widens(EmbedPolicies.effective(c, RISK), EmbedPolicies.own(c, RISK, false), narrow)));
        long vectors = Long.parseLong(Jdbc.tx(db.ds, c -> SearchDb.one(c, "SELECT count(*) FROM chunk_vectors")));
        set(RISK, "local", false);
        assertEquals("local", Jdbc.tx(db.ds, c -> EmbedPolicies.furthest(c, A)));
        assertEquals(vectors, Long.parseLong(Jdbc.tx(db.ds, c -> SearchDb.one(c, "SELECT count(*) FROM chunk_vectors"))));
        // a policy that moved after the proposal: the approval is refused as stale, not applied over what the checker never saw
        UUID later = changes.propose(EmbedPolicyChange.KIND, EmbedPolicyChange.payload(RISK, new EmbedPolicies.Policy("external", false)), "wider", "maker");
        set(RISK, "local", true);
        assertEquals(409, status(() -> changes.approve(later, "checker", null, EmbedPolicyChange.KIND)));
        assertEquals("local", Jdbc.tx(db.ds, c -> EmbedPolicies.furthest(c, A)));
        // lifting a lock widens, even to the same residency
        assertTrue(Jdbc.<Boolean>tx(db.ds, c -> EmbedPolicies.widens(EmbedPolicies.effective(c, RISK), EmbedPolicies.own(c, RISK, false), EmbedPolicies.Policy.LOCAL)));
        assertEquals(400, status(() -> changes.propose(EmbedPolicyChange.KIND, "{\"node\":\"ou=Risk,o=Bank\",\"maxResidency\":\"cloud\"}", "x", "maker")));
        assertEquals(404, status(() -> changes.propose(EmbedPolicyChange.KIND, EmbedPolicyChange.payload(CallNumber.parse("ou=Nowhere,o=Bank"),
                EmbedPolicies.Policy.LOCAL), "x", "maker")));
    }

    // ------------------------------------------------------------------------------------------------------------- §3 the switch

    @Test
    @Order(3)
    void aModelIsAddedWithItsEmptyIndexAndTheSwitchWaitsForCoverage() throws Exception {
        UUID add = changes.propose(SearchModelChange.ADD, SearchModelChange.Add.file(M128, "c".repeat(64), 128, "Apache-2.0"), "smaller model", "maker");
        assertEquals(403, status(() -> changes.approve(add, "maker", null, SearchModelChange.ADD)));
        changes.approve(add, "checker", null, SearchModelChange.ADD);
        assertEquals(add.toString(), one("SELECT change_id FROM embed_models WHERE model_id = '" + M128 + "'"));
        assertEquals("maker", one("SELECT added_by FROM embed_models WHERE model_id = '" + M128 + "'"));
        assertEquals("1", one("SELECT count(*) FROM pg_indexes WHERE indexname = embed_model_index_name('" + M128 + "')"), "the model's index, made at approval");
        assertEquals(409, status(() -> changes.propose(SearchModelChange.ADD, SearchModelChange.Add.file("again", "c".repeat(64), 128, "MIT"), "x", "maker")),
                "the same file under another name");
        // no vector of it yet: 0% of 99%
        assertEquals(409, status(() -> changes.propose(SearchModelChange.SET, SearchModelChange.Use.payload(M128), "switch", "maker")));
    }

    @Test
    @Order(4)
    void theSwitchIsSweptOneDocumentAtATimeAndGoingBackSendsNothing() throws Exception {
        try (Connection c = db.ds.getConnection()) {
            plant(c, M128, 128, null);                                // the re-embed alongside, planted
        }
        assertEquals("5", one("SELECT count(*) FROM chunk_index WHERE model_id = '" + E5 + "'"), "readers keep the old model during a re-embed");
        UUID use = changes.propose(SearchModelChange.SET, SearchModelChange.Use.payload(M128), "switch", "maker");
        changes.approve(use, "checker", null, SearchModelChange.SET);
        assertEquals(M128, one("SELECT embed_model_used()"));
        assertEquals(use.toString(), one("SELECT change_id FROM embed_model_in_use"));

        ChunkIndexSweeper sweeper = new ChunkIndexSweeper(db.ds);
        // one document held by another node: the sweep does the other and says meaning is partial
        try (Connection other = db.ds.getConnection()) {
            other.setAutoCommit(false);
            SearchDb.one(other, "SELECT 1 FROM chunk_index_documents WHERE volume_node_id = '" + volB + "' FOR UPDATE");
            assertEquals(1, sweeper.refill());
            assertTrue(sweeper.partial(), "one fact for the whole installation while documents are left");
            assertEquals("3", one("SELECT count(*) FROM chunk_index WHERE model_id = '" + M128 + "'"));
            other.rollback();
        }
        assertEquals(1, sweeper.refill());
        assertFalse(sweeper.partial());
        assertEquals("5", one("SELECT count(*) FROM chunk_index WHERE model_id = '" + M128 + "'"));
        assertEquals("5", one("SELECT count(*) FROM chunk_bits WHERE model_id = '" + M128 + "' AND bit_length(bits) = 128"));
        assertEquals("0", one("SELECT count(*) FROM chunk_bits WHERE model_id = '" + E5 + "'"));
        assertEquals(0, sweeper.refill(), "nothing left: the next sweep reads nothing");

        // going back: the old vectors were kept, so coverage is whole and nothing needs sending
        UUID back = changes.propose(SearchModelChange.SET, SearchModelChange.Use.payload(E5), "back", "maker");
        changes.approve(back, "checker", null, SearchModelChange.SET);
        assertEquals(2, sweeper.refill());
        assertEquals("5", one("SELECT count(*) FROM chunk_index WHERE model_id = '" + E5 + "'"));
        assertEquals("5", one("SELECT count(*) FROM chunk_vectors WHERE model_id = '" + M128 + "'"), "old vectors stay until dropped");
        assertEquals(409, status(() -> changes.propose(SearchModelChange.SET, SearchModelChange.Use.payload(E5), "again", "maker")), "already in use");
        assertEquals(400, status(() -> changes.propose(SearchModelChange.SET, SearchModelChange.Use.payload("nope"), "x", "maker")));
    }

    @Test
    @Order(5)
    void aPassageWithNoVectorOfTheModelInUseLosesTheOldOne() throws Exception {
        long gone = Long.parseLong(one("SELECT min(chunk_id) FROM catalog_chunks"));
        try (Connection c = db.ds.getConnection()) {
            SearchDb.run(c, "DELETE FROM chunk_vectors WHERE model_id = '" + M128 + "' AND chunk_id = " + gone);
            SearchDb.run(c, "UPDATE embed_model_in_use SET model_id = '" + M128 + "'");  // as an approved switch would, below 99% here on purpose
        }
        ChunkIndexSweeper sweeper = new ChunkIndexSweeper(db.ds);
        sweeper.refill();
        assertEquals(null, one("SELECT model_id FROM chunk_index WHERE chunk_id = " + gone), "never two models' vectors in readers' copy");
        assertEquals("0", one("SELECT count(*) FROM chunk_bits WHERE chunk_id = " + gone));
        assertEquals("4", one("SELECT count(*) FROM chunk_index WHERE model_id = '" + M128 + "'"));
        try (Connection c = db.ds.getConnection()) {
            plant(c, M128, 128, null);
            SearchDb.run(c, "UPDATE embed_model_in_use SET model_id = '" + E5 + "'");
        }
        sweeper.refill();
        assertEquals("5", one("SELECT count(*) FROM chunk_index WHERE model_id = '" + E5 + "'"));
    }

    // -------------------------------------------------------------------------------------------------------- re-embed and drop

    /** A registry whose check is the canary: it moved when {@code drifted}. */
    static final class Registry implements EmbedderRegistry {
        volatile boolean drifted;
        volatile int checks;

        @Override
        public Embedder forModel(PgVectors.Model model) {
            throw new Embedder.Unavailable("not used here");
        }

        @Override
        public void check(PgVectors.Model model) {
            checks++;
            if (drifted) {
                throw new Embedder.Unavailable("The hosted model's canary moved (least cosine 0.91), so it embeds nothing.");
            }
        }

        @Override
        public void close() {
        }
    }

    @Test
    @Order(6)
    void aReembedIsRefusedWhenTheCanaryMovedAndQueuesEachEditionOnce() throws Exception {
        try (Connection c = db.ds.getConnection()) {
            SearchDb.run(c, "INSERT INTO embed_models (model_id, sha256, dimensions, licence, added_by) VALUES ('m-256', '" + "d".repeat(64) + "', 256, 'MIT', 'test')");
        }
        Registry registry = new Registry();
        SearchModels models = new SearchModels(db.ds, null, registry, changes, audit);
        registry.drifted = true;
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> models.reindex("m-256", List.of(BANK), "maker"));
        assertTrue(refused.getMessage().contains("canary moved"), refused.getMessage());
        assertEquals("0", one("SELECT count(*) FROM work_queue WHERE kind = '" + ReembedJob.KIND + "'"), "nothing queued after a drift");
        assertEquals("FAILED", one("SELECT outcome FROM audit_log WHERE action = '" + SearchModels.REINDEX + "' ORDER BY audit_id DESC LIMIT 1"));

        registry.drifted = false;
        assertEquals(2, models.reindex("m-256", List.of(BANK), "maker"));
        assertEquals(2, registry.checks, "checked before each re-embed");
        assertEquals("m-256", one("SELECT payload ->> 'model' FROM work_queue WHERE kind = '" + ReembedJob.KIND + "' LIMIT 1"));
        assertEquals(0, models.reindex("m-256", List.of(BANK), "maker"), "already queued");
        assertEquals(0, models.reindex(M128, List.of(BANK), "maker"), "every passage already has its vector");
        assertEquals("ALLOWED", one("SELECT outcome FROM audit_log WHERE action = '" + SearchModels.REINDEX + "' ORDER BY audit_id DESC LIMIT 1"));
        assertThrows(IllegalArgumentException.class, () -> models.reindex("nope", List.of(BANK), "maker"));
        assertEquals("m-256", ReembedJob.model(one("SELECT payload::text FROM work_queue WHERE kind = '" + ReembedJob.KIND + "' LIMIT 1")));
    }

    @Test
    @Order(7)
    void aModelsOldVectorsAreDroppedButNeverTheModelInUse() throws Exception {
        SearchModels models = new SearchModels(db.ds, null, new Registry(), changes, audit);
        SearchModels.Dropped d = models.dropVectors(M128, "maker");
        assertEquals(5, d.dropped());
        assertFalse(d.more());
        assertEquals("0", one("SELECT count(*) FROM chunk_vectors WHERE model_id = '" + M128 + "'"));
        assertNotNull(one("SELECT 1 FROM embed_models WHERE model_id = '" + M128 + "'"), "the model stays");
        assertThrows(IllegalStateException.class, () -> models.dropVectors(E5, "maker"));
        assertEquals("5", one("SELECT count(*) FROM chunk_vectors WHERE model_id = '" + E5 + "'"));
        List<java.util.Map<String, Object>> list = models.list(true);
        assertEquals(true, list.stream().filter(m -> m.get("modelId").equals(E5)).findFirst().orElseThrow().get("inUse"));
        assertEquals(0.0, list.stream().filter(m -> m.get("modelId").equals(M128)).findFirst().orElseThrow().get("coveragePercent"));
    }

    @Test
    @Order(8)
    void theReindexSweepQueuesNoVectorsForAnEditionKeptInsideAndNeverTwice() throws Exception {
        // review B2: an embedder of bank-cloud in use; with no policy both Editions are kept inside, so neither is queued, sweep after sweep
        assertEquals(0, com.ash.suci.persistence.PgReindex.sweep(db.ds, "1", true, 500, 1));
        assertEquals(0, com.ash.suci.persistence.PgReindex.sweep(db.ds, "1", true, 500, 1));
        assertEquals("0", one("SELECT count(*) FROM work_queue WHERE kind = 'embed'"));
        set(OPS, "bank-cloud", false);                                 // B may go now; A stays inside
        assertEquals(1, com.ash.suci.persistence.PgReindex.sweep(db.ds, "1", true, 500, 1));
        assertEquals(0, com.ash.suci.persistence.PgReindex.sweep(db.ds, "1", true, 500, 1), "one job at most");
        assertEquals(volB.toString(), one("SELECT cc.volume_node_id FROM work_queue q JOIN catalog_cards cc ON cc.card_id::text = q.partition_key "
                + "WHERE q.kind = 'embed'"));
        try (Connection c = db.ds.getConnection()) {
            SearchDb.run(c, "DELETE FROM work_queue WHERE kind = 'embed'");
        }
        assertEquals(2, com.ash.suci.persistence.PgReindex.sweep(db.ds, "1", true, 500, 0), "a local embedder may be sent everything");
        try (Connection c = db.ds.getConnection()) {
            SearchDb.run(c, "DELETE FROM work_queue WHERE kind = 'embed'");
        }
    }
}
