// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier3;

import com.ash.suci.app.dock.DockJob;
import com.ash.suci.core.CallNumber;
import com.ash.suci.llm.Gateway;
import com.ash.suci.llm.LlmGateway;
import com.ash.suci.llm.Prompt;
import com.ash.suci.persistence.PgEditions;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * Tier 3 again (Sprint 13, {@code tier3.reextract}): for Editions that have no Tier 3 run under the provider and prompt now in use, such as those
 * published before the card was approved or the policy turned on, and those held by a model or language hold that has since cleared. Queued only
 * on request ({@code suci-admin tier3 reextract}), never at publication; taken by the background workers, newest first, so it never keeps the Dock
 * from new documents; resumable, since each Edition is one piece of work. It runs under the same policy, card and language checks as a fresh run
 * ({@link Extract3Job}); an Edition that already has a run with the same model digest and prompt is closed with nothing written, and a passage
 * already answered is replayed from the record, so nothing is charged twice.
 */
@Component
public class Reextract3Job implements DockJob {

    private final Tier3Runner runner;
    private final Extract3Job fresh;

    public Reextract3Job(Tier3Runner runner, com.ash.suci.app.models.ModelGate gate) {
        this.runner = runner;
        this.fresh = new Extract3Job(runner, gate);
    }

    @Override
    public String kind() {
        return LlmGateway.REEXTRACT;
    }

    @Override
    public boolean wanted(PgEditions.Card card) {
        return false;                                         // on request only
    }

    @Override
    public boolean background() {
        return true;
    }

    @Override
    public void run(Context ctx) {
        PgEditions.Card card = ctx.card();
        if (!runner.enabledFor(card) || ran(runner.gateway(), card.cardId())) {
            ctx.done(c -> {
            });
            return;
        }
        fresh.run(ctx);
    }

    /** Whether the Edition has a Tier 3 answer from the model and prompt now in use. */
    static boolean ran(Gateway g, UUID card) {
        List<String> digests = g.routes().stream().map(r -> r.info().modelDigest()).toList();
        Optional<Prompt> prompt = g.prompts().newest(Prompt.FACTS);
        if (digests.isEmpty() || prompt.isEmpty()) {
            return false;
        }
        try (Connection c = g.dataSource().getConnection(); PreparedStatement ps = c.prepareStatement("SELECT 1 FROM llm_calls WHERE card_id = ? "
                + "AND status = 'OK' AND prompt_sha256 = ? AND model_digest = ANY (?) LIMIT 1")) {
            ps.setObject(1, card);
            ps.setString(2, prompt.get().sha256());
            ps.setArray(3, c.createArrayOf("text", digests.toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Tier 3's record could not be read: " + e.getMessage(), e);
        }
    }

    /**
     * Queues the Editions at or under {@code under} that are published, not shredded, current and readable, and have no Tier 3 answer from the
     * model and prompt now in use, skipping any whose re-extraction already waits. Newer Editions are queued last, because the newest work is
     * taken first. Returns how many were queued.
     */
    static int queue(DataSource ds, Gateway g, CallNumber under, String who) throws SQLException {
        List<String> digests = g.routes().stream().map(r -> r.info().modelDigest()).toList();
        String promptSha = g.prompts().newest(Prompt.FACTS).map(Prompt::sha256).orElse("");
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO work_queue (kind, partition_key, payload) "
                + "SELECT ?, card_id::text, jsonb_build_object('card', card_id, 'kind', ?::text, 'by', ?::text) FROM (SELECT cc.card_id FROM catalog_cards cc "
                + "JOIN library_nodes n ON n.node_id = cc.volume_node_id LEFT JOIN edition_keys ek ON ek.key_id = cc.key_id "
                + "WHERE n.ltree_path <@ ?::ltree "
                + "AND EXISTS (SELECT 1 FROM edition_events e WHERE e.card_id = cc.card_id AND e.kind IN ('PUBLISHED','RELEASED')) "
                + "AND NOT EXISTS (SELECT 1 FROM edition_events e WHERE e.card_id = cc.card_id AND e.kind = 'SHREDDED') "
                + "AND (ek.state = 'ACTIVE' OR (cc.key_id IS NULL AND cc.card_id = " + com.ash.suci.persistence.ReaderSql.editionNow("cc.volume_node_id") + ")) "
                + "AND NOT EXISTS (SELECT 1 FROM llm_calls l WHERE l.card_id = cc.card_id AND l.status = 'OK' AND l.prompt_sha256 = ? "
                + "AND l.model_digest = ANY (?)) "
                + "AND NOT EXISTS (SELECT 1 FROM work_queue q WHERE q.partition_key = cc.card_id::text AND q.kind = ? AND q.state IN ('READY','CLAIMED')) "
                + "ORDER BY cc.card_no) x")) {
            ps.setString(1, LlmGateway.REEXTRACT);
            ps.setString(2, LlmGateway.REEXTRACT);
            ps.setString(3, who);
            ps.setString(4, under.ltree());
            ps.setString(5, promptSha);
            ps.setArray(6, c.createArrayOf("text", digests.toArray()));
            ps.setString(7, LlmGateway.REEXTRACT);
            int n = ps.executeUpdate();
            if (n > 0) {
                try (PreparedStatement notify = c.prepareStatement("SELECT pg_notify('suci_work', ?)")) {
                    notify.setString(1, LlmGateway.REEXTRACT);
                    notify.execute();
                }
            }
            return n;
        }
    }
}
