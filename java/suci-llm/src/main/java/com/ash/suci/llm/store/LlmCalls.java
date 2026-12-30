// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.store;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * {@code llm_calls}: the evidence of every call, refusals included, and the replay cache. The prompt and answer texts are in exactly one
 * of two forms: plaintext (protection NONE, as the Edition itself is stored) or sealed under the Edition key (ENVELOPE). Shredding the
 * Edition deletes its rows ({@code PgEditionKeys.eraseDerived}).
 */
public final class LlmCalls {

    /**
     * One row. Texts: at most one of {@code promptText}/{@code promptEnc}, and of {@code responseText}/{@code responseEnc}. {@code answerId}
     * (S14): the Librarian's answer the call was made for; such a row has no card, no cache key and no text in either form.
     */
    public record Row(UUID callId, UUID cardId, String principal, String provider, String model, String modelDigest, String promptId, int promptVersion,
            String promptSha256, String schemaSha256, String requestSha256, String responseSha256, String paramsJson, Integer tokensIn, Integer tokensOut,
            BigDecimal cost, String currency, String residency, int attempt, String status, String cacheKey, UUID replayedFrom, int generation,
            String promptText, String responseText, byte[] promptEnc, byte[] responseEnc, UUID modelCardId, UUID answerId) {

        /** A Tier 3 call (no answer), under {@code modelCardId}. */
        public Row(UUID callId, UUID cardId, String principal, String provider, String model, String modelDigest, String promptId, int promptVersion,
            String promptSha256, String schemaSha256, String requestSha256, String responseSha256, String paramsJson, Integer tokensIn, Integer tokensOut,
            BigDecimal cost, String currency, String residency, int attempt, String status, String cacheKey, UUID replayedFrom, int generation, String
            promptText, String responseText, byte[] promptEnc, byte[] responseEnc, UUID modelCardId) {
            this(callId, cardId, principal, provider, model, modelDigest, promptId, promptVersion, promptSha256, schemaSha256, requestSha256,
                responseSha256, paramsJson, tokensIn, tokensOut, cost, currency, residency, attempt, status, cacheKey, replayedFrom, generation,
                promptText, responseText, promptEnc, responseEnc, modelCardId, null);
        }

        /** A call under no model card. */
        public Row(UUID callId, UUID cardId, String principal, String provider, String model, String modelDigest, String promptId, int promptVersion,
            String promptSha256, String schemaSha256, String requestSha256, String responseSha256, String paramsJson, Integer tokensIn, Integer tokensOut,
            BigDecimal cost, String currency, String residency, int attempt, String status, String cacheKey, UUID replayedFrom, int generation, String
            promptText, String responseText, byte[] promptEnc, byte[] responseEnc) {
            this(callId, cardId, principal, provider, model, modelDigest, promptId, promptVersion, promptSha256, schemaSha256, requestSha256,
                responseSha256, paramsJson, tokensIn, tokensOut, cost, currency, residency, attempt, status, cacheKey, replayedFrom, generation,
                promptText, responseText, promptEnc, responseEnc, null, null);
        }

        /** The same call, under {@code card} (Sprint 12; null: none). */
        public Row under(UUID card) {
            return new Row(callId, cardId, principal, provider, model, modelDigest, promptId, promptVersion, promptSha256, schemaSha256, requestSha256,
                    responseSha256, paramsJson, tokensIn, tokensOut, cost, currency, residency, attempt, status, cacheKey, replayedFrom, generation, promptText,
                    responseText, promptEnc, responseEnc, card, answerId);
        }

        @Override
        public String toString() {
            return "Row[" + callId + " " + status + "]";
        }
    }

    /** A recorded answer to replay: its call, generation and the answer as stored (one of the two forms). */
    public record Recorded(UUID callId, int generation, String responseText, byte[] responseEnc) {
        @Override
        public String toString() {
            return "Recorded[" + callId + "]";
        }
    }

    private final DataSource ds;

    public LlmCalls(DataSource ds) {
        this.ds = ds;
    }

    public void insert(Row r) {
        Jdbc.tx(ds, c -> {
            insert(c, r);
            return null;
        });
    }

    public static void insert(Connection c, Row r) throws SQLException {
        Jdbc.exec(c, "INSERT INTO llm_calls (call_id, card_id, principal, provider, model, model_digest, prompt_id, prompt_version, prompt_sha256, "
                + "schema_sha256, request_sha256, response_sha256, params, tokens_in, tokens_out, cost, currency, residency, attempt, status, cache_key, "
                + "replayed_from, generation, prompt_text, response_text, prompt_enc, response_enc, model_card_id, answer_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, "
                + "?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", r.callId(), r.cardId(), r.principal(), r.provider(), r.model(), r.modelDigest(), r.promptId(),
                r.promptVersion(), r.promptSha256(), r.schemaSha256(), r.requestSha256(), r.responseSha256(), r.paramsJson(), r.tokensIn(), r.tokensOut(),
                r.cost(), r.currency(), r.residency(), Math.max(1, r.attempt()), r.status(), r.cacheKey(), r.replayedFrom(), r.generation(), r.promptText(),
                r.responseText(), r.promptEnc(), r.responseEnc(), r.modelCardId(), r.answerId());
    }

    /** The newest successful answer of this Edition under this key; never another Edition's. */
    public Optional<Recorded> recorded(UUID cardId, String cacheKey) {
        return Jdbc.tx(ds, c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT call_id, generation, response_text, response_enc FROM llm_calls "
                    + "WHERE card_id = ? AND cache_key = ? AND status = 'OK' AND replayed_from IS NULL ORDER BY at DESC, call_id LIMIT 1")) {
                Jdbc.bind(ps, cardId, cacheKey);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(new Recorded(rs.getObject(1, UUID.class), rs.getInt(2), rs.getString(3), rs.getBytes(4)))
                            : Optional.empty();
                }
            }
        });
    }

    /**
     * Tokens {@code principal} has spent on the Librarian since {@code since} (S14 §2, the reader's daily budget): their own answer calls,
     * replays included, as the provider counted them.
     */
    public static long answerTokens(Connection c, String principal, java.time.Instant since) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE(sum(COALESCE(tokens_in, 0) + COALESCE(tokens_out, 0)), 0) FROM llm_calls "
                + "WHERE principal = ? AND answer_id IS NOT NULL AND at >= ?")) {
            ps.setString(1, principal);
            ps.setTimestamp(2, java.sql.Timestamp.from(since));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    /** The generation a new run of an Edition gets: one more than any answered so far. */
    public int nextGeneration(UUID cardId) {
        return Jdbc.tx(ds, c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE(max(generation), 0) + 1 FROM llm_calls WHERE card_id = ? AND status = 'OK'")) {
                Jdbc.bind(ps, cardId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            }
        });
    }
}
