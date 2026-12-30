// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Small builders for the diff's pure tests: passages named by the SHA-256 of their text, facts, and terms. */
final class Fx {

    static final UUID CARD_A = UUID.fromString("d1ff0000-0000-4000-8000-00000000000a"), CARD_B = UUID.fromString("d1ff0000-0000-4000-8000-00000000000b");

    private Fx() {
    }

    static String sha(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Passages laid end to end, each one character after the last, numbered from 0. */
    static List<Side.Passage> passages(String... texts) {
        List<Side.Passage> out = new ArrayList<>();
        int at = 0;
        for (int i = 0; i < texts.length; i++) {
            out.add(new Side.Passage(i, sha(texts[i]), texts[i].startsWith("|") ? "TABLE" : "TEXT", texts[i], at));
            at += texts[i].length() + 1;
        }
        return out;
    }

    /** Where {@code word} starts in the Edition's text: inside passage {@code p} of {@code ps}. */
    static int at(List<Side.Passage> ps, int p, String word) {
        int i = ps.get(p).text().indexOf(word);
        if (i < 0) {
            throw new IllegalArgumentException("no such word in the passage");
        }
        return ps.get(p).start() + i;
    }

    /** A fact: the kind, key, value with unit or currency, table cell, place and extractor. */
    static Side.Fact fact(int tier, int ordinal, String kind, String subject, String concept, String value, String unit, String currency, String table,
            int start, Integer passage, String extractor) {
        return new Side.Fact(tier, ordinal, kind, subject, concept, "=", value == null ? null : new BigDecimal(value), null, null, unit, currency, null,
                table, "char=" + start + "," + (start + 3), passage, extractor);
    }

    static Side side(UUID card, int version, List<Side.Passage> ps, List<Side.Fact> fs, List<Ref.Quad> qs) {
        return new Side(card, version, ps, fs, qs, List.of("urn:onto:v1"));
    }

    static Side a(List<Side.Passage> ps, List<Side.Fact> fs) {
        return side(CARD_A, 4, ps, fs, List.of());
    }

    static Side b(List<Side.Passage> ps, List<Side.Fact> fs) {
        return side(CARD_B, 5, ps, fs, List.of());
    }

    /** Terms: these ids are blank nodes, these predicates single-valued; every graph is the Edition graph. */
    static Terms terms(Set<Long> blanks, Set<Long> singles) {
        return new Terms() {
            @Override
            public boolean blank(long term) {
                return blanks.contains(term);
            }

            @Override
            public boolean singleValued(long predicate) {
                return singles.contains(predicate);
            }

            @Override
            public String graphClass(long graph) {
                return graph >= 100 ? "urn:kg:other/" : "edition";
            }
        };
    }

    static final Terms NONE = terms(Set.of(), Set.of());

    /** The items of one section. */
    static List<DiffItem> section(DiffResult r, Section s) {
        return r.items().stream().filter(i -> i.section() == s).toList();
    }
}
