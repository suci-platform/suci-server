// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.settings;

import com.ash.suci.tools.settings.SettingsFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;

/** Where a setting's value came from (Drishti's Admin > Configuration): an argument, a settings file, -D, the environment, an Admin row or a file. */
public final class SettingsOrigin {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^:}]+)");

    private SettingsOrigin() {
    }

    public static String of(ConfigurableEnvironment env, String key) {
        for (PropertySource<?> s : env.getPropertySources()) {
            if (!(s instanceof EnumerablePropertySource<?> e) || !e.containsProperty(key) && !relaxed(e, key)) {
                continue;
            }
            String n = s.getName();
            if (n.equals("commandLineArgs")) {
                return "argument";
            }
            if (n.equals("systemProperties")) {
                String f = SettingsFile.sourceOf(key);
                return f != null ? "settings file " + f : "system property (-D)";
            }
            if (n.equals("systemEnvironment")) {
                return "environment";
            }
            if (n.equals(OverrideRows.SOURCE)) {
                return "Admin override row";
            }
            String file = n.contains("application.local.yaml") ? "application.local.yaml" : n.contains("application.yaml") ? "application.yaml" : n;
            Object raw = e.getProperty(key);
            if (raw != null) {                                   // a placeholder: name the variable or key that gave the value
                Matcher m = PLACEHOLDER.matcher(raw.toString());
                while (m.find()) {
                    String name = m.group(1);
                    if (System.getenv(name) != null) {
                        return file + " via environment " + name;
                    }
                    if (System.getProperty(name) != null) {
                        String f = SettingsFile.sourceOf(name);
                        return file + " via " + (f != null ? "settings file " + f + " (" + name + ")" : "-D" + name);
                    }
                }
            }
            return file;
        }
        return "default";
    }

    private static boolean relaxed(EnumerablePropertySource<?> s, String key) {
        return s.getName().equals("systemEnvironment") && s.containsProperty(key.toUpperCase().replace(".", "_").replace("-", ""));
    }
}
