// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.privacy;

import com.ash.suci.records.RecordsException;
import com.ash.suci.records.RecordsException.Kind;
import com.ash.suci.records.store.RecordsStore;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * What a case seals in {@code dsar_cases.subject_enc}: the officer's reason (the case's note) and the subject's names and identifiers, every
 * form to search for. Sealed under the case's own data key, bound to the case id; opened only by the search job and, for one Edition's
 * reviewer, by the review page. Never printed: {@link #toString} shows nothing. Pure.
 */
record Subject(String reason, List<String> names) {

    /** The most forms of a name or identifier one case searches for. */
    static final int MOST_FORMS = 20;
    /** The shortest form holding a digit (an identifier); a form of letters only is at least {@link #SHORTEST_WORDS} (L10p: "AG" hits everywhere). */
    static final int SHORTEST = 2;
    static final int SHORTEST_WORDS = 3;
    static final int LONGEST = 200;
    static final String INVALID = "A case names its subject in 1 to " + MOST_FORMS + " forms, each one line of " + SHORTEST_WORDS + " to " + LONGEST
            + " characters (" + SHORTEST + " if it holds a digit).";
    private static final String VERSION = "v1";

    Subject {
        names = List.copyOf(names);
    }

    /** The AAD a case's subject is sealed under. */
    static String aad(UUID caseId) {
        return "suci-dsar/subject/" + caseId;
    }

    /** The forms given, stripped, each once (whatever its case), checked; refused in one sentence (INVALID) otherwise. */
    static List<String> names(List<String> given) {
        if (given == null || given.isEmpty()) {
            throw new RecordsException(Kind.INVALID, INVALID);
        }
        Set<String> seen = new LinkedHashSet<>();
        List<String> out = new ArrayList<>();
        for (String g : given) {
            String s = g == null ? "" : g.strip();
            boolean digit = s.chars().anyMatch(Character::isDigit);
            if (s.length() < (digit ? SHORTEST : SHORTEST_WORDS) || s.length() > LONGEST || s.chars().anyMatch(Character::isISOControl)) {
                throw new RecordsException(Kind.INVALID, INVALID);
            }
            if (seen.add(s.toLowerCase(Locale.ROOT))) {
                out.add(s);
            }
        }
        if (out.size() > MOST_FORMS) {
            throw new RecordsException(Kind.INVALID, INVALID);
        }
        return out;
    }

    /** The sealed text: a version line, the reason (possibly empty) on one line, then one form a line. */
    String write() {
        return VERSION + "\n" + reason + "\n" + String.join("\n", names);
    }

    static Subject read(String text) {
        if (text == null) {
            throw new RecordsException(Kind.FAILED, "The case's subject could not be opened.");
        }
        List<String> lines = text.lines().toList();
        if (lines.size() < 3 || !VERSION.equals(lines.getFirst())) {
            throw new RecordsException(Kind.FAILED, "The case's subject could not be opened.");
        }
        return new Subject(lines.get(1), lines.subList(2, lines.size()));
    }

    /** A reason as the case keeps it: absent is empty; given, one sentence. */
    static String reason(String given) {
        return given == null || given.isBlank() ? "" : RecordsStore.sentence(given, "A case's reason");
    }

    @Override
    public String toString() {
        return "Subject[••••]";
    }
}
