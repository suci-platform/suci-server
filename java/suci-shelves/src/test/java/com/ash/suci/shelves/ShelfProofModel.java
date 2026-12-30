// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import com.ash.suci.core.CallNumber;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * The reference model of dynamic Shelf membership for {@link ShelfProofTest}, in plain Java and with no SQL: which Volumes a reader sees on a
 * Shelf, and at which Edition, decided from first principles (S13 §1) rather than from {@code shelf_matches}, {@code reader_edition} or
 * {@link RuleSql}. A reader sees Volume V when the Shelf's home is in the reader's scope (else the one 404), V is in the reader's scope at its
 * current place, V has an Edition the reader sees (the newest one published or released and neither quarantined since nor shredded), and the
 * Shelf's ACTIVE rule holds for that Edition's own content at V's current place. The list is in path order (ltree's order), as the API pages it.
 *
 * <p>The worlds it models have no windows, no effective or expiry times, no pins and no static members: those belong to the s13-diff lane.
 */
final class ShelfProofModel {

    /** The answer for a Shelf the reader may not see: the same for one that does not exist. */
    static final List<String> NOT_FOUND = List.of("404");

    enum State {
        /** Committed, never published (held). Matched by a backfill all the same; no reader sees it. */
        COMMITTED,
        READABLE,
        QUARANTINED,
        SHREDDED
    }

    static final class Card {
        final UUID id;
        final UUID volume;
        final int version;
        final String t;
        final String classification;
        State state;

        Card(UUID id, UUID volume, int version, String t, String classification, State state) {
            this.id = id;
            this.volume = volume;
            this.version = version;
            this.t = t;
            this.classification = classification;
            this.state = state;
        }
    }

    /** A rule as the model reads it: the same closed tree as {@link ShelfRule}, over the atoms the proof uses, with under nodes by id. */
    sealed interface Rule {
        boolean test(Card c, CallNumber at, Function<UUID, CallNumber> where);

        void json(StringBuilder sb, Function<UUID, CallNumber> where);
    }

    /** The Volume lies under one of the nodes, at their current places. */
    record Under(List<UUID> nodes) implements Rule {
        Under {
            nodes = List.copyOf(nodes);
        }

        @Override
        public boolean test(Card c, CallNumber at, Function<UUID, CallNumber> where) {
            return nodes.stream().anyMatch(n -> where.apply(n).contains(at));
        }

        @Override
        public void json(StringBuilder sb, Function<UUID, CallNumber> where) {
            sb.append("{\"under\":[");
            for (int k = 0; k < nodes.size(); k++) {
                sb.append(k == 0 ? "" : ",").append(q(where.apply(nodes.get(k)).toString()));
            }
            sb.append("]}");
        }
    }

    /** {@code collected.t} is one of the values: {@code eq} for one, {@code in} for several. */
    record Meta(List<String> values) implements Rule {
        Meta {
            values = List.copyOf(values);
        }

        @Override
        public boolean test(Card c, CallNumber at, Function<UUID, CallNumber> where) {
            return values.contains(c.t);
        }

        @Override
        public void json(StringBuilder sb, Function<UUID, CallNumber> where) {
            sb.append("{\"meta\":{\"source\":\"collected\",\"key\":\"t\",\"op\":");
            if (values.size() == 1) {
                sb.append("\"eq\",\"value\":").append(q(values.getFirst()));
            } else {
                sb.append("\"in\",\"value\":[");
                for (int k = 0; k < values.size(); k++) {
                    sb.append(k == 0 ? "" : ",").append(q(values.get(k)));
                }
                sb.append(']');
            }
            sb.append("}}");
        }
    }

    record Classification(String value) implements Rule {
        @Override
        public boolean test(Card c, CallNumber at, Function<UUID, CallNumber> where) {
            return c.classification.equals(value);
        }

        @Override
        public void json(StringBuilder sb, Function<UUID, CallNumber> where) {
            sb.append("{\"classification\":[").append(q(value)).append("]}");
        }
    }

    record Not(Rule rule) implements Rule {
        @Override
        public boolean test(Card c, CallNumber at, Function<UUID, CallNumber> where) {
            return !rule.test(c, at, where);
        }

        @Override
        public void json(StringBuilder sb, Function<UUID, CallNumber> where) {
            sb.append("{\"not\":");
            rule.json(sb, where);
            sb.append('}');
        }
    }

    record And(List<Rule> all) implements Rule {
        And {
            all = List.copyOf(all);
        }

        @Override
        public boolean test(Card c, CallNumber at, Function<UUID, CallNumber> where) {
            return all.stream().allMatch(r -> r.test(c, at, where));
        }

