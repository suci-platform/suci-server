// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.bulk;

import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Which terms the workers have already sent, shared by all of them, so the staging table receives each term about once instead of once
 * per use. A fixed-size open-addressing table of (computed id, second half of the hash); lock-free. It is an optimisation and never
 * the authority: a term it cannot place (table full, a different term with the same id, a race) is simply sent again, and the
 * database makes the staged terms distinct and finds every collision.
 */
final class TermSeen {

    private static final int PROBES = 24;

    private final AtomicLongArray ids;
    private final AtomicLongArray checks;
    private final int mask;

    TermSeen(int slotsPowerOfTwo) {
        ids = new AtomicLongArray(slotsPowerOfTwo);
        checks = new AtomicLongArray(slotsPowerOfTwo);
        mask = slotsPowerOfTwo - 1;
    }

    /** Slots for a file of this size: about one per 64 bytes, between 64K and 16M (256 MB at most). */
    static TermSeen forFile(long fileBytes) {
        int slots = 1 << 16;
        while (slots < (1 << 24) && slots < fileBytes / 64) {
            slots <<= 1;
        }
        return new TermSeen(slots);
    }

    /** True when the term must be sent: not seen before, or not decidable here. */
    boolean firstTime(long id, long check) {
        long key = id << 1 | 1;                       // never zero, which marks an empty slot
        int slot = (int) ((id ^ id >>> 29) * 0x9E3779B97F4A7C15L >>> 40) & mask;
        for (int i = 0; i < PROBES; i++, slot = slot + 1 & mask) {
            long k = ids.get(slot);
            if (k == 0 && ids.compareAndSet(slot, 0, key)) {
                checks.set(slot, check);
                return true;
            }
            if (ids.get(slot) == key) {
                return checks.get(slot) != check;     // 0 while its owner is still writing: send again, harmless
            }
        }
        return true;
    }
}
