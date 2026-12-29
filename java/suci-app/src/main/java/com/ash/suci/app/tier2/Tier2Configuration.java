// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import com.ash.suci.app.dock.DockService;
import com.ash.suci.app.graph.GraphStores;
import com.ash.suci.app.profile.ProductionProfile;
import java.util.List;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** Tier 2 (Sprint 9): wired into the Dock only when a subtree turns it on ({@code suci.extract.tier2.enabled-under}); off, nothing connects. */
@Configuration
public class Tier2Configuration {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(Tier2Configuration.class);

    @Bean
    Tier2Settings tier2Settings(Environment env) {
        Tier2Settings s = Tier2Settings.from(env::getProperty);
        List<String> refusals = s.trustRefusals(env.getProperty(Tier2Settings.ALLOW_PLAINTEXT_REMOTE, Boolean.class, false));
        if (!refusals.isEmpty()) {
            if (ProductionProfile.production(env)) {
                throw new IllegalStateException(ProductionProfile.message(refusals));
            }
            refusals.forEach(r -> LOG.warn("Tier 2: {} (refused under the production profile)", r));
        }
        return s;
    }

    @Bean(destroyMethod = "close")
    Tier2Client tier2Client(Tier2Settings settings) {
        return settings.enabledUnder().isEmpty() ? null : Tier2Client.connect(settings);
    }

    @Bean
    SmartInitializingSingleton tier2Wiring(DockService dock, Tier2Settings settings, org.springframework.beans.factory.ObjectProvider<Tier2Client> client,
            GraphStores store, com.ash.suci.dock.extract.DocumentText texts, com.ash.suci.app.models.ModelGate gate) {
        return () -> {
            Tier2Client c = client.getIfAvailable();
            if (c != null) {
                dock.tier2(new Tier2Step(settings, texts, c, store::writer, gate));
            }
        };
    }
}
