// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPInputStream;

/** The checked-in model folder and the fixtures the worker wrote (src/test/tools/make_embed_fixtures.py). */
final class Fixtures {

    static final String PIN = "ca456c06b3a9505ddfd9131408916dd79290368331e7d76bb621f1cba6bc8665";
    static final String MODEL = "multilingual-e5-small";

    private Fixtures() {
    }

    /** {@code models/} at the root of the checkout (the module is java/suci-embed). */
    static Path modelsDir() {
        Path here = Path.of("").toAbsolutePath();
        for (Path p = here; p != null; p = p.getParent()) {
            if (Files.isDirectory(p.resolve("models").resolve(MODEL))) {
                return p.resolve("models");
            }
        }
        throw new IllegalStateException("no models/" + MODEL + " above " + here);
    }

    static JsonNode parity() throws IOException {
        try (InputStream in = Fixtures.class.getResourceAsStream("e5-parity.json")) {
            return new ObjectMapper().readTree(in);
        }
    }

    static JsonNode ids() throws IOException {
        try (InputStream in = new GZIPInputStream(Fixtures.class.getResourceAsStream("e5-ids.json.gz"))) {
            return new ObjectMapper().readTree(in);
        }
    }

    static long[] longs(JsonNode a) {
        long[] r = new long[a.size()];
        for (int i = 0; i < r.length; i++) {
            r[i] = a.get(i).asLong();
        }
        return r;
    }
}
