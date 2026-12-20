// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.bench;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.Test;

/**
 * The manual way into {@code suci-eval bench} through Maven (the build has no exec plugin configured, and the name does not match
 * surefire's patterns, so a normal build never runs it): {@code -Dtest=BenchRun -Dsuci.bench.args="--vertices 1000000 --out r.json"}.
 * {@code bin/bench.sh} wraps this under {@code heavy.sh} and {@code nice}.
 */
class BenchRun {

    @Test
    void run() throws Exception {
        String args = System.getProperty("suci.bench.args");
        assumeTrue(args != null, "not asked for: pass -Dsuci.bench.args");
        Bench.main(args.isBlank() ? new String[0] : args.trim().split("\\s+"));
    }
}
