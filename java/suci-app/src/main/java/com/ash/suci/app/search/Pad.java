// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * A search lane's database work ends on a fixed step of {@link #STEP_MILLIS} from its start (S11 search speed §7, the contract's padding): a
 * route whose time could follow hidden rows a little then shows only the step, not the difference. A difference larger than a step still shows,
 * and the leakage suite measures what is left.
 */
final class Pad {

    static final int STEP_MILLIS = 25;
    private static final long STEP = TimeUnit.MILLISECONDS.toNanos(STEP_MILLIS);

    private Pad() {
    }

    /** Waits until the next whole step after {@code from} ({@code nanoTime}). */
    static void to(long from) {
        long spent = System.nanoTime() - from;
        long until = from + (spent / STEP + 1) * STEP;
        for (long left; (left = until - System.nanoTime()) > 0;) {
            LockSupport.parkNanos(left);
        }
    }
}
