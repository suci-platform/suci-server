// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.bundled;

import com.ash.suci.app.search.EmbedSettings;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.llm.LlmGateway;
import com.ash.suci.llm.LlmSettings;
import com.ash.suci.llm.bundled.BundledProviderFactory;
import com.ash.suci.llm.bundled.BundledSettings;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Map;
import java.util.function.Function;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * The bundled language model (Sprint 13, module {@code suci-llm-bundled}): the factory of the provider kind {@code bundled}, which the gateway
 * asks for each configured provider of that kind, and the node's {@code llm} readiness. Its children are stopped with the server.
 */
@Configuration
public class BundledLlmConfiguration {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Bean(destroyMethod = "close")
    BundledProviderFactory bundledProviderFactory(Environment env, SuciConfig config, DataSource ds, ObjectProvider<LlmSettings> llm) {
        String node = config.node().id();
        return new BundledProviderFactory(settings(env::getProperty, node), (outcome, detail) -> audit(ds, node, outcome, detail), llm::getIfAvailable);
    }

    /** The bundled settings with the models folder resolved as the embedder's is ({@code suci.models.dir}, beside the jar, the sibling checkout). */
    public static BundledSettings settings(Function<String, String> get, String nodeId) {
        Path models = EmbedSettings.from(get).modelsDir();
        String home = get.apply("suci.home");
        return BundledSettings.from(get, models, Path.of(home == null || home.isBlank() ? "." : home.strip()), nodeId);
    }

    /**
     * {@code suci.llm.providers} as the gateway reads it: when the setting is absent, {@code bundled} on a node that has the bundled model and a
     * runtime for its platform, else empty (Tier 3 off, as before S13). A set value, {@code none} included, is never changed.
     */
    public static String providers(Function<String, String> get, String nodeId, org.slf4j.Logger log) {
        String set = get.apply(LlmSettings.PREFIX + "providers");
        if (set != null) {
            return set;
        }
        String model = get.apply(LlmSettings.PREFIX + "provider." + LlmSettings.BUNDLED + ".model");
        String why;
        try {
            why = BundledProviderFactory.missing(settings(get, nodeId), model == null || model.isBlank() ? LlmSettings.BUNDLED_MODEL : model.strip());
        } catch (IllegalArgumentException e) {
            why = "The bundled language model is not available on this node: " + e.getMessage() + ".";
        }
        if (why != null) {
            log.info("Tier 3: {}", why);
            return "";
        }
        return LlmSettings.BUNDLED;
    }

    /** One {@code llm.model.load} record, the node as the actor; detail never holds a prompt or a passage. */
    static void audit(DataSource ds, String node, String outcome, Map<String, Object> detail) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO audit_log (principal_id, action, target, outcome, "
                + "detail, node_id) VALUES (?, ?, ?, ?, ?::jsonb, ?)")) {
            ps.setString(1, "node:" + node);
            ps.setString(2, LlmGateway.MODEL_LOAD);
            ps.setString(3, String.valueOf(detail.getOrDefault("model", "")));
            ps.setString(4, outcome);
            ps.setString(5, JSON.writeValueAsString(detail));
            ps.setString(6, node);
            ps.executeUpdate();
        } catch (SQLException | com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("the audit log refused a line: " + e.getMessage(), e);
        }
    }
}
