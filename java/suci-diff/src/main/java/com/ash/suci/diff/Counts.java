// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * How many items of each kind each section has, and how many of them an extractor alone caused: shown to a reader who has both Editions open
 * (S16 §2), and stored as {@code edition_diffs.counts}, numbers only. Immutable.
 */
public final class Counts {

    private final Map<Section, Map<ItemKind, Integer>> kinds;
    private final Map<Section, Integer> extractor;

    private Counts(Map<Section, Map<ItemKind, Integer>> kinds, Map<Section, Integer> extractor) {
        this.kinds = kinds;
        this.extractor = extractor;
    }

    /** The counts of these items. */
    public static Counts of(List<DiffItem> items) {
        Map<Section, Map<ItemKind, Integer>> kinds = new EnumMap<>(Section.class);
        Map<Section, Integer> extractor = new EnumMap<>(Section.class);
        for (Section s : Section.values()) {
            Map<ItemKind, Integer> k = new EnumMap<>(ItemKind.class);
            for (ItemKind i : ItemKind.values()) {
                k.put(i, 0);
            }
            kinds.put(s, k);
            extractor.put(s, 0);
        }
        for (DiffItem i : items) {
            kinds.get(i.section()).merge(i.kind(), 1, Integer::sum);
            if (i.cause() == Cause.EXTRACTOR) {
                extractor.merge(i.section(), 1, Integer::sum);
            }
        }
        return new Counts(kinds, extractor);
    }

    /** How many items of this kind the section has. */
    public int get(Section section, ItemKind kind) {
        return kinds.get(section).get(kind);
    }

    /** How many of the section's items an extractor alone caused. */
    public int extractor(Section section) {
        return extractor.get(section);
    }

    /**
     * The canonical JSON stored in {@code edition_diffs.counts}: every section and every kind, in declaration order, no spaces, e.g.
     * {@code {"NUMBERS":{"ADDED":0,"REMOVED":0,"CHANGED":1,"MOVED":0,"EXTRACTOR":0},...}}. The same items always give the same text.
     */
    public String toJson() {
        StringBuilder out = new StringBuilder("{");
        for (Section s : Section.values()) {
            out.append(s.ordinal() == 0 ? "" : ",").append('"').append(s.name()).append("\":{");
            for (ItemKind k : ItemKind.values()) {
                out.append('"').append(k.name()).append("\":").append(get(s, k)).append(',');
            }
            out.append("\"EXTRACTOR\":").append(extractor(s)).append('}');
        }
        return out.append('}').toString();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Counts c && c.toJson().equals(toJson());
    }

    @Override
    public int hashCode() {
        return toJson().hashCode();
    }

    @Override
    public String toString() {
        return toJson();
    }
}
