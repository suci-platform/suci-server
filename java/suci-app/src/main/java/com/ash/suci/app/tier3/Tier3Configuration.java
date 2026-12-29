// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier3;

import com.ash.suci.app.graph.GraphStores;
import com.ash.suci.app.profile.ProductionProfile;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.llm.Gateway;
import com.ash.suci.llm.LlmSettings;
import com.ash.suci.llm.Prompt;
import com.ash.suci.llm.change.LlmBudgetChange;
import com.ash.suci.llm.change.LlmPolicyChange;
import com.ash.suci.llm.provider.OpenAiCompatibleProvider;
import com.ash.suci.llm.provider.StubProvider;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.persistence.PgEditionKeys;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Tier 3 (Sprint 10): the gateway, its two maker-checker kinds, the after-publish job and the reservation sweeper. With no provider
 * configured ({@code suci.llm.providers} empty) the gateway exists but refuses everywhere, and no Edition is queued. The production profile
 * refuses to start with the stub, or with an external provider the owner has not signed for.
 */
@Configuration
public class Tier3Configuration {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(Tier3Configuration.class);

    @Bean
    LlmSettings llmSettings(Environment env) {
        LlmSettings s = LlmSettings.from(env::getProperty);
        List<String> refusals = s.productionRefusals();
        if (!refusals.isEmpty()) {
            if (ProductionProfile.production(env)) {
                throw new IllegalStateException(ProductionProfile.message(refusals));
            }
            refusals.forEach(r -> LOG.warn("Tier 3: {} (refused under the production profile)", r));
        }
        return s;
    }

    @Bean
    Gateway llmGateway(DataSource ds, LlmSettings settings, com.ash.suci.app.models.ModelGate gate) {
        Gateway g = new Gateway(ds, settings, Gateway.routes(settings, p -> switch (p.kind()) {
            case "stub" -> new StubProvider(p.name(), p.residency());
            default -> new OpenAiCompatibleProvider(p, settings.connectTimeout(), settings.requestTimeout());
        }, null), gate);
        g.prompts().ensure(Prompt.FACTS, Prompt.FACTS_TEMPLATE, Prompt.FACTS_SCHEMA, "suci");
        LOG.info("Tier 3: providers {}", settings.providers().isEmpty() ? "none (off everywhere)"
                : settings.providers().stream().map(p -> p.name() + " (" + p.residency().wire() + ")").toList());
        return g;
    }

    @Bean
    ChangeHandler llmPolicyChange() {
        return new LlmPolicyChange();
    }

    @Bean
    ChangeHandler llmBudgetChange() {
        return new LlmBudgetChange();
    }

    @Bean
    Tier3Runner tier3Runner(Gateway gateway, PgDock dock, com.ash.suci.dock.extract.DocumentText texts, PgEditionKeys keys, GraphStores store) {
        return new Tier3Runner(gateway, dock, texts, keys, store::writer);
    }

    @Bean
    Extract3Job extract3Job(Tier3Runner runner, com.ash.suci.app.models.ModelGate gate) {
        return new Extract3Job(runner, gate);
    }

    @Bean
    Tier3Sweeper tier3Sweeper(Gateway gateway) {
        return new Tier3Sweeper(gateway);
    }
}
