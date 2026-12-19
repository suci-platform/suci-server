// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.check;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Redaction for any provider that is not local: each sensitive string (a Tier 1 identifier, a Tier 2 PERSON mention) becomes a placeholder
 * {@code ⟦E1⟧}, {@code ⟦E2⟧}, … numbered in order of first appearance, so the same passage and the same strings always give the same
 * redacted text (the replay cache relies on it). The map from placeholder to text lives only in this object, in memory: it is never
 * stored, logged or sent. {@link #restore} puts the texts back into what the model answered.
 */
public final class Redaction {

    private static final String OPEN = "⟦E", CLOSE = "⟧";

    private final String redacted;
    private final Map<String, String> map;

    private Redaction(String redacted, Map<String, String> map) {
        this.redacted = redacted;
        this.map = map;
    }

    /** Nothing redacted (a local provider). */
    public static Redaction none(String passage) {
        return new Redaction(passage, Map.of());
    }

    /**
     * Replaces every occurrence of each string in {@code sensitive} (longest first, so a name inside a longer identifier does not split it).
     * Blank strings and strings shorter than two characters are ignored. A passage that already contains the placeholder brackets has them
     * replaced by plain brackets first, so a forged placeholder cannot make {@link #restore} put back a text the model never saw.
     */
    public static Redaction of(String passage, Collection<String> sensitive) {
        String text = passage.replace("⟦", "[").replace("⟧", "]");
        List<String> terms = new ArrayList<>(new TreeSet<>(sensitive.stream().filter(s -> s != null && s.strip().length() >= 2).map(String::strip).toList()));
        terms.sort(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()));
        // where each term occurs, without overlaps: a longer term claims its characters first
        boolean[] taken = new boolean[text.length()];
        record Hit(int start, int end, String term) {
        }
        List<Hit> hits = new ArrayList<>();
        for (String t : terms) {
            for (int i = text.indexOf(t); i >= 0; i = text.indexOf(t, i + 1)) {
                boolean free = true;
                for (int k = i; k < i + t.length(); k++) {
                    if (taken[k]) {
                        free = false;
                        break;
                    }
                }
                if (free) {
                    for (int k = i; k < i + t.length(); k++) {
                        taken[k] = true;
                    }
                    hits.add(new Hit(i, i + t.length(), t));
                }
            }
        }
        hits.sort(Comparator.comparingInt(Hit::start));
        Map<String, String> byTerm = new LinkedHashMap<>();
        Map<String, String> map = new LinkedHashMap<>();
        StringBuilder b = new StringBuilder();
        int at = 0;
        for (Hit h : hits) {
            String ph = byTerm.computeIfAbsent(h.term(), t -> OPEN + (byTerm.size() + 1) + CLOSE);
            map.put(ph, h.term());
            b.append(text, at, h.start()).append(ph);
            at = h.end();
        }
        b.append(text.substring(at));
        return new Redaction(b.toString(), Map.copyOf(map));
    }

    /** The passage as the provider sees it. */
    public String text() {
        return redacted;
    }

    public int placeholders() {
        return map.size();
    }

    /** The model's text with every placeholder it used put back. */
    public String restore(String fromModel) {
        if (fromModel == null || map.isEmpty()) {
            return fromModel;
        }
        String out = fromModel;
        for (Map.Entry<String, String> e : map.entrySet()) {
            out = out.replace(e.getKey(), e.getValue());
        }
        return out;
    }

    /** Never prints the map. */
    @Override
    public String toString() {
        return "Redaction[" + map.size() + " placeholders]";
    }
}
