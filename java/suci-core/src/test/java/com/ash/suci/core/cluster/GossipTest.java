// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.cluster.Gossip.Entry;
import com.ash.suci.core.cluster.Gossip.Status;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** SWIM gossip under faults, on a simulated network: message loss, crashes, partitions, joins and leaves. Deterministic (seeded). */
class GossipTest {

    /** A network of members where links can drop messages, be cut, or lead to a crashed member. */
    static final class Net implements Gossip.Transport {
        final Map<String, Gossip> nodes = new LinkedHashMap<>();
        final Set<String> crashed = new HashSet<>();
        final Set<String> cut = new HashSet<>();
        final Random rng;
        double loss;
        long tick;

        Net(long seed, double loss) {
            this.rng = new Random(seed);
            this.loss = loss;
        }

        Gossip add(String id, String zone, double weight) {
            Gossip g = new Gossip(id, "http://" + id + ":8080", zone, weight, this, new Random(rng.nextLong()), Gossip.Settings.DEFAULT);
            if (!nodes.isEmpty()) {                                    // seeded from the database: one existing member is enough
                Gossip first = nodes.values().iterator().next();
                g.seed(first.receive(List.of(g.entry(id).orElseThrow())));
            }
            nodes.put(id, g);
            return g;
        }

        boolean link(String a, String b) {
            return !crashed.contains(a) && !crashed.contains(b) && !cut.contains(a + ">" + b) && !cut.contains(b + ">" + a) && rng.nextDouble() >= loss;
        }

        void partition(Collection<String> side) {
            for (String a : side) {
                for (String b : nodes.keySet()) {
                    if (!side.contains(b)) {
                        cut.add(a + ">" + b);
                    }
                }
            }
        }

        @Override
        public Optional<Collection<Entry>> ping(String from, String to, Collection<Entry> view) {
            return link(from, to) && link(to, from) ? Optional.of(nodes.get(to).receive(view)) : Optional.empty();
        }

        @Override
        public Optional<Collection<Entry>> pingVia(String from, String via, String to, Collection<Entry> view) {
            if (!link(from, via) || !link(via, to) || !link(to, via) || !link(via, from)) {
                return Optional.empty();
            }
            return Optional.of(nodes.get(to).receive(view));
        }

        void run(int ticks) {
            for (int i = 0; i < ticks; i++) {
                tick++;
                for (Map.Entry<String, Gossip> e : nodes.entrySet()) {
                    if (!crashed.contains(e.getKey())) {
                        e.getValue().tick(tick);
                    }
                }
            }
        }

        /** How every running member sees {@code id}. */
        Set<Status> seenAs(String id) {
            Set<Status> out = new HashSet<>();
            nodes.forEach((n, g) -> {
                if (!crashed.contains(n) && !n.equals(id)) {
                    out.add(g.entry(id).map(Entry::status).orElse(null));
                }
            });
            return out;
        }
    }

    static Net cluster(int n, double loss) {
        Net net = new Net(42, loss);
        for (int i = 0; i < n; i++) {
            net.add("s" + i, i % 2 == 0 ? "zone-a" : "zone-b", 1);
        }
        return net;
    }

    @Test
    void membersLearnEachOtherThroughOneSeed() {
        Net net = cluster(10, 0);
        net.run(15);
        for (Gossip g : net.nodes.values()) {
            assertEquals(10, g.map().members().size());
        }
    }

    @Test
    void aCrashedMemberIsDeclaredDeadByEveryoneDespiteMessageLoss() {
        Net net = cluster(10, 0.05);
        net.run(15);
        net.crashed.add("s3");
        net.run(40);
        assertEquals(Set.of(Status.DEAD), net.seenAs("s3"));
        for (int i = 0; i < 10; i++) {
            if (i != 3) {
                assertEquals(Set.of(Status.ALIVE), net.seenAs("s" + i), "no healthy member is condemned: s" + i);
            }
        }
    }

    @Test
    void aBriefPartitionIsRefutedAndTheMemberStaysAlive() {
        Net net = cluster(8, 0);
        net.run(15);
        net.partition(List.of("s5"));
        net.run(2);                                   // shorter than the suspicion timeout
        net.cut.clear();
        net.run(25);
        assertEquals(Set.of(Status.ALIVE), net.seenAs("s5"));
    }

    @Test
    void aRestartedMemberComesBackAliveWithAHigherIncarnation() {
        Net net = cluster(6, 0);
        net.run(15);
        net.crashed.add("s2");
        net.run(40);
        assertEquals(Set.of(Status.DEAD), net.seenAs("s2"));
        net.crashed.remove("s2");
        net.nodes.remove("s2");
        net.add("s2", "zone-a", 1);                   // a fresh process with the same id, seeded again
        net.run(30);
        assertEquals(Set.of(Status.ALIVE), net.seenAs("s2"));
    }

    @Test
    void aLeaverIsNeverSuspectedAndItsWorkMovesAtOnce() {
        Net net = cluster(6, 0);
        net.run(15);
        net.nodes.get("s4").leave();
        net.run(10);
        net.crashed.add("s4");
        net.run(30);
        assertEquals(Set.of(Status.LEFT), net.seenAs("s4"));
        assertTrue(net.nodes.get("s0").owners().stream().noneMatch(n -> n.id().equals("s4")));
    }

    @Test
    void everyPartitionHasExactlyOneOwnerAndNewMembersTakeTheirShare() {
        Net net = cluster(5, 0);
        net.run(15);
        assertOneOwnerEach(net, 256);
        net.add("s5", "zone-b", 1);
        net.run(20);
        assertOneOwnerEach(net, 256);
        long mine = java.util.stream.IntStream.range(0, 256).filter(p -> net.nodes.get("s5").owns(p)).count();
        assertTrue(mine > 20 && mine < 70, "the new member takes about 1/6: " + mine);
    }

    @Test
    void theClusterMapLetsClientsSpreadLoadAndAvoidDrainingMembers() {
        Net net = cluster(4, 0);
        net.nodes.get("s0").report(0.95, false);
        net.nodes.get("s1").report(0.10, true);
        net.run(20);
        ClusterMap map = net.nodes.get("s2").map();
        assertTrue(map.usable().stream().noneMatch(e -> e.nodeId().equals("s1")), "draining: no new requests");
        Random rng = new Random(1);
        Map<String, Integer> hits = new LinkedHashMap<>();
        for (int i = 0; i < 3000; i++) {
            hits.merge(map.choose(rng, null).nodeId(), 1, Integer::sum);
        }
        assertTrue(hits.getOrDefault("s0", 0) < hits.get("s2") / 2, "the hot member gets less: " + hits);
    }

    static void assertOneOwnerEach(Net net, int partitions) {
        for (int p = 0; p < partitions; p++) {
            int owners = 0;
            for (Gossip g : net.nodes.values()) {
                owners += g.owns(p) ? 1 : 0;
            }
            assertEquals(1, owners, "partition " + p);
        }
    }
}
