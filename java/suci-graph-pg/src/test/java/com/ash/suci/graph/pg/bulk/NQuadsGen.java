// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.bulk;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.SplittableRandom;

/** Writes a reproducible N-Quads file shaped like real data: many entities, few predicates, mixed literals, blank nodes, several graphs. */
final class NQuadsGen {

    private NQuadsGen() {
    }

    static void write(Path file, long quads, long seed, int graphs, int entities, int values) throws IOException {
        SplittableRandom r = new SplittableRandom(seed);
        try (BufferedWriter w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            StringBuilder sb = new StringBuilder(256);
            for (long i = 0; i < quads; i++) {
                sb.setLength(0);
                int e = r.nextInt(entities);
                if (r.nextInt(100) < 3) {
                    sb.append("_:b").append(e % 1000);
                } else {
                    sb.append("<http://example.org/e/").append(e).append('>');
                }
                sb.append(" <http://example.org/p/").append(r.nextInt(40)).append("> ");
                int k = r.nextInt(100);
                int v = r.nextInt(values);
                if (k < 50) {
                    sb.append("<http://example.org/e/").append(r.nextInt(entities)).append('>');
                } else if (k < 75) {
                    sb.append("\"café value ").append(v).append(v % 50 == 0 ? " with \\\"quotes\\\" and\\nnewline" : "").append('"');
                } else if (k < 85) {
                    sb.append('"').append(v).append("\"^^<http://www.w3.org/2001/XMLSchema#integer>");
                } else if (k < 93) {
                    sb.append("\"text ").append(v).append("\"@").append(v % 2 == 0 ? "en" : "DE");
                } else {
                    sb.append("_:b").append(v % 5000);
                }
                sb.append(" <urn:kg:bench/g").append(r.nextInt(graphs)).append("> .\n");
                w.append(sb);
            }
        }
    }
}
