// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.tier2.Tier2Settings;
import com.ash.suci.embed.hosted.OpenAiEmbedder;
import com.ash.suci.embed.hosted.RateGate;
import com.ash.suci.hosted.HostedSettings;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.function.Function;

/**
 * The embedder's settings ({@code suci.search.embed.*}), all launch settings. {@code mode}: {@code in-server} (the default: the model
 * runs inside this server), {@code worker} (the default when {@code endpoint} is set: an ML worker over gRPC, as before S11) or {@code off}.
 * Which model runs is not a setting: the database says it ({@code embed_models}), with the hash of its file or of its identity.
 *
 * <p>S15: {@code mode} says how a <em>file</em> model runs. A <em>hosted</em> model is reached at the endpoint {@code suci.search.embed.hosted.*}
 * names ({@link Hosted}); with no {@code hosted.base-url} (the default) nothing hosted can be used on this node and nothing leaves it. One
 * abstraction: which embedder answers is configuration only, and no caller branches on it.
 *
 * @param hosted the hosted endpoint and its caps, or null when none is named
 */
public record EmbedSettings(Mode mode, String endpoint, int concurrency, Duration deadline, int attempts, Duration backoff, int batch, Path modelsDir,
        Path cacheDir, int passageThreads, int queryThreads, Hosted hosted) {

    /**
     * The hosted endpoint (S15, design §7), all launch settings under {@code suci.search.embed.hosted.} (no Admin override row can set them:
     * {@code OverrideRows} refuses the whole {@code suci.search.embed.} prefix). The API key is a secret: {@code secrets.ini}, its {@code -file}
     * twin or the environment only.
     *
     * @param endpoint          where, how far a text travels (residency), the key, TLS and proxy
     * @param caps              Sūci's own caps ({@code requests-per-minute} 300, {@code tokens-per-minute} 1,000,000, {@code tokens-per-day} none)
     * @param batchChars        the most characters in one request ({@code batch-chars}, 100,000)
     * @param allowExternal     {@code suci.search.embed.allow-external}: the owner's allowance, which production needs for residency external
     * @param allowExternalSignature the owner's Ed25519 signatures (base64, comma separated) over each external model's host, residency and identity
     * @param ownerPublicKeyFile the owner's public key for those signatures
     */
    public record Hosted(HostedSettings endpoint, RateGate.Caps caps, int batchChars, boolean allowExternal, String allowExternalSignature,
            Path ownerPublicKeyFile) {

        @Override
        public String toString() {                            // the endpoint masks its key; the signature is not a secret but is long
            return "Hosted[" + endpoint.host() + ", " + endpoint.residency() + ", " + caps + ", batchChars=" + batchChars + ", allowExternal=" + allowExternal + "]";
        }
    }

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
    /** The hosted endpoint's settings' prefix ({@link HostedSettings}'s keys under it). */
    public static final String HOSTED = PREFIX + "hosted.";
    public static final String ALLOW_EXTERNAL = PREFIX + "allow-external";
    public static final String ALLOW_EXTERNAL_SIGNATURE = PREFIX + "allow-external-signature";
    public static final String OWNER_PUBLIC_KEY_FILE = PREFIX + "owner-public-key-file";

    /** Mode {@code worker} at {@code endpoint} (or off when it is empty), with the in-server defaults beside it. */
    public EmbedSettings(String endpoint, int concurrency, Duration deadline, int attempts, Duration backoff, int batch) {
        this(endpoint.isBlank() ? Mode.OFF : Mode.WORKER, endpoint.strip(), concurrency, deadline, attempts, backoff, batch, defaultModelsDir(),
                Path.of(".").toAbsolutePath().normalize().resolve("cache").resolve("models"), defaultPassageThreads(), 2, null);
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
                models, cache, integer(get, "passage-threads", defaultPassageThreads(), 1, 16), integer(get, "query-threads", 2, 1, 8), hosted(get));
    }

    /** The hosted endpoint, or null when {@code hosted.base-url} is not set: off by default. */
    static Hosted hosted(Function<String, String> get) {
        HostedSettings endpoint = HostedSettings.from(HOSTED, OpenAiEmbedder.DEFAULT_PATH, get).orElse(null);
        if (endpoint == null) {
            return null;
        }
        long day = whole(get, "hosted.tokens-per-day", 0, 0, Long.MAX_VALUE);
        RateGate.Caps caps = new RateGate.Caps((int) whole(get, "hosted.requests-per-minute", 300, 1, 100_000), whole(get, "hosted.tokens-per-minute",
                1_000_000, 1, Long.MAX_VALUE), day);
        String key = get.apply(OWNER_PUBLIC_KEY_FILE), sig = get.apply(ALLOW_EXTERNAL_SIGNATURE);
        Path keyFile;
        try {
            keyFile = key == null || key.isBlank() ? null : Path.of(key.strip());
        } catch (java.nio.file.InvalidPathException e) {
            throw new IllegalArgumentException(OWNER_PUBLIC_KEY_FILE + " is not a file path on this system.");
        }
        return new Hosted(endpoint, caps, (int) whole(get, "hosted.batch-chars", 100_000, 1_000, 10_000_000), Boolean.parseBoolean(String.valueOf(get
                .apply(ALLOW_EXTERNAL)).strip()), sig == null || sig.isBlank() ? null : sig.strip(), keyFile);
    }

    /** Whether a hosted endpoint is named on this node. */
    public boolean hostedOn() {
        return hosted != null;
    }

    /** The hosted embedder's passage settings: the batch, attempts, back-off and deadline of {@code suci.search.embed.*}, and the caps. */
    public OpenAiEmbedder.Settings hostedSettings() {
        return new OpenAiEmbedder.Settings(batch, hosted.batchChars(), attempts, backoff, deadline, hosted.caps());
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

    private static long whole(Function<String, String> get, String key, long dflt, long least, long most) {
        String v = get.apply(PREFIX + key);
        try {
            long n = v == null || v.isBlank() ? dflt : Long.parseLong(v.strip().replace("_", "").replace(",", ""));
            if (n >= least && n <= most) {
                return n;
            }
        } catch (NumberFormatException e) {
            // the same sentence below
        }
        throw new IllegalArgumentException(PREFIX + key + " must be a whole number from " + least + (most == Long.MAX_VALUE ? " up" : " to " + most) + ".");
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
