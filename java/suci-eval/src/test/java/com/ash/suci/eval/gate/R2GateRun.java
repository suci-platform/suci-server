// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.gate;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The way into {@link R2Gate} through Maven, as {@code BenchRun} is for the bench (the build has no exec plugin, and the name does not match
 * surefire's patterns, so a normal build never runs it): {@code -Dtest=R2GateRun -Dsuci.r2.gate.args-file=FILE}, one argument a line, so paths
 * with spaces pass on Linux and Windows alike. The gate's exit status is written to {@code <file>.exit}; the script reads it.
 */
class R2GateRun {

    @org.junit.jupiter.api.Test
    void run() throws Exception {
        String file = System.getProperty("suci.r2.gate.args-file");
        assumeTrue(file != null && !file.isBlank(), "not asked for: pass -Dsuci.r2.gate.args-file");
        String[] args = Files.readAllLines(Path.of(file), StandardCharsets.UTF_8).stream().filter(l -> !l.isEmpty()).toArray(String[]::new);
        int code = new R2Gate(System.out, System.err).run(args);
        Files.writeString(Path.of(file + ".exit"), code + "\n", StandardCharsets.UTF_8);
    }
}
