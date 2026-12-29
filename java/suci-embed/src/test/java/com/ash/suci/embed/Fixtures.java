// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Assumptions;

/** The model folders and the fixtures the worker wrote (src/test/tools/make_embed_fixtures.py). */
final class Fixtures {

    static final String PIN = "ca456c06b3a9505ddfd9131408916dd79290368331e7d76bb621f1cba6bc8665";
    static final String MODEL = "multilingual-e5-small";

    private Fixtures() {
    }

    /** {@code models/} of this checkout: the pins (pieces.json, card, licence), not the pieces. */
    static Path pinsDir() {
        Path here = Path.of("").toAbsolutePath();
        for (Path p = here; p != null; p = p.getParent()) {
            if (Files.isRegularFile(p.resolve("models").resolve(MODEL).resolve(ModelPieces.MANIFEST))) {
                return p.resolve("models");
            }
        }
        throw new IllegalStateException("no models/" + MODEL + " above " + here);
    }

    /**
     * The models folder with the real files: {@code SUCI_TEST_MODELS_DIR}, else {@code suci-models} beside the checkout. When the model is not there the
     * test is skipped, or fails with {@code SUCI_TEST_REQUIRE_MODELS=1}.
     */
    static Path modelsDir() {
        String set = System.getenv("SUCI_TEST_MODELS_DIR");
        Path dir = set != null && !set.isBlank() ? Path.of(set.strip()).toAbsolutePath() : pinsDir().getParent().resolveSibling("suci-models");
        if (!Files.isDirectory(dir.resolve(MODEL))) {
            String why = "no " + MODEL + " in " + dir + " (set SUCI_TEST_MODELS_DIR)";
            if ("1".equals(System.getenv("SUCI_TEST_REQUIRE_MODELS"))) {
                throw new AssertionError(why);
            }
            Assumptions.abort(why);
        }
        return dir;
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
