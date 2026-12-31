// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.stacks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgStacks;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * The browse pages over visible children only (leakage v11 ruling 6, probe w1p): hidden children are skipped as the page fills, never end
 * it, and {@code more} says whether a further visible child exists, so a page of one says nothing of a hole after it.
 */
class StacksBrowsePagingTest {

    static final String PARENT = "ou=MR,ou=Markets,o=Bank";

    static PgStacks.Node node(String rdn) {
        return new PgStacks.Node(null, CallNumber.parse(rdn + "," + PARENT), NodeType.VOLUME, rdn.substring(3), Instant.EPOCH, 0, 0, null, null);
    }

    /** The children in order, read in batches as the database would; counts the batches read. */
    static final class Children implements StacksController.Batches {
        final List<PgStacks.Node> all;
        final List<Integer> reads = new ArrayList<>();

        Children(String... rdns) {
            all = java.util.Arrays.stream(rdns).map(StacksBrowsePagingTest::node).toList();
        }

        @Override
        public List<PgStacks.Node> read(int limit, int offset) {
            reads.add(offset);
            return all.subList(Math.min(offset, all.size()), Math.min(offset + limit, all.size()));
        }
    }

    static Set<CallNumber> hiding(List<PgStacks.Node> batch, String... hidden) {
        Set<String> h = Set.of(hidden);
        return batch.stream().filter(x -> !h.contains(x.name())).map(PgStacks.Node::callNumber).collect(Collectors.toSet());
    }

    static List<String> names(StacksController.Page p) {
        return p.shown().stream().map(PgStacks.Node::name).toList();
    }

    @Test
    void aPageOfOneBeforeAHoleSaysThereIsNoMore() {
        // Open, then walled Limits: a page of one shows Open and no more, exactly as if Limits were never made
        Children walled = new Children("cn=Open", "cn=Limits");
        StacksController.Page p = StacksController.visibleChildren(walled, 1, b -> hiding(b, "Limits"));
        Children missing = new Children("cn=Open");
        StacksController.Page q = StacksController.visibleChildren(missing, 1, b -> hiding(b));
        assertEquals(List.of("Open"), names(p));
        assertFalse(p.more(), "the hole is not a further child");
        assertEquals(names(q), names(p));
        assertEquals(q.more(), p.more());
    }

    @Test
    void hiddenChildrenAreSkippedAcrossBatchesUntilThePageIsFull() {
        Children c = new Children("cn=A", "cn=H1", "cn=H2", "cn=H3", "cn=H4", "cn=B", "cn=H5", "cn=C");
        StacksController.Page p = StacksController.visibleChildren(c, 2, b -> hiding(b, "H1", "H2", "H3", "H4", "H5"));
        assertEquals(List.of("A", "B"), names(p), "filled to n from later batches");
        assertTrue(p.more(), "C is a further visible child");
        assertEquals(List.of(0, 3, 6), c.reads, "batches of n + 1, each after the last");
    }

    @Test
    void theLastPageEndsWithoutMore() {
        Children c = new Children("cn=A", "cn=B", "cn=H1");
        StacksController.Page p = StacksController.visibleChildren(c, 2, b -> hiding(b, "H1"));
        assertEquals(List.of("A", "B"), names(p));
        assertFalse(p.more());
        StacksController.Page none = StacksController.visibleChildren(new Children("cn=H1", "cn=H2"), 5, b -> hiding(b, "H1", "H2"));
        assertEquals(List.of(), names(none));
        assertFalse(none.more());
    }
}
