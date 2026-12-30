// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.llm.store.Jdbc;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import javax.sql.DataSource;

/**
 * The embedder as the node's status shows it (health {@code /ready}): reported, never DOWN, since search answers by words and concepts without it.
 *
 * <p>S15: the hosted embedder's path and residency in {@link #report()}, the health answer anyone may read; for administrators only
 * ({@link #administrators()}) its endpoint host, model and last failure sentence with its time, the backlog of embed jobs and the count of
 * Editions kept inside by policy since start. A passage call's failure appears only while passages are being embedded, so in the public answer
 * it would show a hidden burst of publishing (design §6, review B3). Never a key, a header or a text.
 *
 * <p>Thread-safe: each field is volatile and written whole (an immutable map or a string); the count is a {@link LongAdder}.
 */
public final class EmbedStatus {

    private final String mode;
    private final DataSource ds;
    private volatile String state;
    private volatile Map<String, Object> facts = Map.of();
    private volatile String problem;
    private volatile Map<String, Object> hosted = Map.of();
    private final LongAdder keptInside = new LongAdder();

    public EmbedStatus(String mode) {
        this(mode, null);
    }

    /** @param ds where the backlog is counted for administrators, or null (none shown) */
    public EmbedStatus(String mode, DataSource ds) {
        this.mode = mode;
        this.ds = ds;
        this.state = "loading";
    }

    void ready(Map<String, Object> facts) {
        this.facts = Map.copyOf(facts);
        this.state = "ready";
    }

    void failed(String sentence) {
        this.problem = sentence;
        this.state = "unavailable";
    }

    void off() {
        this.state = "off";
    }

    /** The hosted embedder's facts (path, residency, host, model), set when it is built. */
    void hosted(Map<String, Object> facts) {
        this.hosted = Map.copyOf(facts);
    }

    /** The hosted embedder's last failure, in Sūci's one sentence. A race between two writers loses one sentence, never a key or a text. */
    void hostedFailed(String sentence) {
        Map<String, Object> m = new LinkedHashMap<>(hosted);
        m.put("problem", sentence);
        m.put("problemAt", Instant.now().toString());
        this.hosted = Map.copyOf(m);
    }

    /** The hosted embedder's canary passed again: the last problem is cleared. */
    void hostedWell() {
        Map<String, Object> m = hosted;
        if (m.containsKey("problem")) {
            Map<String, Object> n = new LinkedHashMap<>(m);
            n.remove("problem");
            n.remove("problemAt");
            this.hosted = Map.copyOf(n);
        }
    }

    /** An Edition whose passages policy keeps inside: not queued, not audited one by one, counted here. */
    void keptInside() {
        keptInside.increment();
    }

    public String state() {
        return state;
    }

    public Map<String, Object> report() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", mode);
        m.put("state", state);
        m.putAll(facts);
        if (problem != null) {
            m.put("problem", problem);
        }
        Map<String, Object> h = hosted;
        if (!h.isEmpty()) {
            Map<String, Object> seen = new LinkedHashMap<>();         // path and residency only: what anyone may know of where queries go
            for (String k : PUBLIC_HOSTED) {
                if (h.containsKey(k)) {
                    seen.put(k, h.get(k));
                }
            }
            m.put("hosted", seen);
        }
        return m;
    }

    /** The hosted embedder's facts the public health answer carries. */
    private static final java.util.List<String> PUBLIC_HOSTED = java.util.List.of("path", "residency");

    /**
     * What administrators see besides {@link #report()} (S15 §1): the backlog of embed jobs, installation-wide (the count and the age of the
     * oldest), and the Editions this node kept inside by policy since it started. The search status route shows this to administrators only.
     */
    public Map<String, Object> administrators() {
        Map<String, Object> m = report();
        Map<String, Object> h = hosted;
        if (!h.isEmpty()) {
            m.put("hosted", h);                                       // host, model, identity, the last failure and its time
        }
        m.put("keptInside", keptInside.sum());                        // Editions decided kept inside since start, not passages (review L8)
        if (ds != null) {
            try {
                Jdbc.tx(ds, c -> {
                    try (PreparedStatement ps = c.prepareStatement("SELECT count(*), min(created_at) FROM work_queue WHERE kind = 'embed' "
                            + "AND state IN ('READY','CLAIMED')"); ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        m.put("backlog", rs.getLong(1));
                        Timestamp oldest = rs.getTimestamp(2);
                        if (oldest != null) {
                            m.put("backlogOldest", oldest.toInstant().toString());
                        }
                    }
                    return null;
                });
            } catch (RuntimeException e) {
                m.put("backlog", "unknown");
            }
        }
        return m;
    }
}
