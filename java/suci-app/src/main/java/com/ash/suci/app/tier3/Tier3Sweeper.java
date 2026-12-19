// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier3;

import com.ash.suci.llm.Gateway;
import org.springframework.scheduling.annotation.Scheduled;

/** Gives back budget reservations whose node never settled them (it stopped mid-call). Any node may do it; closing is exactly once. */
public final class Tier3Sweeper {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(Tier3Sweeper.class);
    private final Gateway gateway;

    public Tier3Sweeper(Gateway gateway) {
        this.gateway = gateway;
    }

    @Scheduled(initialDelayString = "${suci.llm.sweep-seconds:30}000", fixedDelayString = "${suci.llm.sweep-seconds:30}000")
    public void sweep() {
        try {
            int n = gateway.sweep();
            if (n > 0) {
                LOG.info("Tier 3: released {} expired budget reservations", n);
            }
        } catch (RuntimeException e) {
            LOG.warn("Tier 3: the reservation sweep failed: {}", e.getMessage());
        }
    }
}
