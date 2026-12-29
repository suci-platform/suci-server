// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.tier2.Tier2Settings;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.function.Function;

/**
 * The embedder's settings ({@code suci.search.embed.*}), all launch settings. {@code mode}: {@code in-server} (the default: the model
 * runs inside this server), {@code worker} (the default when {@code endpoint} is set: an ML worker over gRPC, as before S11) or {@code off}.
 * Which model runs is not a setting: the database says it ({@code embed_models}), with the hash of its file.
 */
public record EmbedSettings(Mode mode, String endpoint, int concurrency, Duration deadline, int attempts, Duration backoff, int batch, Path modelsDir,
        Path cacheDir, int passageThreads, int queryThreads) {

    public enum Mode {
        IN_SERVER("in-server"), WORKER("worker"), OFF("off");

        public final String text;

        Mode(String text) {
            this.text = text;
        }
    }

    public static final String PREFIX = "suci.search.embed.";
    /** Whether passages may go in plain text to a worker off this host. */
    public static final String ALLOW_PLAINTEXT_REMOTE = PREFIX + "allow-plaintext-remote";
    public static final String MODELS_DIR = PREFIX + "models-dir";
    /** Where every model folder is (environment {@code SUCI_MODELS_DIR}); {@link #MODELS_DIR} overrides it for the embedder. */
    public static final String SHARED_MODELS_DIR = "suci.models.dir";
    /** Set by the launchers of a checkout: the sibling {@code suci-models}, used when nothing above names a folder. */
    public static final String CHECKOUT_MODELS_DIR = "suci.models.checkout-dir";

    /** Mode {@code worker} at {@code endpoint} (or off when it is empty), with the in-server defaults beside it. */
    public EmbedSettings(String endpoint, int concurrency, Duration deadline, int attempts, Duration backoff, int batch) {
        this(endpoint.isBlank() ? Mode.OFF : Mode.WORKER, endpoint.strip(), concurrency, deadline, attempts, backoff, batch, defaultModelsDir(),
                Path.of(".").toAbsolutePath().normalize().resolve("cache").resolve("models"), defaultPassageThreads(), 2);
    }

    public static EmbedSettings from(Function<String, String> get) {
        String e = get.apply(PREFIX + "endpoint");
        String endpoint = e == null ? "" : e.strip();
        String m = get.apply(PREFIX + "mode");
        Mode mode;
        if (m == null || m.isBlank()) {
            mode = endpoint.isEmpty() ? Mode.IN_SERVER : Mode.WORKER;
        } else {
            mode = switch (m.strip().toLowerCase(Locale.ROOT)) {
                case "in-server" -> Mode.IN_SERVER;
                case "worker" -> Mode.WORKER;
                case "off" -> Mode.OFF;
                default -> throw new IllegalArgumentException(PREFIX + "mode must be in-server, worker or off: " + m);
            };
        }
        if (mode == Mode.WORKER && endpoint.isEmpty()) {
            throw new IllegalArgumentException(PREFIX + "mode is worker but " + PREFIX + "endpoint is empty");
        }
        String home = get.apply("suci.home");
        Path homeDir = Path.of(home == null || home.isBlank() ? "." : home.strip()).toAbsolutePath().normalize();
        String md = get.apply(MODELS_DIR), cd = get.apply(PREFIX + "cache-dir");
        Path models = modelsDir(md, get.apply(SHARED_MODELS_DIR), defaultModelsDir(), get.apply(CHECKOUT_MODELS_DIR));
        Path cache = cd == null || cd.isBlank() ? homeDir.resolve("cache").resolve("models") : Path.of(cd.strip()).toAbsolutePath().normalize();
        return new EmbedSettings(mode, endpoint, integer(get, "concurrency", 2, 1, 64), Duration.ofSeconds(integer(get, "deadline-seconds", 60, 1, 600)),
                integer(get, "attempts", 3, 1, 10), Duration.ofMillis(integer(get, "backoff-millis", 200, 1, 60_000)), integer(get, "batch", 32, 1, 256),
                models, cache, integer(get, "passage-threads", defaultPassageThreads(), 1, 16), integer(get, "query-threads", 2, 1, 8));
    }

    /** Whether vectors are made at all (in this server or by a worker). */
    public boolean on() {
        return mode != Mode.OFF;
    }

    public boolean worker() {
        return mode == Mode.WORKER;
    }

    public boolean inServer() {
        return mode == Mode.IN_SERVER;
    }

    /** Whether passages would leave this host in plain text. */
    public boolean remote() {
        return worker() && !Tier2Settings.loopback(endpoint);
    }

    /** A quarter of the cores, 1 to 16. */
    static int defaultPassageThreads() {
        return Math.max(1, Math.min(16, Runtime.getRuntime().availableProcessors() / 4));
    }

    /**
     * The embedder's override, else {@code suci.models.dir}, else {@code models} beside the jar, else the checkout's sibling {@code suci-models};
     * when none is there, the folder beside the jar, so that the one sentence names a path.
     */
    static Path modelsDir(String override, String shared, Path besideJar, String checkout) {
        for (String set : new String[] {override, shared}) {
            if (set != null && !set.isBlank()) {
                return Path.of(set.strip()).toAbsolutePath().normalize();
            }
        }
        if (!Files.isDirectory(besideJar) && checkout != null && !checkout.isBlank()) {
            Path sibling = Path.of(checkout.strip()).toAbsolutePath().normalize();
            if (Files.isDirectory(sibling)) {
                return sibling;
            }
        }
        return besideJar;
    }

    /**
     * {@code models} beside the jar the server runs from ({@code java -jar suci-app.jar}); run any other way (an IDE, the tests), beside the
     * folder of the server's classes, where there is none, so nothing is loaded unless a setting says where.
     */
    static Path defaultModelsDir() {
        String cp = System.getProperty("java.class.path", "");
        if (!cp.isEmpty() && !cp.contains(java.io.File.pathSeparator) && cp.endsWith(".jar")) {
            Path jar = Path.of(cp).toAbsolutePath().normalize();
            if (Files.isRegularFile(jar) && jar.getParent() != null) {
                return jar.getParent().resolve("models");
            }
        }
        try {
            Path classes = Path.of(EmbedSettings.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return (classes.getParent() == null ? classes : classes.getParent()).resolve("models");
        } catch (Exception e) {
            return Path.of("models").toAbsolutePath().normalize();
        }
    }

    private static int integer(Function<String, String> get, String key, int dflt, int least, int most) {
        String v = get.apply(PREFIX + key);
        try {
            int n = v == null || v.isBlank() ? dflt : Integer.parseInt(v.strip());
            if (n >= least && n <= most) {
                return n;
            }
        } catch (NumberFormatException e) {
            // the same sentence below
        }
        throw new IllegalArgumentException(PREFIX + key + " must be a whole number from " + least + " to " + most + ": " + v);
    }
}
