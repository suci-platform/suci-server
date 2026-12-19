// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.extract;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Identifiers a bank's documents carry, each kept only when its own check holds, so a look-alike string is never reported: LEI (ISO
 * 17442, mod 97-10), ISIN (ISO 6166, Luhn over the letters as numbers), IBAN (ISO 13616, mod 97), BIC (ISO 9362, with a real country
 * code, and only where the text names it a BIC or SWIFT code), and the bank's control ids (a configurable pattern).
 */
public final class Identifiers {

    private static final Pattern LEI = Pattern.compile("\\b[0-9A-Z]{18}[0-9]{2}\\b");
    private static final Pattern ISIN = Pattern.compile("\\b[A-Z]{2}[0-9A-Z]{9}[0-9]\\b");
    private static final Pattern IBAN = Pattern.compile("\\b[A-Z]{2}[0-9]{2}(?: ?[0-9A-Z]{4}){2,7}(?: ?[0-9A-Z]{1,3})?\\b");
    private static final Pattern BIC = Pattern.compile("\\b[A-Z]{4}([A-Z]{2})[A-Z0-9]{2}(?:[A-Z0-9]{3})?\\b");
    private static final java.util.Set<String> COUNTRIES = java.util.Set.of(java.util.Locale.getISOCountries());

    private final Pattern control;

    /** {@code controlIds}: the pattern of the bank's control ids (e.g. {@code \b(?:CTRL|KC)-\d{2,6}\b}). */
    public Identifiers(Pattern controlIds) {
        this.control = controlIds;
    }

    public List<Extract> find(String text) {
        List<Extract> out = new ArrayList<>();
        java.util.Set<Long> taken = new java.util.HashSet<>();
        scan(text, LEI, "LEI", Identifiers::lei, out, taken);
        scan(text, ISIN, "ISIN", Identifiers::isin, out, taken);
        scan(text, IBAN, "IBAN", s -> iban(s.replace(" ", "")), out, taken);
        Matcher b = BIC.matcher(text);                 // a BIC looks like any capitalised word: only where the text says it is one
        while (b.find()) {
            String before = text.substring(Math.max(0, b.start() - 16), b.start()).toUpperCase(java.util.Locale.ROOT);
            if (COUNTRIES.contains(b.group(1)) && (before.contains("BIC") || before.contains("SWIFT")) && !overlaps(taken, b.start(), b.end())) {
                taken.add(((long) b.start() << 32) | b.end());
                out.add(new Extract(Extract.Kind.IDENTIFIER, "BIC", b.group(), b.start(), b.end()));
            }
        }
        scan(text, control, "CONTROL", s -> true, out, taken);
        return out;
    }

    private static void scan(String text, Pattern p, String scheme, java.util.function.Predicate<String> check, List<Extract> out, java.util.Set<Long> taken) {
        Matcher m = p.matcher(text);
        while (m.find()) {
            String s = m.group();
            long key = ((long) m.start() << 32) | m.end();
            if (check.test(s) && !overlaps(taken, m.start(), m.end())) {
                taken.add(key);
                out.add(new Extract(Extract.Kind.IDENTIFIER, scheme, s.replace(" ", ""), m.start(), m.end()));
            }
        }
    }

    private static boolean overlaps(java.util.Set<Long> taken, int start, int end) {
        for (long k : taken) {
            int s = (int) (k >>> 32), e = (int) k;
            if (start < e && s < end) {
                return true;
            }
        }
        return false;
    }

    /** ISO 17442: the number formed by letters as 10..35 and the digits, mod 97, is 1. */
    static boolean lei(String s) {
        return mod97(s) == 1;
    }

    /** ISO 13616: the first four characters moved to the end, letters as numbers, mod 97, is 1. */
    static boolean iban(String s) {
        return s.length() >= 15 && s.length() <= 34 && COUNTRIES.contains(s.substring(0, 2)) && mod97(s.substring(4) + s.substring(0, 4)) == 1;
    }

    /** ISO 6166: letters as numbers, then Luhn over the digits. */
    static boolean isin(String s) {
        if (!COUNTRIES.contains(s.substring(0, 2)) && !s.startsWith("XS") && !s.startsWith("EU")) {
            return false;
        }
        StringBuilder digits = new StringBuilder();
        for (char c : s.toCharArray()) {
            digits.append(Character.isDigit(c) ? String.valueOf(c) : String.valueOf(c - 'A' + 10));
        }
        int sum = 0;
        boolean dbl = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int d = digits.charAt(i) - '0';
            if (dbl) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
            dbl = !dbl;
        }
        return sum % 10 == 0;
    }

    private static int mod97(String s) {
        StringBuilder n = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (Character.isDigit(c)) {
                n.append(c);
            } else if (c >= 'A' && c <= 'Z') {
                n.append(c - 'A' + 10);
            } else {
                return -1;
            }
        }
        return new BigInteger(n.toString()).mod(BigInteger.valueOf(97)).intValue();
    }
}
