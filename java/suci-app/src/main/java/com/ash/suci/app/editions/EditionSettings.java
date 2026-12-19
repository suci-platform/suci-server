// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.editions;

import java.nio.file.Path;
import org.springframework.core.env.Environment;

/**
 * Where keys and hand-over files live, and how large an Edition may be ({@code suci.keys.*}, {@code suci.editions.*}).
 *
 * @param keysDir     development key files: LOCAL master keys ({@code <ref>.key}) and this node's signing key ({@code signing-<node>.key})
 * @param seedRing    outside production, create a LOCAL key ring over the whole installation on first start when there is none
 * @param maxBytes    the largest Edition accepted (bytes)
 * @param workDir     local folder for files handed to the lake
 */
public record EditionSettings(Path keysDir, boolean seedRing, long maxBytes, Path workDir) {

    public static final long DEFAULT_MAX_BYTES = 16L * 1024 * 1024;

    public static EditionSettings from(Environment env) {
        Path home = Path.of(env.getProperty("suci.home", ".")).toAbsolutePath().normalize();
        String keys = env.getProperty("suci.keys.dir", "");
        String work = env.getProperty("suci.editions.work-dir", "");
        long max = Long.parseLong(env.getProperty("suci.editions.max-bytes", String.valueOf(DEFAULT_MAX_BYTES)).strip());
        if (max < 1 || max > 1L << 30) {
            throw new IllegalStateException("suci.editions.max-bytes must be between 1 and 1073741824: " + max);
        }
        return new EditionSettings(keys.isBlank() ? home.resolve("keys") : Path.of(keys).toAbsolutePath(),
                Boolean.parseBoolean(env.getProperty("suci.keys.seed-ring", "true").strip()), max,
                work.isBlank() ? home.resolve("work") : Path.of(work).toAbsolutePath());
    }
}
