// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.bundled;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.function.Function;

/**
 * The bundled model's launch settings ({@code suci.llm.bundled.*}; an Admin override row cannot set them). The model folder itself is the
 * provider's {@code llm.provider.<name>.model}.
 *
 * <pre>
 * suci.llm.bundled.runtime: llama-server-v1.2.0    # the folder under &lt;suci.models.dir&gt;/runtime/
 * suci.llm.bundled.runtime-dir:                    # an unpacked runtime, for a noexec cache or an allow-listed program folder
 * suci.llm.bundled.start: on-demand                # or at-boot (started in the background once the server is up)
 * suci.llm.bundled.idle-minutes: 30                # 0: never stopped for idleness
 * suci.llm.bundled.threads:                        # half the cores, 2 to 12
 * suci.llm.bundled.context-tokens: 8192
 * suci.llm.bundled.min-ram-gb: 8
 * suci.llm.bundled.start-seconds: 120              # patience for load and warm-up
 * </pre>
 *
 * @param modelsDir where every model folder and {@code runtime/} are ({@code suci.models.dir}, resolved by the server)
 * @param home      the node's home ({@code suci.home}): {@code cache/}, {@code run/} and {@code logs/} are under it
 */
public record BundledSettings(Path modelsDir, Path home, String nodeId, String runtime, Path runtimeDir, Start start, Duration idle, int threads,
        int contextTokens, int minRamGb, Duration startTimeout) {

    public static final String PREFIX = "suci.llm.bundled.";
    public static final String DEFAULT_RUNTIME = "llama-server-v1.2.0";

    public enum Start {
        ON_DEMAND, AT_BOOT
    }

    public BundledSettings {
        require(runtime != null && runtime.matches("[A-Za-z0-9][A-Za-z0-9._-]*"), PREFIX + "runtime is a folder name under runtime/");
        require(threads >= 1 && threads <= 256, PREFIX + "threads must be between 1 and 256");
        require(contextTokens >= 512 && contextTokens <= 131_072, PREFIX + "context-tokens must be between 512 and 131072");
        require(minRamGb >= 0 && minRamGb <= 4096, PREFIX + "min-ram-gb must be between 0 and 4096");
        require(!idle.isNegative(), PREFIX + "idle-minutes is not negative");
        require(startTimeout.toSeconds() >= 1, PREFIX + "start-seconds must be at least 1");
    }

    public static BundledSettings from(Function<String, String> get, Path modelsDir, Path home, String nodeId) {
        String start = opt(get, "start", "on-demand").toLowerCase(Locale.ROOT);
        Start s = switch (start) {
            case "on-demand" -> Start.ON_DEMAND;
            case "at-boot" -> Start.AT_BOOT;
            default -> throw new IllegalArgumentException(PREFIX + "start is on-demand or at-boot: " + start);
        };
        String rd = opt(get, "runtime-dir", null);
        return new BundledSettings(modelsDir.toAbsolutePath().normalize(), home.toAbsolutePath().normalize(), nodeId, opt(get, "runtime", DEFAULT_RUNTIME),
                rd == null ? null : Path.of(rd).toAbsolutePath().normalize(), s, Duration.ofMinutes(integer(get, "idle-minutes", 30)),
                integer(get, "threads", defaultThreads()), integer(get, "context-tokens", 8192), integer(get, "min-ram-gb", 8),
                Duration.ofSeconds(integer(get, "start-seconds", 120)));
    }

    /** Half the cores, 2 to 12 (12 is what LIMITS measured; in-server embedding takes a quarter of the cores beside it). */
    static int defaultThreads() {
        return Math.max(2, Math.min(12, Runtime.getRuntime().availableProcessors() / 2));
    }

    Path cacheModels() {
        return home.resolve("cache").resolve("models");
    }

    Path cacheRuntime() {
        return home.resolve("cache").resolve("runtime");
    }

    Path runDir() {
        return home.resolve("run");
    }

    /** This node's child's process id and command, under {@code run/}: the node id in its name, as {@link #keyFile()}. */
    Path pidFile() {
        return runDir().resolve(Child.fileName(nodeId, "pid"));
    }

    /** This node's child's key, under {@code run/}. */
    Path keyFile() {
        return runDir().resolve(Child.fileName(nodeId, "key"));
    }

    Path logFile() {
        return home.resolve("logs").resolve("llm-bundled.log");
    }

    private static String opt(Function<String, String> get, String key, String dflt) {
        String v = get.apply(PREFIX + key);
        return v == null || v.isBlank() ? dflt : v.strip();
    }

    private static int integer(Function<String, String> get, String key, int dflt) {
        String v = opt(get, key, String.valueOf(dflt));
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(PREFIX + key + " must be a whole number: " + v);
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new IllegalArgumentException(message);
        }
    }
}
