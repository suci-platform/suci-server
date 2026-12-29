// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.exam;

import com.ash.suci.llm.Gateway;
import com.ash.suci.llm.Hashes;
import com.ash.suci.llm.Prompt;
import com.ash.suci.llm.check.OutputCheck;
import com.ash.suci.llm.check.Redaction;
import com.ash.suci.llm.provider.Resilient;
import com.ash.suci.llm.spi.Completion;
import com.ash.suci.llm.spi.CompletionRequest;
import com.ash.suci.llm.spi.LlmProvider;
import com.ash.suci.llm.spi.ProviderInfo;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

/**
 * Tier 3 for the exam: the gateway's own prompt ({@code tier3.facts}), parameters (temperature 0, the fixed seed where the provider takes one)
 * and checks (the answer's JSON Schema, then span grounding: an item whose span is not in the passage verbatim, or whose value is not in its
 * span, is dropped and counted). Policy, budgets and the replay cache are the gateway's business for real documents; the exam corpus is
 * fictional and the model is the thing under test. Only a provider of residency {@code local} is taken.
 */
public final class ProviderTier3 implements Subjects.Tier3Reader {

    private static final Prompt PROMPT = new Prompt(Prompt.FACTS, 1, Prompt.FACTS_TEMPLATE, Hashes.sha256(Prompt.FACTS_TEMPLATE), Prompt.FACTS_SCHEMA);
    private static final String SCHEMA = Hashes.canonical(Prompt.FACTS_SCHEMA);

    /** One completion; throws with a sentence that never quotes the passage. */
    @FunctionalInterface
    public interface Call {
        Completion complete(CompletionRequest r) throws Exception;
    }

    private final ProviderInfo info;
    private final Call call;
    private final int maxTokens;

    public ProviderTier3(ProviderInfo info, Call call, int maxTokens) {
        if (info.residency() != com.ash.suci.llm.LlmGateway.Residency.LOCAL) {
            throw new IllegalArgumentException("The Library Exam sends its passages to a local provider only.");
        }
        this.info = info;
        this.call = call;
        this.maxTokens = maxTokens;
    }

    public static ProviderTier3 of(LlmProvider p, int maxTokens) {
        return new ProviderTier3(p.info(), p::complete, maxTokens);
    }

    /** Through the gateway's retry and breaker wrapper for that provider. */
    public static ProviderTier3 of(Resilient r, int maxTokens) {
        return new ProviderTier3(r.provider().info(), req -> {
            try {
                return r.call(req).completion();
            } catch (Resilient.Failed f) {
                throw new IllegalStateException(f.last() == null ? "The provider did not answer." : f.last().getMessage());
            }
        }, maxTokens);
    }

    @Override
    public Subjects.Answer read(String passage, String lang) {
        Prompt.Rendered rendered = PROMPT.render(passage, SCHEMA);
        Completion c;
        try {
            c = call.complete(new CompletionRequest(rendered.system(), rendered.user(), "tier3", SCHEMA, 0.0, info.seeds() ? Gateway.SEED : null, maxTokens));
        } catch (Exception e) {
            return Subjects.Answer.failure(e.getMessage() == null ? "The provider did not answer." : e.getMessage());
        }
        if (c.refused()) {
            return Subjects.Answer.failure("The model declined to answer.");
        }
        return check(c.text(), passage, lang);
    }

    /** The gateway's checks on a model's text for one passage: kept for saved answers, which are checked again without the model. */
    public static Subjects.Answer check(String raw, String passage, String lang) {
        OutputCheck.Checked checked = OutputCheck.check(raw, SCHEMA, passage, Redaction.none(passage), lang);
        if (checked.invalid()) {
            return new Subjects.Answer(List.of(), 0, true, null, raw);
        }
        List<Subjects.Item> items = new ArrayList<>();
        for (JsonNode i : checked.items()) {
            items.add(new Subjects.Item(i.path("value").asText(), i.path("op").isTextual() ? i.get("op").asText() : null,
                    i.path("concept").isTextual() ? i.get("concept").asText() : null, i.path("span").asText()));
        }
        return new Subjects.Answer(List.copyOf(items), checked.dropped(), false, null, raw);
    }

    @Override
    public String describe() {
        return "Tier 3 " + info.name() + " (" + info.kind() + ", model " + info.model() + ", digest " + info.modelDigest() + ")";
    }
}
