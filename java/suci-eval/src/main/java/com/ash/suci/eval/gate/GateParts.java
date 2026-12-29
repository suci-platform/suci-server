// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.gate;

import com.ash.suci.llm.Hashes;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The parts of the R2 gate that run where the server runs (suci-app's {@code R2Gate*} tests: the feed at 1M positions, Tier 1 and Tier 2
 * determinism, the model cards on a fresh database): each writes one JSON part here, stamped with the schema it built its fresh database from,
 * and {@link R2Gate} reads them. A part is written to a temporary name and moved into place, so a half-written part is never read.
 */
public final class GateParts {

    /** Where parts go: {@code suci.r2.gate.dir}, else {@code SUCI_R2_GATE_DIR}, else {@code target/r2-gate} under the working folder. */
    public static Path dir() {
        String prop = System.getProperty("suci.r2.gate.dir");
        String env = System.getenv("SUCI_R2_GATE_DIR");
        return Path.of(prop != null && !prop.isBlank() ? prop : env != null && !env.isBlank() ? env : "target/r2-gate");
    }

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private GateParts() {
    }

    /** The SHA-256 of the schema file this build builds databases from: the gate checks it against {@code db/suci-schema.sql}. */
    public static String schemaSha256() {
        return Hashes.sha256(SchemaFile.text());
    }

    /** Writes {@code <dir>/<name>.json}. */
    public static synchronized Path write(Path dir, String name, Map<String, Object> body) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("part", name);
        out.put("at", Instant.now().toString());
        out.put("schemaVersion", SchemaFile.VERSION);
        out.put("schemaSha256", schemaSha256());
        out.putAll(body);
        try {
            Files.createDirectories(dir);
            Path tmp = dir.resolve(name + ".json.tmp"), file = dir.resolve(name + ".json");
            Files.writeString(tmp, JSON.writeValueAsString(out), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
