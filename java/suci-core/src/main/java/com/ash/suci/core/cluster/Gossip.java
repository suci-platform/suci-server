// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.cluster;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

/**
 * Peer-to-peer membership in the SWIM style (ADR-022), transport-agnostic and driven by {@link #tick(long)} so it can be tested under any
 * fault. Each protocol period a member pings one peer (round-robin over a shuffled list) and piggybacks its view; with no answer it asks
 * {@code indirectProbes} other peers to ping on its behalf (so one bad link does not condemn a healthy node); with still no answer it
 * marks the peer SUSPECT, and DEAD after {@code suspicionTicks}. A member that hears itself suspected refutes it by raising its
 * incarnation. A member that leaves says so (LEFT) and is never suspected.
 *
 * <p>Gossip is advisory: it detects failures and spreads load in seconds. Decisions that must be unique (leases, sealing, Editions) are
 * still taken in the database with fencing tokens, so a network partition can never produce two writers.
 */
public final class Gossip {

    /** A member's state. Same incarnation: LEFT beats DEAD beats SUSPECT beats ALIVE; higher incarnation beats all. */
    public enum Status { ALIVE, SUSPECT, DEAD, LEFT }

    /** One member as gossiped. {@code weight}: capacity for balancing; {@code load}: 0..1. */
    public record Entry(String nodeId, String address, String zone, long incarnation, Status status, double weight, double load, boolean draining) {

        Entry with(Status s) {
            return new Entry(nodeId, address, zone, incarnation, s, weight, load, draining);
        }

        boolean beats(Entry o) {
            return incarnation != o.incarnation ? incarnation > o.incarnation : status.ordinal() > o.status.ordinal();
        }
    }

    /** How messages travel. Empty: no answer within the timeout (lost, crashed, partitioned). */
    public interface Transport {
        /** Sends my view to {@code to}; returns its view (the ack). */
        Optional<Collection<Entry>> ping(String from, String to, Collection<Entry> view);

        /** Asks {@code via} to ping {@code to} for me; returns {@code to}'s view if it answered {@code via}. */
        Optional<Collection<Entry>> pingVia(String from, String via, String to, Collection<Entry> view);
    }

    /** Protocol settings, in ticks (one tick is one protocol period, e.g. 500 ms). */
    public record Settings(int indirectProbes, int suspicionTicks) {
        public static final Settings DEFAULT = new Settings(3, 6);
    }

    private final String self;
    private final Transport transport;
    private final Random rng;
    private final Settings settings;
    private final Map<String, Entry> view = new HashMap<>();
    private final Map<String, Long> suspectedAt = new HashMap<>();
    private final List<String> probeOrder = new ArrayList<>();
    private long epoch;
    private long now;

    public Gossip(String nodeId, String address, String zone, double weight, Transport transport, Random rng, Settings settings) {
        this.self = nodeId;
        this.transport = transport;
        this.rng = rng;
        this.settings = settings;
        view.put(nodeId, new Entry(nodeId, address, zone, 1, Status.ALIVE, weight, 0, false));
        epoch = 1;
    }

    /** Learns of peers (on start: the live members in the database). */
    public synchronized void seed(Collection<Entry> peers) {
        merge(peers);
    }

    /** Handles a ping (or a ping relayed for someone): merges the sender's view and returns ours as the ack. */
    public synchronized Collection<Entry> receive(Collection<Entry> theirs) {
        merge(theirs);
        return List.copyOf(view.values());
    }

    /** One protocol period. */
    public synchronized void tick(long nowTick) {
        now = nowTick;
        for (Map.Entry<String, Long> s : List.copyOf(suspectedAt.entrySet())) {          // suspicion expires into DEAD
            Entry e = view.get(s.getKey());
            if (e.status() == Status.SUSPECT && now - s.getValue() >= settings.suspicionTicks()) {
                put(e.with(Status.DEAD));
            }
        }
        String target = nextTarget();
        if (target == null) {
            return;
        }
        Collection<Entry> mine = List.copyOf(view.values());
        Optional<Collection<Entry>> ack = transport.ping(self, target, mine);
        if (ack.isEmpty()) {
            List<String> helpers = new ArrayList<>(reachable());
            helpers.remove(target);
            Collections.shuffle(helpers, rng);
            for (String via : helpers.subList(0, Math.min(settings.indirectProbes(), helpers.size()))) {
                ack = transport.pingVia(self, via, target, mine);
                if (ack.isPresent()) {
                    break;
                }
            }
        }
        if (ack.isPresent()) {
            merge(ack.get());
        } else {
            Entry e = view.get(target);
            if (e.status() == Status.ALIVE) {
                put(e.with(Status.SUSPECT));
            }
        }
    }