        @Override
        public void json(StringBuilder sb, Function<UUID, CallNumber> where) {
            list(sb, "and", all, where);
        }
    }

    record Or(List<Rule> any) implements Rule {
        Or {
            any = List.copyOf(any);
        }

        @Override
        public boolean test(Card c, CallNumber at, Function<UUID, CallNumber> where) {
            return any.stream().anyMatch(r -> r.test(c, at, where));
        }

        @Override
        public void json(StringBuilder sb, Function<UUID, CallNumber> where) {
            list(sb, "or", any, where);
        }
    }

    /** A dynamic Shelf: the rule readers get now, and the one its backfill is building (null when none). */
    static final class Shelf {
        final UUID id;
        final String name;
        final CallNumber home;
        Rule active;
        Rule pending;

        Shelf(UUID id, String name, CallNumber home, Rule pending) {
            this.id = id;
            this.name = name;
            this.home = home;
            this.pending = pending;
        }
    }

    /** Every node's current Call Number, by id. */
    final Map<UUID, CallNumber> nodes = new LinkedHashMap<>();
    final Set<UUID> volumes = new LinkedHashSet<>();
    final Map<UUID, Card> cards = new LinkedHashMap<>();
    final Map<UUID, Shelf> shelves = new LinkedHashMap<>();
    private final Map<UUID, Integer> versions = new HashMap<>();

    void node(UUID id, CallNumber cn, boolean volume) {
        nodes.put(id, cn);
        if (volume) {
            volumes.add(id);
        }
    }

    CallNumber where(UUID node) {
        CallNumber cn = nodes.get(node);
        if (cn == null) {
            throw new IllegalStateException("the model has no node " + node);
        }
        return cn;
    }

    int nextVersion(UUID volume) {
        return versions.merge(volume, 1, Integer::sum);
    }

    void card(UUID id, UUID volume, int version, String t, String classification, State state) {
        cards.put(id, new Card(id, volume, version, t, classification, state));
    }

    /** A node moved, everything under it with it. */
    void move(CallNumber from, CallNumber to) {
        nodes.replaceAll((id, cn) -> from.contains(cn) ? rebase(cn, from, to) : cn);
    }

    static CallNumber rebase(CallNumber cn, CallNumber from, CallNumber to) {
        List<CallNumber.Rdn> out = new ArrayList<>(cn.rdns().subList(0, cn.depth() - from.depth()));
        out.addAll(to.rdns());
        return new CallNumber(out);
    }

    /** The backfills all ran: every PENDING rule is the ACTIVE one. */
    void switched() {
        for (Shelf s : shelves.values()) {
            if (s.pending != null) {
                s.active = s.pending;
                s.pending = null;
            }
        }
    }

    /** The Edition a reader sees of the Volume: the newest readable one, or null. */
    Card readerEdition(UUID volume) {
        Card best = null;
        for (Card c : cards.values()) {
            if (c.volume.equals(volume) && c.state == State.READABLE && (best == null || c.version > best.version)) {
                best = c;
            }
        }
        return best;
    }

    /** What the reader sees on the Shelf under its ACTIVE rule, as {@code callNumber@editionNo} in path order; {@link #NOT_FOUND} if hidden. */
    List<String> members(UUID shelf, NodeScope read) {
        Shelf s = shelves.get(shelf);
        return members(s, read, s.active);
    }

    /** As {@link #members(UUID, NodeScope)}, under the given rule (the old one while a new one is still being built). */
    List<String> members(Shelf s, NodeScope read, Rule rule) {
        if (!read.covers(s.home)) {
            return NOT_FOUND;
        }
        if (rule == null || read.empty()) {
            return List.of();
        }
        record Row(CallNumber at, String text) {
        }
        List<Row> out = new ArrayList<>();
        for (UUID v : volumes) {
            Card e = readerEdition(v);
            CallNumber at = where(v);
            if (e != null && read.covers(at) && rule.test(e, at, this::where)) {
                out.add(new Row(at, at + "@" + e.version));
            }
        }
        out.sort(Comparator.comparing((Row r) -> r.at().ltree(), NodeScope::ltreeOrder));
        return out.stream().map(Row::text).toList();
    }

    String json(Rule r) {
        StringBuilder sb = new StringBuilder();
        r.json(sb, this::where);
        return sb.toString();
    }

    private static void list(StringBuilder sb, String key, List<Rule> kids, Function<UUID, CallNumber> where) {
        sb.append("{\"").append(key).append("\":[");
        for (int k = 0; k < kids.size(); k++) {
            sb.append(k == 0 ? "" : ",");
            kids.get(k).json(sb, where);
        }
        sb.append("]}");
    }

    private static String q(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
