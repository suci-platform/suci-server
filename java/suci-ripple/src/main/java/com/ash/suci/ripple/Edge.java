// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import com.ash.suci.diff.Ref;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * One dependent of a changed Edition (one hop, current Editions only): the document that depends, how, and the references behind it. An edge
 * becomes a task only if it counts ({@link Boundary}); one that does not is never stored, written to an audit line or shown, only counted. A pin
 * task has no assignee: it is for the Shelf's editors, worked out at read time through its Shelf.
 *
 * @param kind      how it depends
 * @param node      the dependent document (a Volume); for a pin, the pinned Volume
 * @param shelf     for a pin, the Shelf that pins; otherwise null
 * @param card      the dependent's current Edition the references are in ({@code tasks.dependent_card}, which a shred of it empties); for a
 *                  pin, the pinned (previous) Edition
 * @param items     the diff items behind it
 * @param facts     for a quote, the dependent's facts that quote the old value
 * @param quads     for a citation, the dependent's statements that cite
 */
public record Edge(TaskKind kind, UUID node, UUID shelf, UUID card, List<TaskDetail.Item> items, List<TaskDetail.FactKey> facts, List<Ref.Quad> quads) {

    public Edge {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(node, "node");
        Objects.requireNonNull(card, "card");
        if ((kind == TaskKind.PIN) != (shelf != null)) {
            throw new IllegalArgumentException("A pin names its Shelf, and only a pin does.");
        }
        items = List.copyOf(items);
        facts = List.copyOf(facts);
        quads = List.copyOf(quads);
    }
}
