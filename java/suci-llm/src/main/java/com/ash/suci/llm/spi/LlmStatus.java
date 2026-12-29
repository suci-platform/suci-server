// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.spi;

import java.util.Map;

/**
 * The node's language model as {@code /api/v1/health/ready} shows it (Sprint 13, under {@code llm}): reported, never DOWN, since the server
 * publishes with Tier 1 and Tier 2 when Tier 3 is off. A module that runs a model on this node (the bundled one) supplies it as a bean;
 * without one the server reports {@code off} (no provider) or {@code idle} (providers configured, none run here).
 */
public interface LlmStatus {

    /** One of these. */
    String OFF = "off", IDLE = "idle", STARTING = "starting", READY = "ready", UNAVAILABLE = "unavailable";

    /** At least {@code state}; {@code problem}, one sentence, when the state is {@link #UNAVAILABLE}. Never a prompt or a passage. */
    Map<String, Object> report();
}
