// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.holds.MatterScope;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Leakage v11 §10, beside the verdict (records B4): a matter is opened and a shred of an Edition it covers is started together, 50 times, each
 * on a fresh Volume. Whatever the order the database gives them:
 * <ul>
 * <li>never a shredded Edition under an open matter that began before the shred: when the key is DESTROYED and the matter opened, the matter's
 * own {@code matter.open} line says {@code already-destroyed} with a count of 1 (it came second);</li>
 * <li>when the matter came first, the shred is refused with the one sentence and the key stays ACTIVE;</li>
 * <li>a matter that could not take the hold lock in time is refused with one sentence and nothing else changes (the shred went first).</li>
 * </ul>
 */
class HoldRaceTest {

    static final int RUNS = 50;
    static LifecycleWorld w;

    @BeforeAll
    static void build() throws SQLException {
        w = LifecycleWorld.create();
    }

    @AfterAll
    static void drop() throws SQLException {
        if (w != null) {
            w.close();
        }
    }

    @Test
    void aMatterAndAShredStartedTogetherNeverLeaveAShreddedEditionUnderAnEarlierMatter() throws Exception {
        List<String> wrong = new ArrayList<>();
        int matterFirst = 0, shredFirst = 0, matterRefused = 0;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < RUNS; i++) {
                int n = i;
                CallNumber volume = w.volume("Race " + i);
                UUID card = w.edition(volume, 1, 3);
                String key = w.keyOf(card);
                UUID shredChange = w.approvedShred(key);
                CountDownLatch go = new CountDownLatch(1);
                Future<Object> shred = pool.submit(() -> {
                    go.await();
                    try {
                        w.keys.destroy(key, "kim", shredChange);
                        return "destroyed";
                    } catch (RuntimeException e) {          // KeyException with the one sentence, or what else went wrong (reported)
                        return e;
                    }
                });
                Future<Object> matter = pool.submit(() -> {
                    go.await();
                    try {
                        return w.matters.open("M-RACE-" + n, "Race " + n + " v Bank", List.of(new MatterScope.Volume(volume)), List.of(), "cora");
                    } catch (RuntimeException e) {          // a refusal (the hold lock not taken in time), or what else went wrong
                        return e;
                    }
                });
                go.countDown();
                Object s = shred.get(60, TimeUnit.SECONDS), m = matter.get(60, TimeUnit.SECONDS);
                String state = w.keys.state(key).orElseThrow();
                if (m instanceof UUID opened) {
                    List<String> said = w.strings("SELECT coalesce(detail ->> 'kind', '-') || '|' || coalesce(detail ->> 'destroyed', '-') FROM audit_log WHERE action = '"
                            + RecordsVocabulary.AUDIT_MATTER_OPEN + "' AND target = '" + opened + "' AND outcome = 'ALLOWED'");
                    if ("DESTROYED".equals(state)) {
                        shredFirst++;
                        if (!said.equals(List.of("already-destroyed|1"))) {
                            wrong.add("run " + i + ": the key was destroyed under a matter whose open line says " + said + " (it believed it came first)");
                        }
                    } else {
                        matterFirst++;
                        if (!(s instanceof KeyException k) || !PgEditionKeys.LEGAL_HOLD.equals(k.getMessage())) {
                            wrong.add("run " + i + ": the matter came first but the shred answered " + s);
                        }
                        if (!said.equals(List.of("-|-"))) {
                            wrong.add("run " + i + ": the matter came first but its open line says " + said);
                        }
                    }
                    w.changes.approve(w.matters.proposeRelease(opened, "Opened only for the race.", "cora"), "cole", null, null);
                } else {
                    matterRefused++;
                    if (!"DESTROYED".equals(state)) {
                        wrong.add("run " + i + ": the matter was refused (" + m + ") and the shred did not happen either (" + s + ")");
                    }
                    if (m instanceof RecordsException e && e.getMessage().contains("\n")) {
                        wrong.add("run " + i + ": the matter's refusal is not one sentence: " + e.getMessage());
                    }
                }
                if ("DESTROYED".equals(state) && !"destroyed".equals(s)) {
                    wrong.add("run " + i + ": the key is DESTROYED but the shred answered " + s);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        System.out.println("HoldRaceTest: matter first " + matterFirst + ", shred first " + shredFirst + ", matter refused " + matterRefused);
        assertEquals(List.of(), wrong);
        assertTrue(matterFirst + shredFirst + matterRefused == RUNS);
    }
}
