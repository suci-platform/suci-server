// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import com.ash.suci.diff.Ref;
import com.ash.suci.diff.Section;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * A task's references ({@code tasks.detail}): the diff, the diff items behind the task, and the dependent's own facts or statements. Ids,
 * ordinals and section names only, as the schema's refs_only check requires; the task's text is made at read time from these, for the reader
 * then. Its JSON is canonical (keys sorted, lists in order), so the same references always give the same text. The facts are in Java's
 * {@code UUID} order, which is not PostgreSQL's {@code uuid} order: never compare it with an {@code ORDER BY}.
 *
 * @param diff the diff the items are in, or null once a shred took it away
 */
public record TaskDetail(UUID diff, List<Item> items, List<FactKey> facts, List<Ref.Quad> quads) {

    /** A diff item: its section and its ordinal there. */
    public record Item(Section section, int ordinal) {
        public Item {
            Objects.requireNonNull(section, "section");
            if (ordinal < 0) {
                throw new IllegalArgumentException("An item's ordinal is not negative.");
            }
        }
    }

    /** A fact of another card (the dependent's): its key in {@code facts}. */
    public record FactKey(UUID card, int tier, int ordinal) {
        public FactKey {
            Objects.requireNonNull(card, "card");
            new Ref.Fact(tier, ordinal);
        }
    }

    public TaskDetail {
        items = items.stream().sorted(Comparator.comparing(Item::section).thenComparingInt(Item::ordinal)).distinct().toList();
        facts = facts.stream().sorted(Comparator.comparing(FactKey::card).thenComparingInt(FactKey::tier).thenComparingInt(FactKey::ordinal)).distinct().toList();
        quads = quads.stream().sorted(Comparator.comparingLong(Ref.Quad::graph).thenComparingLong(Ref.Quad::subject)
                .thenComparingLong(Ref.Quad::predicate).thenComparingLong(Ref.Quad::object)).distinct().toList();
    }

    /** The detail of an edge of this diff. */
    public static TaskDetail of(UUID diff, Edge e) {
        return new TaskDetail(diff, e.items(), e.facts(), e.quads());
    }

    /**
     * The canonical JSON: {@code {"diff":"<uuid>","facts":[{"card":"<uuid>","ordinal":0,"tier":2}],"items":[{"ordinal":3,"section":"NUMBERS"}],
     * "quads":[[g,s,p,o]]}}, keys sorted, "diff" left out when null.
     */
    public String toJson() {
        StringBuilder out = new StringBuilder("{");
        if (diff != null) {
            out.append("\"diff\":\"").append(diff).append("\",");
        }
        out.append("\"facts\":[");
        for (int i = 0; i < facts.size(); i++) {
            FactKey f = facts.get(i);
            out.append(i == 0 ? "" : ",").append("{\"card\":\"").append(f.card()).append("\",\"ordinal\":").append(f.ordinal()).append(",\"tier\":")
                    .append(f.tier()).append('}');
        }
        out.append("],\"items\":[");
        for (int i = 0; i < items.size(); i++) {
            Item t = items.get(i);
            out.append(i == 0 ? "" : ",").append("{\"ordinal\":").append(t.ordinal()).append(",\"section\":\"").append(t.section().name()).append("\"}");
        }
        out.append("],\"quads\":[");
        for (int i = 0; i < quads.size(); i++) {
            Ref.Quad q = quads.get(i);
            out.append(i == 0 ? "" : ",").append('[').append(q.graph()).append(',').append(q.subject()).append(',').append(q.predicate()).append(',')
                    .append(q.object()).append(']');
        }
        return out.append("]}").toString();
    }
}
