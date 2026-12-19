// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app;

import com.ash.suci.tools.settings.SettingsFile;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * The Sūci backend, as Drishti's: one Spring Boot application that does the work (access, the Directory, keys, sessions, the shell model);
 * the console (suci-ui) only draws what this server decides. Start, as Drishti's server:
 * {@code java -Dsuci.settings.file=/etc/suci/base.ini,/etc/suci/secrets.ini -jar suci-app.jar} (the files are optional; see application.yaml).
 */
@SpringBootApplication
@EnableScheduling
public class SuciApplication {

    /** The system property naming the optional settings files (absolute paths, comma-separated, a later file wins). */
    public static final String SETTINGS_FILE = "suci.settings.file";

    public static void main(String[] args) {
        SettingsFile.applyFrom(SETTINGS_FILE, "suci.home");          // first thing, as Drishti's server: the files become system properties
        for (String f : SettingsFile.filesRead()) {                   // each file by its path; a secret's value never shown
            StringBuilder b = new StringBuilder("settings file ").append(f).append(':');
            SettingsFile.sources().entrySet().stream().filter(e -> e.getValue().equals(f)).map(Map.Entry::getKey).sorted()
                    .forEach(k -> b.append("\n  ").append(k).append(" = ").append(SettingsFile.shown(k, System.getProperty(k))));
            System.out.println(b);
        }
        SpringApplication.run(SuciApplication.class, args);
    }
}
