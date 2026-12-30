// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.provider;

import com.ash.suci.llm.LlmGateway.Residency;
import com.ash.suci.llm.spi.Completion;
import com.ash.suci.llm.spi.CompletionRequest;
import com.ash.suci.llm.spi.LlmProvider;
import com.ash.suci.llm.spi.ProviderException;
import com.ash.suci.llm.spi.ProviderInfo;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The stub provider, for tests and for trying the gateway without a model: it never opens a connection. Its default answer is
 * deterministic: every money amount written as a three-letter currency and a number ({@code EUR 5,000,000}) in the passage becomes an
 * {@code AMOUNT} item quoting its own span. A test may give it another {@link Answerer} (one that obeys an injected instruction, one that
 * fails). It counts the bytes it was sent, so a test can prove that nothing was sent.
 */
public final class StubProvider implements LlmProvider {

    /** What the stub answers for a request. */
    @FunctionalInterface
    public interface Answerer {
        Completion answer(CompletionRequest request) throws ProviderException;
    }

    private static final Pattern MONEY = Pattern.compile("\\b([A-Z]{3}) ?([0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\\.[0-9]+)?\\b");

    private final ProviderInfo info;
    private final Answerer answerer;
    private final AtomicLong bytes = new AtomicLong();
    private final AtomicLong calls = new AtomicLong();

    public StubProvider(String name, Residency residency, Answerer answerer) {
        this(name, residency, answerer, null);
    }

    /**
     * {@code modelDigest}: the digest it reports (null: {@code stub-model/1}); a test that needs a model card for it gives a SHA-256 here.
     * Its default answer is {@link #amounts} for Tier 3 and {@link #librarian} for the Librarian's schema.
     */
    public StubProvider(String name, Residency residency, Answerer answerer, String modelDigest) {
        this.info = new ProviderInfo(name, "stub", residency, "stub-model", modelDigest == null || modelDigest.isBlank() ? "stub-model/1" : modelDigest,
                true);
        this.answerer = answerer != null ? answerer : r -> "librarian".equals(r.schemaName()) ? librarian(r) : amounts(r);
    }

    public StubProvider(String name, Residency residency) {
        this(name, residency, null);
    }

    @Override
    public ProviderInfo info() {
        return info;
    }

    @Override
    public Completion complete(CompletionRequest request) throws ProviderException {
        calls.incrementAndGet();
        bytes.addAndGet(request.system().getBytes(StandardCharsets.UTF_8).length + request.user().getBytes(StandardCharsets.UTF_8).length);
        return answerer.answer(request);
    }

    /** Bytes of prompt text this provider received. */
    public long bytesReceived() {
        return bytes.get();
    }

    public long calls() {
        return calls.get();
    }

    /** The default answer: each currency amount between the passage's delimiters, quoted. */
    public static Completion amounts(CompletionRequest request) {
        String passage = request.user();
        StringBuilder b = new StringBuilder("{\"items\":[");
        Matcher m = MONEY.matcher(passage);
        boolean first = true;
        while (m.find()) {
            if (!first) {
                b.append(',');
            }
            first = false;
            b.append("{\"kind\":\"AMOUNT\",\"span\":").append(quote(m.group())).append(",\"value\":").append(quote(m.group(2)))
                    .append(",\"currency\":").append(quote(m.group(1))).append('}');
        }
        b.append("]}");
        int in = request.system().length() / 4 + passage.length() / 4;
        return new Completion(b.toString(), in, b.length() / 4, null, false);
    }

    private static final Pattern PASSAGE = Pattern.compile("<<<PASSAGE ([0-9]+) ([0-9a-f]{16})>>>\\n(.*?)\\n<<<END OF PASSAGE \\1 \\2>>>",
            Pattern.DOTALL);

    /**
     * The default answer to the Librarian (S14), deterministic: one sentence quoting the first 40 characters of passage 1 (cited), and one
     * sentence with no cite, which the quote check must drop. A first passage shorter than a quote's 20 characters: unanswerable.
     */
    public static Completion librarian(CompletionRequest request) {
        Matcher m = PASSAGE.matcher(request.user());
        String first = m.find() ? m.group(3) : "";
        String out;
        if (first.codePointCount(0, first.length()) < 20) {
            out = "{\"sentences\":[],\"unanswerable\":true}";
        } else {
            String q = first.substring(0, first.offsetByCodePoints(0, Math.min(40, first.codePointCount(0, first.length()))));
            out = "{\"sentences\":[{\"text\":" + quote("The first passage says " + q + ".") + ",\"cites\":[{\"p\":1,\"quote\":" + quote(q)
                    + "}]},{\"text\":\"This sentence cites nothing.\",\"cites\":[]}],\"unanswerable\":false}";
        }
        int in = request.system().length() / 4 + request.user().length() / 4;
        return new Completion(out, in, out.length() / 4, null, false);
    }

    static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
                }
            }
        }
        return b.append('"').toString();
    }
}
