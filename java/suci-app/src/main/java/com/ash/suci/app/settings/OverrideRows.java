// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.settings;

import com.ash.suci.tools.settings.Secrets;
import com.ash.suci.tools.settings.SettingsFile;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.apache.commons.logging.Log;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;

/**
 * Admin override rows (as Drishti's): the approved settings of {@code config_overrides}, read once at start into a property source placed
 * just below the environment, so the configuration files lose to a row and every launch setting (a settings file, a {@code -D}, an
 * environment variable, an argument) still beats it. Runs after the configuration files are loaded (it needs the database's address).
 * When the database cannot be read the start goes on without rows, with a warning: the files' values hold.
 */
public class OverrideRows implements EnvironmentPostProcessor, Ordered {

    public static final String SOURCE = "suciOverrideRows";

    /** Keys a row may never set: where the node and its database are, who may sign in, the profile, and any secret. */
    static final List<String> PROTECTED = List.of("suci.home", "suci.profile", "suci.node.", "suci.database.", "suci.identity.", "suci.auth.", "suci.keys.", "suci.lake.s3.",
            "suci.admin.maker-checker.",                      // turning off the second person is never itself an override row
            "suci.extract.tier2.",                            // the ML worker's address, its pinned model and plaintext: whom the Dock trusts
            "suci.search.embed.",                             // the embedding worker's address: where passages are sent in the clear
            "suci.models.",                                   // which folder the server loads models (and later runs a runtime) from
            "suci.llm.");                                     // where a passage may be sent, and the owner's allowance for external providers

    private final Log log;

    public OverrideRows(DeferredLogFactory logs) {
        this.log = logs.getLog(OverrideRows.class);
    }

    public static String refusal(String key) {
        if (key == null || !key.matches("(suci|console)\\.[a-z0-9_.-]+")) {
            return "a setting key is suci.<...> or console.<...> in lower case";
        }
        for (String p : PROTECTED) {
            if (key.equals(p) || (p.endsWith(".") && key.startsWith(p))) {
                return key + " cannot be changed in Admin: it is a launch setting (the settings files, the environment or an argument)";
            }
        }
        return SettingsFile.isSecret(key) ? key + " is a secret: secrets live only in secrets.ini, a <key>-file twin or the environment" : null;
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;                    // after Spring's own configuration data
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication app) {
        String url = env.getProperty("suci.database.url");
        if (url == null || url.isBlank() || "false".equalsIgnoreCase(env.getProperty("suci.settings.override-rows", "true"))) {
            return;
        }
        Map<String, Object> rows = new LinkedHashMap<>();
        Properties p = new Properties();
        p.setProperty("user", env.getProperty("suci.database.user", ""));
        String file = env.getProperty("suci.database.password-file", "");
        p.setProperty("password", file.isBlank() ? env.getProperty("suci.database.password", "")
                : Secrets.secret(k -> k.equals("password-file") ? file : null, "suci.database.", "password"));
        p.setProperty("currentSchema", "suci");
        p.setProperty("connectTimeout", "5");
        try (Connection c = DriverManager.getConnection(url, p);
             PreparedStatement ps = c.prepareStatement("SELECT key, value FROM suci.config_overrides WHERE tx_to IS NULL AND key LIKE 'suci.%' ORDER BY key");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                if (refusal(rs.getString(1)) == null) {
                    rows.put(rs.getString(1), rs.getString(2));
                }
            }
        } catch (Exception e) {
            log.warn("Admin override rows not read (" + e.getMessage() + "); the files' values hold");
            return;
        }
        if (rows.isEmpty()) {
            return;
        }
        MutablePropertySources sources = env.getPropertySources();
        MapPropertySource source = new MapPropertySource(SOURCE, rows);
        if (sources.contains(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)) {
            sources.addAfter(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, source);
        } else {
            sources.addFirst(source);
        }
        log.info("Admin override rows in force: " + rows.keySet());
    }
}
