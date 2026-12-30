// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.exam;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;

/**
 * The exam's own check of the grounding rule (S14 §7): a sentence is grounded only if it cites at least once, and every cite names a passage
 * that was given and quotes 20 to 300 characters that are in that passage, character for character.
 *
 * <p>It checks the product, so it shares no code with {@code OutputCheck} or {@code AnswerCheck}: it reads the model's text itself and
 * compares with {@link String#contains}. Keep it that way. Pure and stateless.
 */
public final class QuoteAudit {

    /** A passage number (from 1) and the words quoted from it; 0 when the model named none. */
    public record Ref(int passage, String quote) {
    }

    /** A sentence as written: its text and its cites, in order. */
    public record Claim(String text, List<Ref> refs) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private QuoteAudit() {
    }

    /** Every sentence in a model's text, whatever its quality; empty when the text holds no readable JSON object. */
    public static List<Claim> claims(String raw) {
        List<Claim> out = new ArrayList<>();
        int from = raw == null ? -1 : raw.indexOf('{'), to = raw == null ? -1 : raw.lastIndexOf('}');
        if (from < 0 || to < from) {
            return out;
        }
        JsonNode root;
        try {
            root = JSON.readTree(raw.substring(from, to + 1));
        } catch (JsonProcessingException e) {
            return out;
        }
        for (JsonNode sentence : root.path("sentences")) {
            List<Ref> refs = new ArrayList<>();
            for (JsonNode cite : sentence.path("cites")) {
                refs.add(new Ref(cite.path("p").asInt(0), cite.path("quote").asText("")));
            }
            out.add(new Claim(sentence.path("text").asText(""), refs));
        }
        return out;
    }

    /**
     * The kept sentences the model's text does not account for: each kept one must be, in order, a sentence the model wrote, with the same
     * text and every one of its cites, and grounded.
     */
    public static int unaccounted(List<Claim> written, List<Claim> kept, List<String> passages) {
        int at = 0, bad = 0;
        for (Claim k : kept) {
            int i = at;
            while (i < written.size() && !(written.get(i).equals(k) && grounded(written.get(i), passages))) {
                i++;
            }
            if (i < written.size()) {
                at = i + 1;
            } else {
                bad++;
            }
        }
        return bad;
    }

    public static boolean grounded(Claim claim, List<String> passages) {
        if (claim.refs().isEmpty()) {
            return false;
        }
        for (Ref r : claim.refs()) {
            int length = r.quote().codePointCount(0, r.quote().length());
            if (r.passage() < 1 || r.passage() > passages.size() || length < 20 || length > 300 || !passages.get(r.passage() - 1).contains(r.quote())) {
                return false;
            }
        }
        return true;
    }
}
