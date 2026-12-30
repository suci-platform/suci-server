// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import java.util.Objects;

/**
 * One row of {@code edition_diff_items}: its section, its place in the section's order, what happened, why, and the references on side a and
 * side b. The record refuses what the schema refuses, so a bad item fails in the job and not at the insert.
 *
 * @param under for a NUMBERS item stated by a tier S10's precedence does not prefer: the ordinal of the preferred tier's item it is listed
 *              under; otherwise null
 */
public record DiffItem(Section section, int ordinal, ItemKind kind, Cause cause, Ref a, Ref b, Integer under) {

    public DiffItem {
        Objects.requireNonNull(section, "section");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(cause, "cause");
        if (ordinal < 0) {
            throw new IllegalArgumentException("An item's ordinal is not negative.");
        }
        boolean sides = switch (kind) {
            case ADDED -> a == null && b != null;
            case REMOVED -> a != null && b == null;
            case CHANGED, MOVED -> a != null && b != null;
        };
        if (!sides) {
            throw new IllegalArgumentException("An addition has side b only, a removal side a only, and a change or a move both sides.");
        }
        if ((a != null && a.section() != section) || (b != null && b.section() != section)) {
            throw new IllegalArgumentException("An item's references are of its own section.");
        }
        if (kind == ItemKind.MOVED && (section != Section.TEXT || !((Ref.Passage) a).chunkSha256().equals(((Ref.Passage) b).chunkSha256()))) {
            throw new IllegalArgumentException("Only a passage moves, and it has the same hash on both sides.");
        }
        if (section == Section.TEXT && kind == ItemKind.CHANGED && ((Ref.Passage) a).chunkSha256().equals(((Ref.Passage) b).chunkSha256())) {
            throw new IllegalArgumentException("A changed passage has another hash on side b.");
        }
        if (cause == Cause.EXTRACTOR && section == Section.TEXT) {
            throw new IllegalArgumentException("A passage never differs by its extractor alone.");
        }
        if (under != null && (section != Section.NUMBERS || under < 0 || under == ordinal)) {
            throw new IllegalArgumentException("Only a number is listed under another item, never under itself.");
        }
    }

    /** The item of the diff the other way round, (b, a): the sides swap and an addition becomes a removal. */
    public DiffItem mirror() {
        return new DiffItem(section, ordinal, kind.mirror(), cause, b, a, under);
    }

    /** Whether this item may start a ripple (S16 §3): a CHANGED or REMOVED number or triple caused by the document, not by an extractor. */
    public boolean ripples() {
        return section != Section.TEXT && cause == Cause.CONTENT && (kind == ItemKind.CHANGED || kind == ItemKind.REMOVED);
    }
}
