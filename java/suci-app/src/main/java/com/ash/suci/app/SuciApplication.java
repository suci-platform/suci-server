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
        System.out.println("temp folder " + ownTempFolder());
        SpringApplication.run(SuciApplication.class, args);
    }

    /** This node's temporary folder, as chosen at start. */
    public static volatile java.nio.file.Path tempFolder;

    /**
     * Sūci keeps its temporary files in its own folder, never in the system's {@code /tmp}. The JVM reads {@code java.io.tmpdir} once,
     * when it starts, so the folder is given there: {@code bin/suci-server} and the container do it ({@code SUCI_TEMP_DIR}, or
     * {@code <suci.home>/tmp}). Started any other way, Tomcat's files (its base and document root) are still put in
     * {@code <suci.home>/tmp}, and a warning says that libraries writing to {@code java.io.tmpdir} will use the system's folder.
     */
    static java.nio.file.Path ownTempFolder() {
        String given = System.getProperty("java.io.tmpdir", "");
        boolean systemDefault = isSystemTemp(given, System.getenv());
        java.nio.file.Path tmp;
        if (!systemDefault) {
            tmp = java.nio.file.Path.of(given);
        } else {
            String env = System.getenv("SUCI_TEMP_DIR");
            String home = System.getProperty("suci.home", System.getenv().getOrDefault("SUCI_HOME", "."));
            tmp = env != null && !env.isBlank() ? java.nio.file.Path.of(env.strip()) : java.nio.file.Path.of(home.isBlank() ? "." : home, "tmp");
            System.err.println("WARNING: java.io.tmpdir is the system's " + given + ": start Sūci with bin/suci-server (or -Djava.io.tmpdir=" + tmp
                    + ") so that no library writes there. Tomcat's files go to " + tmp + " meanwhile.");
        }
        tmp = tmp.toAbsolutePath().normalize();
        try {
            java.nio.file.Files.createDirectories(tmp.resolve("tomcat"));
            java.nio.file.Files.createDirectories(tmp.resolve("docbase"));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("cannot prepare the temp folder " + tmp + ": " + e.getMessage(), e);
        }
        System.setProperty("server.tomcat.basedir", tmp.resolve("tomcat").toString());
        tempFolder = tmp;
        return tmp;
    }

    /**
     * Whether a {@code java.io.tmpdir} is the system's shared folder: {@code /tmp} or {@code /var/tmp}, or on Windows {@code %TEMP%},
     * {@code %TMP%}, {@code %LOCALAPPDATA%\Temp} or {@code %SystemRoot%\Temp} (compared without case, slash direction or a trailing slash).
     */
    static boolean isSystemTemp(String given, Map<String, String> env) {
        if (given == null || given.isBlank()) {
            return true;
        }
        java.util.List<String> system = new java.util.ArrayList<>(java.util.List.of("/tmp", "/var/tmp"));
        for (String k : java.util.List.of("TEMP", "TMP")) {
            String v = env.get(k);
            if (v != null && !v.isBlank()) {
                system.add(v);
            }
        }
        String local = env.get("LOCALAPPDATA");
        if (local != null && !local.isBlank()) {
            system.add(local + "\\Temp");
        }
        String root = env.get("SystemRoot");
        if (root != null && !root.isBlank()) {
            system.add(root + "\\Temp");
        }
        String g = comparable(given);
        return system.stream().map(SuciApplication::comparable).anyMatch(g::equals);
    }

    private static String comparable(String path) {
        String p = path.strip().replace('\\', '/');
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p.toLowerCase(java.util.Locale.ROOT);
    }
}