    /** Leaves cleanly: peers learn LEFT on the next exchanges and move this member's partitions at once. */
    public synchronized void leave() {
        Entry me = view.get(self);
        put(new Entry(self, me.address(), me.zone(), me.incarnation() + 1, Status.LEFT, me.weight(), me.load(), true));
    }

    /** Publishes this member's load (0..1) and drain flag; spread with the next pings. */
    public synchronized void report(double load, boolean draining) {
        Entry me = view.get(self);
        put(new Entry(self, me.address(), me.zone(), me.incarnation() + 1, me.status(), me.weight(), load, draining));
    }

    /** This member's view of one peer. */
    public synchronized Optional<Entry> entry(String nodeId) {
        return Optional.ofNullable(view.get(nodeId));
    }

    /** The members that own work: ALIVE or SUSPECT (a suspect keeps its work until declared dead, so a slow link does not cause churn). */
    public synchronized List<Rendezvous.Node> owners() {
        return view.values().stream().filter(e -> (e.status() == Status.ALIVE || e.status() == Status.SUSPECT) && !e.draining())
                .map(e -> new Rendezvous.Node(e.nodeId(), e.weight())).sorted((a, b) -> a.id().compareTo(b.id())).toList();
    }

    /** True when this member owns the partition under the current view. */
    public boolean owns(int partition) {
        return self.equals(Rendezvous.owner("partition-" + partition, owners()));
    }

    /** The map clients use to find and fail over between members. */
    public synchronized ClusterMap map() {
        return new ClusterMap(epoch, view.values().stream().filter(e -> e.status() == Status.ALIVE || e.status() == Status.SUSPECT)
                .map(e -> new ClusterMap.Entry(e.nodeId(), e.address(), e.zone(), e.load(), e.status() == Status.SUSPECT, e.draining())).toList());
    }

    // ------------------------------------------------------------------------------------------------------------------------------------

    private void merge(Collection<Entry> theirs) {
        for (Entry t : theirs) {
            if (t.nodeId().equals(self)) {
                Entry me = view.get(self);
                if ((t.status() == Status.SUSPECT || t.status() == Status.DEAD) && t.incarnation() >= me.incarnation() && me.status() != Status.LEFT) {
                    put(new Entry(self, me.address(), me.zone(), t.incarnation() + 1, Status.ALIVE, me.weight(), me.load(), me.draining()));   // refute
                }
                continue;
            }
            Entry mine = view.get(t.nodeId());
            if (mine == null || t.beats(mine)) {
                put(t);
            }
        }
    }

    private void put(Entry e) {
        Entry old = view.put(e.nodeId(), e);
        if (e.status() == Status.SUSPECT) {
            suspectedAt.putIfAbsent(e.nodeId(), now);
        } else {
            suspectedAt.remove(e.nodeId());
        }
        if (old == null || old.status() != e.status() || old.draining() != e.draining()) {
            epoch++;
        }
    }

    private List<String> reachable() {
        return view.values().stream().filter(e -> !e.nodeId().equals(self) && (e.status() == Status.ALIVE || e.status() == Status.SUSPECT))
                .map(Entry::nodeId).sorted().toList();
    }

    private String nextTarget() {
        if (probeOrder.isEmpty()) {
            probeOrder.addAll(reachable());
            Collections.shuffle(probeOrder, rng);
        }
        while (!probeOrder.isEmpty()) {
            String t = probeOrder.removeFirst();
            Entry e = view.get(t);
            if (e != null && (e.status() == Status.ALIVE || e.status() == Status.SUSPECT)) {
                return t;
            }
        }
        return null;
    }
}
