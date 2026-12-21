// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import com.ash.suci.core.CallNumber;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Function;

/**
 * Tier 2's settings ({@code suci.extract.tier2.*}). Off by default: nothing is read from the worker unless a subtree is named in
 * {@code enabled-under}. {@code window-words} counts the words the worker itself counts (see {@link Windows}).
 *
 * <pre>
 * extract.tier2.enabled-under: ou=Risk,o=Bank;ou=Legal,o=Bank   # ';' between Call Numbers (a Call Number has commas); empty: off everywhere
 * extract.tier2.endpoint: 127.0.0.1:19497                       # host:port of the worker (plain text: it is on the node's own host or network)
 * extract.tier2.labels: person,organisation,location            # in this order, which is part of the fingerprint
 * extract.tier2.threshold: 0.5                                  # in (0, 1)
 * extract.tier2.model-sha256:                                   # pin: the worker refuses to answer when it runs another model
 * extract.tier2.window-words: 384  .concurrency: 2  .deadline-seconds: 30  .attempts: 3  .backoff-millis: 200  .batch: 8
 * </pre>
 */
public record Tier2Settings(List<CallNumber> enabledUnder, String endpoint, List<String> labels, double threshold, String modelSha256,
        int windowWords, int concurrency, Duration deadline, int attempts, Duration backoff, int batch) {

    public static final String PREFIX = "suci.extract.tier2.";
    /** The most words in one window: the longest the model takes. */
    public static final int MAX_WINDOW_WORDS = 384;

    public Tier2Settings {
        enabledUnder = List.copyOf(enabledUnder);
        labels = List.copyOf(labels);
        if (!enabledUnder.isEmpty()) {
            require(endpoint != null && !endpoint.isBlank(), "extract.tier2.endpoint is required when Tier 2 is enabled");
            require(!labels.isEmpty(), "extract.tier2.labels is required when Tier 2 is enabled");
        }
        require(threshold > 0 && threshold < 1, "extract.tier2.threshold must be between 0 and 1, not 0 and not 1: " + threshold);
        require(windowWords >= 16 && windowWords <= MAX_WINDOW_WORDS, "extract.tier2.window-words must be between 16 and " + MAX_WINDOW_WORDS);
        require(concurrency >= 1 && concurrency <= 64, "extract.tier2.concurrency must be between 1 and 64");
        require(attempts >= 1 && attempts <= 10, "extract.tier2.attempts must be between 1 and 10");
        require(batch >= 1 && batch <= 64, "extract.tier2.batch must be between 1 and 64");
        require(deadline.toMillis() >= 100, "extract.tier2.deadline-seconds is too short");
        require(modelSha256 == null || modelSha256.isEmpty() || modelSha256.matches("[0-9a-f]{64}"),
                "extract.tier2.model-sha256 must be 64 lower-case hex digits");
    }

    /** From the server's properties ({@code get}: a property's value, or null). */
    public static Tier2Settings from(Function<String, String> get) {
        List<CallNumber> roots = new ArrayList<>();
        for (String dn : opt(get, "enabled-under", "").split(";")) {
            if (!dn.isBlank()) {
                roots.add(CallNumber.parse(dn.strip()));
            }
        }
        List<String> labels = new ArrayList<>(new LinkedHashSet<>(
                java.util.Arrays.stream(opt(get, "labels", "").split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList()));
        return new Tier2Settings(roots, opt(get, "endpoint", ""), labels, Double.parseDouble(opt(get, "threshold", "0.5")),
                opt(get, "model-sha256", ""), integer(get, "window-words", MAX_WINDOW_WORDS), integer(get, "concurrency", 2),
                Duration.ofSeconds(integer(get, "deadline-seconds", 30)), integer(get, "attempts", 3),
                Duration.ofMillis(integer(get, "backoff-millis", 200)), integer(get, "batch", 8));
    }

    /** Whether a plaintext connection may go to a worker off this host ({@code allow-plaintext-remote}, default false). */
    public static final String ALLOW_PLAINTEXT_REMOTE = PREFIX + "allow-plaintext-remote";

    /**
     * What makes the worker untrusted, each one sentence, for the production profile to refuse: Tier 2 on with no pinned model (a swapped
     * model would write mentions unchecked), and plaintext gRPC to a worker that is not on this host unless {@code allowPlaintextRemote}
     * says the network between them is trusted. Empty when Tier 2 is off.
     */
    public List<String> trustRefusals(boolean allowPlaintextRemote) {
        List<String> out = new ArrayList<>();
        if (enabledUnder.isEmpty()) {
            return out;
        }
        if (modelSha256 == null || modelSha256.isBlank()) {
            out.add(PREFIX + "model-sha256 is empty: with Tier 2 on, production pins the model the worker runs");
        }
        if (!loopback(endpoint) && !allowPlaintextRemote) {
            out.add(PREFIX + "endpoint " + endpoint + " is not on this host and the connection is plaintext; set " + ALLOW_PLAINTEXT_REMOTE
                    + "=true only if the network between them is trusted");
        }
        return out;
    }

    /** Whether {@code host:port} (optionally {@code dns:///host:port}) names this host by a loopback address or {@code localhost}. */
    public static boolean loopback(String endpoint) {
        String e = endpoint == null ? "" : endpoint.strip();
        if (e.startsWith("dns:///")) {
            e = e.substring("dns:///".length());
        }
        String host;
        if (e.startsWith("[")) {
            int end = e.indexOf(']');
            host = end < 0 ? e : e.substring(1, end);
        } else {
            int colon = e.lastIndexOf(':');
            host = colon < 0 ? e : e.substring(0, colon);
        }
        host = host.toLowerCase(java.util.Locale.ROOT);
        return host.equals("localhost") || host.equals("::1") || host.matches("127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");
    }

    /** Whether Tier 2 runs for a Volume: it lies in a named subtree. */
    public boolean enabledFor(CallNumber volume) {
        for (CallNumber root : enabledUnder) {
            if (root.contains(volume)) {
                return true;
            }
        }
        return false;
    }

    private static String opt(Function<String, String> get, String key, String dflt) {
        String v = get.apply(PREFIX + key);
        return v == null || v.isBlank() ? dflt : v.strip();
    }

    private static int integer(Function<String, String> get, String key, int dflt) {
        String v = opt(get, key, String.valueOf(dflt));
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("extract.tier2." + key + " must be a whole number: " + v);
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new IllegalArgumentException(message);
        }
    }
}
