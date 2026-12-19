// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.bulk;

import java.time.Duration;

/**
 * What a load did and where the time went. {@code quadsPerSecond} is end to end: statements read over the whole run, parse to ANALYZE.
 *
 * @param quadsRead      statements in the file
 * @param quadsAdded     statements new to the store (the rest were already there or repeated in the file)
 * @param termsAdded     dictionary rows added
 * @param graphs         named graphs the file touches
 * @param collisionsRemapped  terms that took a collision-sequence id (or an id they already had) instead of the computed one
 */
public record LoadReport(boolean rebuild, long quadsRead, long quadsAdded, long termsAdded, int graphs, int collisionsRemapped, boolean secondPass,
        Duration parse, Duration terms, Duration quads, Duration indexes, Duration analyze, Duration total) {

    public double quadsPerSecond() {
        return quadsRead / Math.max(0.001, total.toMillis() / 1000.0);
    }

    @Override
    public String toString() {
        return String.format("%s load: %,d quads read, %,d added, %,d terms added, %d graphs, %d collisions remapped%s%n"
                + "  parse+hash+COPY %.1fs, terms %.1fs, quads %.1fs, indexes %.1fs, analyze %.1fs; total %.1fs = %,.0f quads/s",
                rebuild ? "rebuild" : "incremental", quadsRead, quadsAdded, termsAdded, graphs, collisionsRemapped,
                secondPass ? " (quads read a second time)" : "", s(parse), s(terms), s(quads), s(indexes), s(analyze), s(total), quadsPerSecond());
    }

    private static double s(Duration d) {
        return d.toMillis() / 1000.0;
    }
}
