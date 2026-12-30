// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import com.ash.suci.diff.ItemKind;
import com.ash.suci.diff.Ref;
import com.ash.suci.diff.Section;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * A task as one reader may see it now, made at read time from its references (S16 §3). The source is named, and its values given, only to a
 * reader who may read its new Edition now; the old value only to one who may also read the previous Edition. The dependent's own references
 * ({@code facts}, {@code quads}) point into the task's document, which the reader reads; the console shows their passages through the doors
 * that already exist.
 *
 * @param note     the closing note, opened for this reader; null when open, emptied by a shred, or not openable
 * @param shredded a shred emptied the task's references (it was dismissed if open)
 * @param source   null when the reader may not read the source's new Edition now
 * @param sentence what the task asks, in one sentence
 * @param mayClose this reader may close it now (the console offers the button only then)
 */
public record TaskView(java.util.UUID task, TaskKind kind, java.util.UUID document, String callNumber, java.util.UUID shelf, TaskState state,
        Instant createdAt, Instant replacedAt, Instant closedAt, String note, boolean shredded, Source source, List<TaskDetail.FactKey> facts,
        List<Ref.Quad> quads, String sentence, boolean mayClose) {

    public TaskView {
        facts = List.copyOf(facts);
        quads = List.copyOf(quads);
    }

    /**
     * The changed source as this reader may see it.
     *
     * @param previousEdition null when the reader may not read the previous Edition now
     */
    public record Source(java.util.UUID volume, String callNumber, java.util.UUID card, int edition, Integer previousEdition, List<Change> changes) {
        public Source {
            changes = List.copyOf(changes);
        }
    }

    /**
     * A diff item behind the task: for a number its old and new values, for a statement its old and new quads; each side only when the reader may
     * read that Edition, and null for the side a removal does not have.
     */
    public record Change(Section section, int ordinal, ItemKind kind, Value old, Value now, Ref.Quad oldQuad, Ref.Quad newQuad) {
    }

    /** A fact's value as {@code facts} holds it. */
    public record Value(String op, BigDecimal value, BigDecimal valueHi, LocalDate date, String unit, String currency, LocalDate asOf) {
    }
}
