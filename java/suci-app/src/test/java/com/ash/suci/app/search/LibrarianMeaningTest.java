// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.embed.Embedder;
import com.ash.suci.persistence.PgVectors;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * S15 ruling 2: the Librarian's search runs with {@code meaning=false} when the embedder in use leaves the host. {@link QueryVectors#leavesHost}
 * decides it without sending anything; {@code LibrarySearch} turns meaning off for {@code via=librarian} only when it says so. Also review L5:
 * the meaning lane takes its cast's size from the model, and a query vector of another size finds nothing instead of failing on every row.
 */
class LibrarianMeaningTest {

    static final PgVectors.Model FILE = new PgVectors.Model("multilingual-e5-small", "a".repeat(64), 384);
    static final PgVectors.Model HOSTED = new PgVectors.Model("gw-1024", "b".repeat(64), 1024, PgVectors.Model.HOSTED, "{}");

    /** An embedder that says where it sends and counts every embed call (none is expected here). */
    static Embedder at(String path, String residency, boolean leaves, AtomicInteger sent) {
        return new Embedder() {
            @Override
            public Answer embed(List<Text> texts, Kind kind, Pin pin) {
                sent.incrementAndGet();
                throw new Unavailable("not in this test");
            }

            @Override
            public Info info() {
                return new Info(path, residency, 1, leaves);
            }

            @Override
            public boolean usable() {
                return true;
            }

            @Override
            public void close() {
            }
        };
    }

    static QueryVectors vectors(Embedder e) {
        return new QueryVectors(new EmbedderRegistry() {
            @Override
            public Embedder forModel(PgVectors.Model model) {
                if (e == null) {
                    throw new Embedder.Unavailable("No hosted endpoint is named on this node.");
                }
                return e;
            }

            @Override
            public void close() {
            }
        });
    }

    @Test
    void aHostedEndpointOffThisHostTurnsTheLibrariansMeaningOff() {
        AtomicInteger sent = new AtomicInteger();
        assertTrue(vectors(at("hosted", "bank-cloud", true, sent)).leavesHost(HOSTED));
        assertTrue(vectors(at("hosted", "external", true, sent)).leavesHost(HOSTED));
        assertEquals(0, sent.get(), "deciding sends nothing");
    }

    @Test
    void aHostedEndpointDeclaredBeyondLocalLeavesEvenOnLoopback() {
        assertTrue(vectors(at("hosted", "bank-cloud", false, new AtomicInteger())).leavesHost(HOSTED), "a loopback gateway that forwards to a cloud");
        assertFalse(vectors(at("hosted", "local", false, new AtomicInteger())).leavesHost(HOSTED), "a local model server on this host");
    }

    @Test
    void aHostedModelThisNodeCannotReachCountsAsLeavingFailingClosed() {
        assertTrue(vectors(null).leavesHost(HOSTED));
    }

    @Test
    void aFileModelInThisServerStaysButAWorkerOnAnotherHostLeaves() {
        assertFalse(vectors(at("in-server", "local", false, new AtomicInteger())).leavesHost(FILE));
        assertFalse(vectors(at("worker", "local", false, new AtomicInteger())).leavesHost(FILE), "a worker on this host");
        assertTrue(vectors(at("worker", "local", true, new AtomicInteger())).leavesHost(FILE), "the contract's literal rule (review B4)");
        assertTrue(vectors(null).leavesHost(FILE), "no embedder: fail closed");
        assertFalse(vectors(null).leavesHost(null));
    }

    @Test
    void theAuditLearnsThePathAndResidencyWithoutASend() {
        AtomicInteger sent = new AtomicInteger();
        var info = vectors(at("hosted", "bank-cloud", true, sent)).info(HOSTED).orElseThrow();
        assertEquals("hosted", info.path());
        assertEquals("bank-cloud", info.residency());
        assertTrue(vectors(null).info(HOSTED).isEmpty());
        assertEquals(0, sent.get());
    }

    @Test
    void aQueryVectorOfAnotherSizeThanTheModelFindsNothingAndTouchesNoDatabase() throws Exception {
        // the connection and scope are never reached: the size is checked first (review L5)
        assertEquals(List.of(), MeaningLane.nearest(null, null, "[0.6, 0.0, 0.8]", FILE, MeaningLane.EF_SEARCH));
    }
}
