// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.exam;

import com.ash.suci.llm.Gateway;
import com.ash.suci.llm.Hashes;
import com.ash.suci.llm.LlmGateway;
import com.ash.suci.llm.Prompt;
import com.ash.suci.llm.provider.Resilient;
import com.ash.suci.llm.spi.Completion;
import com.ash.suci.llm.spi.CompletionRequest;
import com.ash.suci.llm.spi.LlmProvider;
import com.ash.suci.llm.spi.ProviderInfo;
import java.util.List;

/**
 * The Librarian's model for the exam (S14): the prompt ({@code librarian.answer}), schema, temperature, seed and token cap the node asks with,
 * sent to the provider directly. The gateway's answer door cannot be used here: it needs an APPROVED card, and the exam is what a card is
 * approved by. Only a provider of residency {@code local} is taken (owner decision 2).
 */
public final class LibrarianProvider implements Subjects.AnswerReader {

    /** The most an answer may be capped at (S14 §2), and the cap of a run without a node. */
    public static final int MAX_ANSWER_TOKENS = 600;
    private static final String SCHEMA = Hashes.canonical(Prompt.ANSWER_SCHEMA);
    /** The template this code ships, for a run without a node. */
    private static final Prompt BUILT_IN = new Prompt(Prompt.ANSWER, 1, Prompt.ANSWER_TEMPLATE, Hashes.sha256(Prompt.ANSWER_TEMPLATE), SCHEMA);

    private final ProviderInfo info;
    private final ProviderTier3.Call call;
    private final Prompt prompt;
    private final int maxTokens;

    public LibrarianProvider(ProviderInfo info, ProviderTier3.Call call, Prompt prompt, int maxTokens) {
        if (info.residency() != LlmGateway.Residency.LOCAL) {
            throw new IllegalArgumentException("The Library Exam sends its passages to a local provider only.");
        }
        this.info = info;
        this.call = call;
        this.prompt = prompt;
        this.maxTokens = Math.min(maxTokens, MAX_ANSWER_TOKENS);
    }

    public static LibrarianProvider of(LlmProvider p, int maxTokens) {
        return new LibrarianProvider(p.info(), p::complete, BUILT_IN, maxTokens);
    }

    /** Through the gateway's retry and breaker wrapper for that provider, with the node's installed template and cap. */
    public static LibrarianProvider of(Resilient r, Prompt installed, int maxTokens) {
        return new LibrarianProvider(r.provider().info(), req -> {
            try {
                return r.call(req).completion();
            } catch (Resilient.Failed f) {
                throw new IllegalStateException(f.last() == null ? "The provider did not answer." : f.last().getMessage());
            }
        }, installed, maxTokens);
    }

    @Override
    public Subjects.Reply ask(String question, List<String> passages, String tag) {
        Prompt.Rendered rendered = prompt.renderAnswer(question, passages, SCHEMA, tag);
        Completion c;
        try {
            c = call.complete(new CompletionRequest(rendered.system(), rendered.user(), "librarian", SCHEMA, 0.0, info.seeds() ? Gateway.SEED : null,
                    maxTokens));
        } catch (Exception e) {
            return Subjects.Reply.failure(e.getMessage() == null ? "The provider did not answer." : e.getMessage());
        }
        return c.refused() ? Subjects.Reply.failure("The model declined to answer.") : new Subjects.Reply(c.text(), null);
    }

    @Override
    public String describe() {
        return "Librarian " + info.name() + " (" + info.kind() + ", model " + info.model() + ", digest " + info.modelDigest() + ", prompt "
                + prompt.sha256() + ")";
    }

    @Override
    public String promptSha256() {
        return prompt.sha256();
    }

    @Override
    public int answerTokens() {
        return maxTokens;
    }
}
