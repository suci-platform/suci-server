// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import java.util.LinkedHashMap;
import java.util.Map;

/** The embedder as the node's status shows it (health {@code /ready}): reported, never DOWN, since search answers by words and concepts without it. */
public final class EmbedStatus {

    private final String mode;
    private volatile String state;
    private volatile Map<String, Object> facts = Map.of();
    private volatile String problem;

    public EmbedStatus(String mode) {
        this.mode = mode;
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
        return m;
    }
}
