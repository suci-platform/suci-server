// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.bench;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;

/**
 * The synthetic bank KG, generated from the seed alone, so the probes can name roots that exist without reading the database. Each graph
 * (an Edition's, or a Domain KG slice of an Edition: one per third Edition) draws its statements from a window of 1,000 entities at a random
 * place, so graphs overlap and neighbourhoods cross graphs. One statement in ten is an {@code rdf:type} statement.
 */
final class Gen {

    static final int WINDOW = 1_000, PREDICATES = 10;
    static final String RDF_TYPE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";

    final long seed, vertices;
    final int editions, slices, graphs;
    final long perGraph;
    private final int window;

    Gen(BenchConfig c) {
        this.seed = c.seed();
        this.vertices = c.vertices();
        this.editions = c.editions();
        this.slices = (editions + 2) / 3;
        this.graphs = editions + slices;
        this.perGraph = Math.max(1, c.quads() / graphs);
        this.window = (int) Math.min(WINDOW, Math.max(2, vertices / 2));
    }

    static String entity(long k) {
        return "urn:b:e" + k;
    }

    /** The card id of Edition {@code i}: what {@code md5('bench-card-' || i)::uuid} is in SQL. */
    static UUID card(int i) {
        try {
            String h = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(("bench-card-" + i).getBytes(StandardCharsets.UTF_8)));
            return UUID.fromString(h.substring(0, 8) + "-" + h.substring(8, 12) + "-" + h.substring(12, 16) + "-" + h.substring(16, 20) + "-" + h.substring(20));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Graph {@code g} as loaded: the first {@code editions} are the Editions' own graphs, the rest the slices of every third Edition. The bulk
     * loader writes DOMAIN graphs only, so every graph is loaded as reference data of the bench's {@code risk} KG under a plain name (it refuses
     * {@code urn:kg:<slug>/<card id>}: only the Dock writes an Edition's slices); the bench then makes each one an Edition's graph or slice.
     */
    String graphIri(int g) {
        return g < editions ? LOADED + g : LOADED + "s" + (g - editions);
    }

    /** The prefix of every graph as loaded. */
    static final String LOADED = "urn:kg:risk/bench-";

    private SplittableRandom rng(int g) {
        return new SplittableRandom(seed * 0x9E3779B97F4A7C15L + g * 0xBF58476D1CE4E5B9L + 17);
    }

    /** A subject the graph certainly states an edge from (its first). */
    String root(int g) {
        SplittableRandom r = rng(g);
        long c = r.nextLong(vertices - window + 1);
        return entity(c + r.nextInt(window));
    }

    /** Writes the graph's statements as N-Quads; returns how many. */
    long write(int g, BufferedWriter out) throws IOException {
        SplittableRandom r = rng(g);
        long c = r.nextLong(vertices - window + 1);
        String graph = "<" + graphIri(g) + ">";
        Set<Long> seen = new HashSet<>();
        long n = 0;
        for (long k = 0; k < perGraph; k++) {
            long s = c + r.nextInt(window);
            int kind = k == 0 ? 0 : r.nextInt(10);
            String line;
            long key;
            if (kind == 9) {
                int t = r.nextInt(20);
                key = -((s * 64 + 63) * 32 + t) - 1;
                line = "<" + entity(s) + "> <" + RDF_TYPE + "> <urn:b:T" + t + "> " + graph + " .\n";
            } else {
                long o = c + r.nextInt(window);
                int p = r.nextInt(PREDICATES);
                if (o == s) {
                    continue;
                }
                key = (s * 64 + p) * 4096 + (o - c);
                line = "<" + entity(s) + "> <urn:b:p" + p + "> <" + entity(o) + "> " + graph + " .\n";
            }
            if (seen.add(key)) {
                out.write(line);
                n++;
            }
        }
        return n;
    }

    /** All graphs into one N-Quads file; returns the statements written. */
    long writeAll(Path file) throws IOException {
        long n = 0;
        try (BufferedWriter w = new BufferedWriter(Files.newBufferedWriter(file, StandardCharsets.US_ASCII), 1 << 20)) {
            for (int g = 0; g < graphs; g++) {
                n += write(g, w);
            }
        }
        return n;
    }
}
