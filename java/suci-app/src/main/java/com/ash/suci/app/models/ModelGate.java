// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import com.ash.suci.app.profile.ProductionProfile;
import com.ash.suci.core.epoch.EpochClock.Reading;
import com.ash.suci.llm.ModelCards;
import com.ash.suci.persistence.Epochs;
import com.ash.suci.persistence.epoch.EpochCache;
import com.ash.suci.persistence.epoch.NowAccess;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * The model gate (Sprint 12): in production, Tier 2, embedding and Tier 3 run only when the model's SHA-256 is that of an APPROVED card.
 * Development runs ungated. {@code suci.models.gate.enforce=true} turns the gate on outside production; nothing turns it off in production.
 */
@Component
public class ModelGate implements ModelCards {

    public static final String ENFORCE = "suci.models.gate.enforce";
    public static final String RETRY = "suci.models.held-retry-seconds";

    private final DataSource ds;
    private final boolean enforcing;
    private final Duration retry;
    private final NowAccess now;
    /** By kind and hash; a card written or moved bumps the {@code models} epoch. */
    private final EpochCache<String, Optional<UUID>> approved;

    public ModelGate(DataSource ds, Environment env, NowAccess now) {
        this.ds = ds;
        this.now = now;
        this.enforcing = ProductionProfile.production(env) || env.getProperty(ENFORCE, Boolean.class, false);
        this.retry = Duration.ofSeconds(Math.max(1, env.getProperty(RETRY, Integer.class, 60)));
        this.approved = new EpochCache<>("approved-models", now.clock(), Set.of(Epochs.MODELS), 1_000);
    }

    public boolean enforcing() {
        return enforcing;
    }

    /** The APPROVED card of this kind for this hash, as of now; for an {@code LLM} card, one that may extract (Tier 3). */
    public Optional<UUID> card(String kind, String modelSha256) {
        return card(kind, modelSha256, "LLM".equals(kind) ? EXTRACT : null);
    }

    /** What an LLM card's model may be used for (S14): Tier 3, and the Librarian. */
    public static final String EXTRACT = "EXTRACT", ANSWER = "ANSWER";

    /**
     * The APPROVED card of this kind for this hash whose usages include {@code usage} (S14; a card that lists none is EXTRACT only), as of now.
     * {@code usage} null: any card of the kind (the kinds that have no usages).
     */
    public Optional<UUID> card(String kind, String modelSha256, String usage) {
        if (modelSha256 == null || modelSha256.isBlank()) {
            return Optional.empty();
        }
        if (usage != null && !EXTRACT.equals(usage) && !ANSWER.equals(usage)) {
            throw new IllegalArgumentException("A model card's usage is EXTRACT or ANSWER.");
        }
        String uses = usage == null ? "" : EXTRACT.equals(usage) ? "AND (usages IS NULL OR 'EXTRACT' = ANY (usages)) " : "AND 'ANSWER' = ANY (usages) ";
        Reading r = now.read();
        return approved.get(r, kind + " " + usage + " " + modelSha256, at -> new EpochCache.Computed<>(Tx.run(ds, c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT model_card_id FROM model_cards WHERE state = 'APPROVED' AND kind = ? "
                    + "AND model_sha256 = ? " + uses + "ORDER BY version DESC LIMIT 1")) {
                ps.setString(1, kind);
                ps.setString(2, modelSha256);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(rs.getObject(1, UUID.class)) : Optional.<UUID>empty();
                }
            }
        }), null));
    }

    /** Throws {@link ModelHeld} when the gate is on and no card matches. {@code what} names the model in the sentence. */
    public void require(String kind, String modelSha256, String what) {
        if (enforcing && card(kind, modelSha256).isEmpty()) {
            throw new ModelHeld(sentence(what, modelSha256), retry);
        }
    }

    @Override
    public Verdict of(String modelDigest) {
        Optional<UUID> card = card("LLM", modelDigest);
        return card.isPresent() || !enforcing ? new Verdict(card.orElse(null), null) : new Verdict(null, sentence("Tier 3 model", modelDigest));
    }

    /** The Librarian's card (S14 §3): an APPROVED {@code LLM} card listing ANSWER for this digest, enforced or not. */
    @Override
    public Optional<UUID> answerCard(String modelDigest) {
        return card("LLM", modelDigest, ANSWER);
    }

    /**
     * The languages of the APPROVED {@code LLM} card for this hash (S13), with the card's model name; empty when no card is approved for it or the
     * card does not limit them. Tier 3 holds a passage in any other language before a call, whether or not the gate is enforcing: the hold is the
     * card's.
     */
    public Optional<com.ash.suci.app.tier3.Tier3Runner.Languages> languages(String modelSha256) {
        Optional<UUID> card = card("LLM", modelSha256);
        if (card.isEmpty()) {
            return Optional.empty();
        }
        return Tx.run(ds, c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT model, languages FROM model_cards WHERE model_card_id = ?")) {
                ps.setObject(1, card.get());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next() || rs.getArray(2) == null) {
                        return Optional.<com.ash.suci.app.tier3.Tier3Runner.Languages>empty();
                    }
                    String[] codes = (String[]) rs.getArray(2).getArray();
                    return Optional.of(new com.ash.suci.app.tier3.Tier3Runner.Languages(rs.getString(1), java.util.List.of(codes)));
                }
            }
        });
    }

    public Duration retryAfter() {
        return retry;
    }

    private static String sentence(String what, String sha) {
        String which = sha == null || sha.isBlank() ? "with no pinned SHA-256" : "with SHA-256 " + sha.substring(0, Math.min(12, sha.length()));
        return ModelHeld.PREFIX + "no APPROVED model card matches the " + what + " " + which + ", so it does not read documents.";
    }
}
