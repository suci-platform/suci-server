// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.settings;

import com.ash.suci.tools.settings.Secrets;
import com.ash.suci.tools.settings.SettingsFile;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code <key>-file} twins (as Drishti's {@code Secrets.secret}): a secret given as a file whose first line is its value, such as a mounted
 * Kubernetes or Docker secret ({@code database.password-file=/run/secrets/db}). The twin wins over the value; it is then dropped.
 */
public final class SecretFiles {

    private SecretFiles() {
    }

    /** Flat {@code suci.*} properties (without the prefix) with every secret's file twin read. */
    public static Map<String, String> resolve(Map<String, String> flat) {
        Map<String, String> out = new LinkedHashMap<>(flat);
        for (Map.Entry<String, String> e : flat.entrySet()) {
            String k = e.getKey();
            if (!k.endsWith("-file")) {
                continue;
            }
            out.remove(k);
            String base = k.substring(0, k.length() - "-file".length());
            if (e.getValue() != null && !e.getValue().isBlank() && SettingsFile.isSecret(base)) {
                out.put(base, Secrets.secret(key -> key.equals(k) ? e.getValue() : null, "suci.", base));
            }
        }
        return out;
    }
}
