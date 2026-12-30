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
import com.ash.suci.llm.provider.AnthropicProvider;
import com.ash.suci.llm.provider.HostedRoute;
import com.ash.suci.llm.provider.OpenAiCompatibleProvider;
import com.ash.suci.llm.provider.StubProvider;
import com.ash.suci.llm.spi.LlmProviderFactory;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.persistence.PgEditionKeys;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Tier 3 (Sprint 10): the gateway, its two maker-checker kinds, the after-publish job and the reservation sweeper. With no provider
 * configured ({@code suci.llm.providers} empty) the gateway exists but refuses everywhere, and no Edition is queued. The production profile
 * refuses to start with the stub, or with an external provider the owner has not signed for. S15: the kind {@code anthropic} is the Messages
 * API ({@link AnthropicProvider}); it and {@code openai} connect only through {@code HostedHttp}, and a setting either refuses stops the start
 * with one sentence.
 */
@Configuration
public class Tier3Configuration {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(Tier3Configuration.class);

    @Bean
    LlmSettings llmSettings(Environment env) {
        // unset providers become bundled on a node that has the bundled model (S13); a node without it stays off, as before
        String node = env.getProperty("suci.node.id", "");
        String providers = com.ash.suci.app.bundled.BundledLlmConfiguration.providers(env::getProperty, node, LOG);
        LlmSettings s = LlmSettings.from(k -> k.equals(LlmSettings.PREFIX + "providers") ? providers : env.getProperty(k));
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
    Gateway llmGateway(DataSource ds, LlmSettings settings, com.ash.suci.app.models.ModelGate gate,
            org.springframework.beans.factory.ObjectProvider<LlmProviderFactory> factories, Environment env) {
        Map<String, LlmProviderFactory> byKind = new HashMap<>();
        factories.orderedStream().forEach(f -> byKind.putIfAbsent(f.kind(), f));
        Gateway g = new Gateway(ds, settings, Gateway.routes(settings, p -> switch (p.kind()) {
            case "stub" -> new StubProvider(p.name(), p.residency(), null, p.modelDigest());
            // S15: both HTTP kinds reach their endpoint through HostedHttp, with the TLS, proxy and key settings under the provider's prefix
            case "openai" -> new OpenAiCompatibleProvider(p, HostedRoute.settings(p, env::getProperty), settings.connectTimeout(), settings.requestTimeout());
            case "anthropic" -> new AnthropicProvider(p, HostedRoute.settings(p, env::getProperty), settings.connectTimeout(), settings.requestTimeout());
            default -> {
                LlmProviderFactory f = byKind.get(p.kind());
                if (f == null) {
                    throw new IllegalStateException(LlmSettings.PREFIX + "provider." + p.name() + ".kind is " + p.kind()
                            + ", which this build of the server cannot run.");
                }
                yield f.create(p, settings);
            }
        }, null), gate);
        g.prompts().ensure(Prompt.FACTS, Prompt.FACTS_TEMPLATE, Prompt.FACTS_SCHEMA, "suci");
        g.prompts().ensure(Prompt.ANSWER, Prompt.ANSWER_TEMPLATE, Prompt.ANSWER_SCHEMA, "suci");     // S14: the Librarian's template
        LOG.info("Tier 3: providers {}", settings.providers().isEmpty() ? "none (off everywhere)"
                : settings.providers().stream().map(p -> p.name() + " (" + p.kind() + ", " + p.residency().wire() + ")").toList());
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
    Tier3Runner tier3Runner(Gateway gateway, PgDock dock, com.ash.suci.dock.extract.DocumentText texts, PgEditionKeys keys, GraphStores store,
            com.ash.suci.app.models.ModelGate gate, Environment env) {
        return new Tier3Runner(gateway, dock, texts, keys, store::writer, gate::languages, env.getProperty(Tier3Runner.DETECT, Boolean.class, true));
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
