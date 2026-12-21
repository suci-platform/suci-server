// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.extract;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tier 1 quantities (Sprint 10): what a document states as numbers, as facts. Money, percentages and basis points, ratios, durations and
 * dates in the prose; the comparison a phrase puts on them ("at least", "must not exceed", "≥", "between ... and ..."); the date a figure is
 * stated as of; and the typed cells of Markdown tables, each with the predicate its column header gives. Deterministic like the rest of Tier 1
 * (no model, no network, no clock, no locale): the same text and terms always give the same facts in the same order.
 *
 * <p>Nothing is converted at write: a value keeps its own unit (UCUM) or currency, and {@code valueText} is exactly what the document says. A
 * scale word ("EUR 5m", a header "(EUR m)") is part of how the number is written, not a unit, so the value carries it. Bare numbers in the
 * prose (article numbers, years, counts of things) are never facts: only a number with a unit, a currency or a table column is.
 */
public final class Quantities {

    /** This extractor's version: it is part of the {@code extractor} of every fact row. */
    public static final String VERSION = "1";
    /** What the facts rows name as their extractor. */
    public static final String EXTRACTOR = extractor(Tier1.EXTRACTOR);

    public enum Kind { AMOUNT, RATIO, PERCENT, THRESHOLD, LIMIT, DATE, DURATION, COUNT, QUANTITY }

    /**
     * One quantity. {@code concept}: the term's concept (an IRI) or the column's predicate; {@code subject}: for a table cell, its row
     * ({@code t1r2}); {@code asOf}: the date the document states it as of (null when the document does not say); {@code start}..{@code end}:
     * where {@code valueText} is in the text.
     */
    public record Fact(Kind kind, String concept, String subject, String op, BigDecimal value, BigDecimal valueHi, String valueText,
            LocalDate valueDate, String unitUcum, String currency, LocalDate asOf, int start, int end, String tableRef, double confidence) {

        public String spanRef() {
            return "char=" + start + "," + end;
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------ patterns

    private static final String NUM = "(\\d{1,3}(?:,\\d{3})+|\\d+)(\\.\\d+)?";
    private static final String SCALE = "(?:\\s?(million|billion|bn|mn|m|thousand|k)\\b)?";
    private static final String CODES = "EUR|USD|CAD|GBP|CHF|JPY|AUD|SEK|NOK|DKK";
    private static final Pattern MONEY_BEFORE = Pattern.compile("(?<![A-Za-z])(" + CODES + "|C\\$|US\\$|€|\\$|£)\\s?" + NUM + SCALE);
    private static final Pattern MONEY_AFTER = Pattern.compile("(?<![\\d.,])" + NUM + SCALE + "\\s?(" + CODES + ")\\b");
    private static final Pattern PERCENT = Pattern.compile("(?<![\\d.,A-Za-z])" + NUM + "\\s?(%|per cent\\b|percent\\b)");
    private static final Pattern BPS = Pattern.compile("(?<![\\d.,A-Za-z])" + NUM + "\\s?(bps|bp|basis points?)\\b");
    private static final Pattern RATIO = Pattern.compile("(?<![\\d.,A-Za-z])" + NUM + "(x|×)(?![A-Za-z0-9])");
    private static final Pattern DURATION = Pattern.compile("(?<![\\d.,A-Za-z])" + NUM
            + "[ -]?(business days?|calendar days?|days?|weeks?|months?|years?|hours?|minutes?)\\b");
    private static final String MONTHS = "January|February|March|April|May|June|July|August|September|October|November|December"
            + "|Jan|Feb|Mar|Apr|Jun|Jul|Aug|Sep|Sept|Oct|Nov|Dec";
    private static final Pattern ISO_DATE = Pattern.compile("(?<![\\d-])(\\d{4})-(\\d{2})-(\\d{2})(?![\\d-])");
    private static final Pattern DAY_MONTH_YEAR = Pattern.compile("(?<![\\d])(\\d{1,2})(?:st|nd|rd|th)?\\s+(" + MONTHS + ")\\.?,?\\s+(\\d{4})(?!\\d)");
    private static final Pattern MONTH_DAY_YEAR = Pattern.compile("(?<![A-Za-z])(" + MONTHS + ")\\.?\\s+(\\d{1,2})(?:st|nd|rd|th)?,\\s*(\\d{4})(?!\\d)");
    private static final Pattern AS_OF = Pattern.compile("(?i)\\b(?:as of|as at|as on|as per)\\s*$");

    /** Comparison phrases, longest first, each with its operator; matched against the text just before a quantity. */
    private static final List<String[]> OPS = opsLongestFirst(new String[][] {
            {"at least", ">="}, {"not less than", ">="}, {"no less than", ">="}, {"a minimum of", ">="}, {"minimum of", ">="}, {"min.", ">="},
            {"≥", ">="}, {">=", ">="}, {"not below", ">="}, {"no lower than", ">="},
            {"at most", "<="}, {"not exceed", "<="}, {"not to exceed", "<="}, {"not more than", "<="}, {"no more than", "<="},
            {"must not exceed", "<="}, {"shall not exceed", "<="}, {"may not exceed", "<="}, {"should not exceed", "<="}, {"does not exceed", "<="},
            {"up to", "<="}, {"a maximum of", "<="}, {"maximum of", "<="}, {"max.", "<="}, {"≤", "<="}, {"<=", "<="}, {"capped at", "<="},
            {"no higher than", "<="},
            {"more than", ">"}, {"greater than", ">"}, {"higher than", ">"}, {"above", ">"}, {"exceeds", ">"}, {"exceeding", ">"},
            {"in excess of", ">"}, {"over", ">"}, {">", ">"},
            {"less than", "<"}, {"lower than", "<"}, {"fewer than", "<"}, {"below", "<"}, {"under", "<"}, {"<", "<"},
            {"approximately", "approx"}, {"about", "approx"}, {"around", "approx"}, {"roughly", "approx"}, {"circa", "approx"},
            {"c.", "approx"}, {"~", "approx"}, {"≈", "approx"}, {"some", "approx"}, {"within", "<="}, {"limited to", "<="}});

    private static final Pattern LIMIT_WORD = Pattern.compile("(?i)\\b(limit|limits|cap|ceiling)\\s+(?:of|at|is|was|:)?\\s*$");
    private static final Pattern THRESHOLD_WORD = Pattern.compile("(?i)\\b(threshold|floor|minimum requirement|requirement)\\s+(?:of|at|is|was|:)?\\s*$");
    private static final Pattern TABLE_SEP = Pattern.compile("^\\s*\\|?\\s*:?-{3,}:?\\s*(\\|\\s*:?-{3,}:?\\s*)*\\|?\\s*$");
    private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s+(.+?)\\s*#*\\s*$");

    private Quantities() {
    }

    /** What a fact names as its extractor, for a text that {@code reader} read ({@link DocumentText.Read#extractor}). */
    public static String extractor(String reader) {
        return reader + "+quantities/" + VERSION;
    }

    private static List<String[]> opsLongestFirst(String[][] ops) {
        List<String[]> l = new ArrayList<>(List.of(ops));
        l.sort(Comparator.comparingInt((String[] o) -> -o[0].length()).thenComparing(o -> o[0]));
        return List.copyOf(l);
    }

    // ------------------------------------------------------------------------------------------------------------------------- reading

    /**
     * The facts of a text document, given what Tier 1 found in it ({@code tier1}: its terms give concepts, its front matter the document's
     * as-of date). Ordered by where they are in the text.
     */
    public static List<Fact> find(String text, List<Extract> tier1) {
        List<Term> terms = new ArrayList<>();
        LocalDate documentAsOf = null;
        int frontEnd = 0;
        for (Extract e : tier1) {
            if (e.kind() == Extract.Kind.TERM) {
                terms.add(new Term(e.start(), e.end(), iri(e.label())));
            } else if (e.kind() == Extract.Kind.FRONTMATTER) {
                frontEnd = Math.max(frontEnd, e.end());
                String k = e.label().toLowerCase(Locale.ROOT).replace("-", "_");
                if (documentAsOf == null && List.of("as_of", "asof", "as_at", "reporting_date", "reportingdate").contains(k)) {
                    documentAsOf = date(String.valueOf(e.value()));
                }
            }
        }
        List<int[]> masked = new ArrayList<>();
        masked.add(new int[] {0, frontEnd});
        List<Fact> out = new ArrayList<>();
        Layout layout = new Layout(text);
        tables(text, layout, terms, masked, out, documentAsOf);
        fences(text, masked);
        prose(text, layout, terms, masked, out, documentAsOf);
        out.sort(Comparator.comparingInt(Fact::start).thenComparingInt(Fact::end).thenComparing(f -> f.kind().ordinal()));
        return List.copyOf(out);
    }

    /** A dictionary term found by Tier 1, with its concept as an IRI. */
    private record Term(int start, int end, String concept) {
    }

    /** A concept as Tier 1's dictionary names it ({@code suci:CET1Capital}) as an IRI. */
    static String iri(String concept) {
        if (concept.startsWith("suci:")) {
            return "urn:suci:vocab:" + concept.substring(5);
        }
        return concept;
    }

    /** Lines, paragraphs and headings: where an as-of phrase holds and where a sentence ends. */
    private static final class Layout {
        final String text;
        /** Start of each paragraph (after a blank line), ascending. */
        final List<Integer> paragraphs = new ArrayList<>();
        /** Each heading line's start and the as-of date it states (null if none). */
        final List<Object[]> headings = new ArrayList<>();

        Layout(String text) {
            this.text = text;
            paragraphs.add(0);
            int at = 0;
            boolean blank = false;
            for (String line : text.split("\n", -1)) {
                if (line.isBlank()) {
                    blank = true;
                } else {
                    if (blank) {
                        paragraphs.add(at);
                    }
                    blank = false;
                    Matcher h = HEADING.matcher(line.stripTrailing());
                    if (h.matches()) {
                        headings.add(new Object[] {at, asOfIn(line)});
                        paragraphs.add(at);
                        paragraphs.add(at + line.length() + 1);        // a heading is a paragraph of its own
                    }
                }
                at += line.length() + 1;
            }
        }

        int paragraphOf(int pos) {
            int p = 0;
            for (int s : paragraphs) {
                if (s <= pos) {
                    p = s;
                }
            }
            return p;
        }

        int paragraphEnd(int pos) {
            for (int s : paragraphs) {
                if (s > pos) {
                    return s;
                }
            }
            return text.length();
        }

        /** The as-of date of the nearest heading before {@code pos} that states one. */
        LocalDate headingAsOf(int pos) {
            LocalDate d = null;
            for (Object[] h : headings) {
                if ((int) h[0] <= pos && h[1] != null) {
                    d = (LocalDate) h[1];
                }
            }
            return d;
        }

        /** Where the sentence holding {@code pos} starts and ends: a full stop, a semicolon or a line break ends it. */
        int[] sentence(int pos) {
            int a = pos;
            while (a > 0 && !boundary(a - 1)) {
                a--;
            }
            int b = pos;
            while (b < text.length() && !boundary(b)) {
                b++;
            }
            return new int[] {a, b};
        }

        private boolean boundary(int i) {
            char c = text.charAt(i);
            if (c == '\n' || c == ';' || c == '|') {
                return true;
            }
            if (c == '.' || c == '!' || c == '?') {
                return i + 1 >= text.length() || Character.isWhitespace(text.charAt(i + 1));
            }
            return false;
        }
    }

    /** An as-of phrase anywhere in a line ("as at 31 December 2026"): its date. */
    private static LocalDate asOfIn(String line) {
        for (Found d : dates(line)) {
            if (AS_OF.matcher(line.substring(Math.max(0, d.start - 12), d.start)).find()) {
                return d.date;
            }
        }
        return null;
    }

    // ---------------------------------------------------------------------------------------------------------------------------- prose

    /** A match before it becomes a fact. */
    private record Found(int start, int end, Kind kind, BigDecimal value, BigDecimal hi, LocalDate date, String unit, String currency, double confidence) {
    }

    private static void fences(String text, List<int[]> masked) {
        Matcher m = Pattern.compile("(?m)^```").matcher(text);
        while (m.find()) {
            int a = m.start();
            int b = m.find() ? m.end() : text.length();
            masked.add(new int[] {a, b});
        }
    }

    private static void prose(String text, Layout layout, List<Term> terms, List<int[]> masked, List<Fact> out, LocalDate documentAsOf) {
        List<int[]> taken = new ArrayList<>(masked);
        List<Found> found = new ArrayList<>();
        // dates first (2026-12-31 is never a range of numbers), then the quantities with units, then ranges are joined from them
        for (Found d : dates(text)) {
            claim(found, taken, d);
        }
        for (Found f : units(text)) {
            claim(found, taken, f);
        }
        found.sort(Comparator.comparingInt(Found::start));
        List<Found> joined = ranges(text, found);
        for (Found f : joined) {
            int ss = layout.sentence(f.start)[0];
            String before = text.substring(Math.max(ss, f.start - 48), f.start);
            String op = f.hi != null ? "between" : "=";
            int opAt = f.start;
            if (f.hi == null && f.kind != Kind.DATE) {
                Op o = op(before, f.kind);
                if (o != null) {
                    op = o.op();
                    opAt = f.start - before.length() + o.at();
                }
            }
            Kind kind = f.kind;
            if (f.kind != Kind.DATE && f.hi == null) {
                String lead = text.substring(Math.max(ss, opAt - 40), Math.max(ss, opAt));
                if (LIMIT_WORD.matcher(lead).find() && (op.equals("=") || op.equals("<=") || op.equals("<"))) {
                    kind = Kind.LIMIT;
                    op = op.equals("=") ? "<=" : op;
                } else if (THRESHOLD_WORD.matcher(lead).find() && (op.equals("=") || op.equals(">=") || op.equals(">"))) {
                    kind = Kind.THRESHOLD;
                    op = op.equals("=") ? ">=" : op;
                }
            }
            LocalDate asOf = asOf(text, layout, f, joined, documentAsOf);
            out.add(new Fact(kind, concept(layout, terms, f.start, f.end), null, op, f.value, f.hi, text.substring(f.start, f.end), f.date, f.unit,
                    f.currency, asOf, f.start, f.end, null, f.confidence));
        }
    }

    private static void claim(List<Found> found, List<int[]> taken, Found f) {
        for (int[] t : taken) {
            if (f.start < t[1] && t[0] < f.end) {
                return;
            }
        }
        taken.add(new int[] {f.start, f.end});
        found.add(f);
    }

    /** A comparison phrase: its operator, and where it starts in the text looked at. */
    private record Op(String op, int at) {
    }

    /**
     * The operator a phrase ending just before a quantity puts on it. A duration "over" or "under" a span of time is the span, not a
     * comparison ("over 12 months"), so those two say nothing of a duration.
     */
    private static Op op(String before, Kind kind) {
        String b = before.stripTrailing();
        String lower = b.toLowerCase(Locale.ROOT);
        for (String[] o : OPS) {
            if (lower.endsWith(o[0])) {
                int at = lower.length() - o[0].length();
                boolean word = !Character.isLetter(o[0].charAt(0)) || at == 0 || !Character.isLetter(lower.charAt(at - 1));
                if (!word) {
                    continue;
                }
                if (kind == Kind.DURATION && (o[0].equals("over") || o[0].equals("under"))) {
                    return null;
                }
                return new Op(o[1], at);
            }
        }
        return null;
    }

    /** "between A and B", "from A to B", "A to B" and "A–B" of one kind and unit: one fact with a low and a high value. */
    private static List<Found> ranges(String text, List<Found> found) {
        List<Found> out = new ArrayList<>();
        for (int i = 0; i < found.size(); i++) {
            Found a = found.get(i);
            if (i + 1 < found.size() && a.kind != Kind.DATE) {
                Found b = found.get(i + 1);
                String gap = text.substring(a.end, b.start).toLowerCase(Locale.ROOT);
                boolean joins = gap.matches("\\s*(and|to|–|—|-)\\s*");
                boolean between = joins && gap.strip().equals("and")
                        && text.substring(Math.max(0, a.start - 8), a.start).toLowerCase(Locale.ROOT).matches(".*\\bbetween\\s*$");
                // "from A to B" and "grew by A to B" are changes, not ranges: two facts
                boolean span = joins && !gap.strip().equals("and") && !(gap.strip().equals("to") && changing(text, a.start));
                if ((between || span) && a.kind == b.kind && same(a.unit, b.unit) && same(a.currency, b.currency) && a.value.compareTo(b.value) <= 0) {
                    out.add(new Found(a.start, b.end, a.kind, a.value, b.value, null, a.unit, a.currency, Math.min(a.confidence, b.confidence)));
                    i++;
                    continue;
                }
            }
            out.add(a);
        }
        // "5 to 10%": the first number has no unit of its own and borrows the second's
        List<Found> joined = new ArrayList<>();
        for (Found f : out) {
            joined.add(borrow(text, f));
        }
        return joined;
    }

    private static final Pattern BARE_BEFORE = Pattern.compile("(?<![\\d.,A-Za-z€$£])" + NUM + "\\s*(?:to|–|—|-|and)\\s*$");

    private static Found borrow(String text, Found f) {
        if (f.hi != null || f.kind == Kind.DATE || f.kind == Kind.AMOUNT && !Character.isDigit(text.charAt(f.start))) {
            return f;
        }
        String before = text.substring(Math.max(0, f.start - 24), f.start);
        Matcher m = BARE_BEFORE.matcher(before);
        if (!m.find()) {
            return f;
        }
        int start = f.start - (before.length() - m.start());
        String lead = text.substring(Math.max(0, start - 8), start).toLowerCase(Locale.ROOT);
        boolean and = m.group(0).strip().endsWith("and");
        if (and && !lead.matches(".*\\bbetween\\s*$") || m.group(0).strip().endsWith("to") && changing(text, start)) {
            return f;
        }
        BigDecimal lo = number(m.group(1), m.group(2));
        if (f.kind == Kind.AMOUNT) {
            lo = lo.multiply(scaleOf(text.substring(f.start, f.end)));
        }
        if (lo.compareTo(f.value) > 0) {
            return f;
        }
        return new Found(start, f.end, f.kind, lo, f.value, null, f.unit, f.currency, f.confidence);
    }

    private static final Pattern CHANGE = Pattern.compile("(?i)\\b(from|by|rose|rise|rises|risen|rising|fell|fall|falls|fallen|grew|grow|grows|"
            + "grown|increased?|increases|decreased?|decreases|reduced?|reduces|cut|cuts|moved?|changed?|went|up|down)\\s*$");

    /** Whether the words just before {@code at} make "A to B" a change rather than a range. */
    private static boolean changing(String text, int at) {
        return CHANGE.matcher(text.substring(Math.max(0, at - 30), at)).find();
    }

    /** The scale word a money amount was written with, as a multiplier (1 when none). */
    private static BigDecimal scaleOf(String written) {
        Matcher m = Pattern.compile("(million|billion|bn|mn|m|thousand|k)\\b").matcher(written);
        String last = null;
        while (m.find()) {
            last = m.group(1);
        }
        return last == null ? BigDecimal.ONE : scale(last);
    }

    private static boolean same(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /** Money, percentages, basis points, ratios and durations anywhere in the text. */
    private static List<Found> units(String text) {
        List<Found> out = new ArrayList<>();
        Matcher m = MONEY_BEFORE.matcher(text);
        while (m.find()) {
            String sym = m.group(1);
            boolean code = sym.matches("[A-Z]{3}");
            out.add(new Found(m.start(), m.end(), Kind.AMOUNT, scaled(number(m.group(2), m.group(3)), m.group(4)), null, null, null, currency(sym),
                    code ? 1.0 : 0.95));
        }
        m = MONEY_AFTER.matcher(text);
        while (m.find()) {
            out.add(new Found(m.start(), m.end(), Kind.AMOUNT, scaled(number(m.group(1), m.group(2)), m.group(3)), null, null, null, m.group(4), 1.0));
        }
        m = PERCENT.matcher(text);
        while (m.find()) {
            out.add(new Found(m.start(), m.end(), Kind.PERCENT, number(m.group(1), m.group(2)), null, null, "%", null, 1.0));
        }
        m = BPS.matcher(text);
        while (m.find()) {
            // a basis point is 10^-4, a unit UCUM writes as 10*-4: the value stays as written, in basis points
            out.add(new Found(m.start(), m.end(), Kind.PERCENT, number(m.group(1), m.group(2)), null, null, "10*-4", null, 1.0));
        }
        m = RATIO.matcher(text);
        while (m.find()) {
            out.add(new Found(m.start(), m.end(), Kind.RATIO, number(m.group(1), m.group(2)), null, null, "1", null, 0.9));
        }
        m = DURATION.matcher(text);
        while (m.find()) {
            out.add(new Found(m.start(), m.end(), Kind.DURATION, number(m.group(1), m.group(2)), null, null, durationUnit(m.group(3)), null, 1.0));
        }
        // one quantity where two patterns overlap: the earlier, then the longer
        out.sort(Comparator.comparingInt(Found::start).thenComparingInt(f -> -(f.end - f.start)));
        return out;
    }

    private static String durationUnit(String word) {
        String w = word.toLowerCase(Locale.ROOT);
        if (w.startsWith("business day")) {
            return "{business_day}";
        }
        if (w.startsWith("calendar day") || w.startsWith("day")) {
            return "d";
        }
        if (w.startsWith("week")) {
            return "wk";
        }
        if (w.startsWith("month")) {
            return "mo";
        }
        if (w.startsWith("year")) {
            return "a";
        }
        if (w.startsWith("hour")) {
            return "h";
        }
        return "min";
    }

    /** ISO dates and long dates ("31 December 2026", "December 31, 2026"), only real calendar dates. */
    private static List<Found> dates(String text) {
        List<Found> out = new ArrayList<>();
        Matcher m = ISO_DATE.matcher(text);
        while (m.find()) {
            LocalDate d = ymd(m.group(1), m.group(2), m.group(3));
            if (d != null) {
                out.add(new Found(m.start(), m.end(), Kind.DATE, null, null, d, null, null, 1.0));
            }
        }
        m = DAY_MONTH_YEAR.matcher(text);
        while (m.find()) {
            LocalDate d = ymd(m.group(3), String.valueOf(month(m.group(2))), m.group(1));
            if (d != null) {
                out.add(new Found(m.start(), m.end(), Kind.DATE, null, null, d, null, null, 1.0));
            }
        }
        m = MONTH_DAY_YEAR.matcher(text);
        while (m.find()) {
            LocalDate d = ymd(m.group(3), String.valueOf(month(m.group(1))), m.group(2));
            if (d != null) {
                out.add(new Found(m.start(), m.end(), Kind.DATE, null, null, d, null, null, 1.0));
            }
        }
        out.sort(Comparator.comparingInt(Found::start).thenComparingInt(f -> -(f.end - f.start)));
        return out;
    }

    private static int month(String name) {
        String n = name.toLowerCase(Locale.ROOT).substring(0, 3);
        return List.of("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec").indexOf(n) + 1;
    }

    private static LocalDate ymd(String y, String m, String d) {
        try {
            return LocalDate.of(Integer.parseInt(y), Integer.parseInt(m), Integer.parseInt(d));
        } catch (DateTimeException | NumberFormatException e) {
            return null;
        }
    }

    /** A date written as Tier 1's front matter gives it (an ISO date or instant), or null. */
    static LocalDate date(String s) {
        Matcher m = Pattern.compile("^(\\d{4})-(\\d{2})-(\\d{2})").matcher(s == null ? "" : s.strip());
        return m.find() ? ymd(m.group(1), m.group(2), m.group(3)) : null;
    }

    /**
     * The date a fact is stated as of: an as-of phrase in its paragraph ("as at 31 December 2026"), else in the nearest heading above it,
     * else the front matter's; a date that is itself the as-of phrase's has none.
     */
    private static LocalDate asOf(String text, Layout layout, Found f, List<Found> all, LocalDate documentAsOf) {
        int p = layout.paragraphOf(f.start), end = layout.paragraphEnd(f.start);
        for (Found d : all) {
            if (d.kind == Kind.DATE && d.start >= p && d.start < end && AS_OF.matcher(text.substring(Math.max(p, d.start - 12), d.start)).find()) {
                return d == f ? null : d.date;
            }
        }
        LocalDate h = layout.headingAsOf(f.start);
        return h != null ? h : documentAsOf;
    }

    /** The concept of a quantity: the nearest term before it in its sentence, else the nearest after it. */
    private static String concept(Layout layout, List<Term> terms, int start, int end) {
        int[] s = layout.sentence(start);
        Term before = null, after = null;
        for (Term t : terms) {
            if (t.start >= s[0] && t.end <= start && (before == null || t.end > before.end)) {
                before = t;
            }
            if (t.start >= end && t.end <= s[1] && (after == null || t.start < after.start)) {
                after = t;
            }
        }
        return before != null ? before.concept : after != null ? after.concept : null;
    }

    // --------------------------------------------------------------------------------------------------------------------------- tables

    private static void tables(String text, Layout layout, List<Term> terms, List<int[]> masked, List<Fact> out, LocalDate documentAsOf) {
        String[] lines = text.split("\n", -1);
        int[] offset = new int[lines.length + 1];
        for (int i = 0; i < lines.length; i++) {
            offset[i + 1] = offset[i] + lines[i].length() + 1;
        }
        int n = 0;
        for (int i = 0; i < lines.length; i++) {
            // the same tables, numbered the same way, as Tier 1's TABLE extracts
            if (i + 1 < lines.length && lines[i].contains("|") && TABLE_SEP.matcher(lines[i + 1].stripTrailing()).matches()) {
                n++;
                List<Cell> header = cells(lines[i], offset[i]);
                int j = i + 2;
                int r = 0;
                while (j < lines.length && lines[j].contains("|") && !lines[j].isBlank()) {
                    r++;
                    List<Cell> row = cells(lines[j], offset[j]);
                    for (int c = 1; c < Math.min(row.size(), header.size()); c++) {
                        Fact f = cell(text, layout, terms, header.get(c), row.getFirst(), row.get(c), n, r, c + 1, documentAsOf);
                        if (f != null) {
                            out.add(f);
                        }
                    }
                    j++;
                }
                masked.add(new int[] {offset[i], Math.min(offset[j], text.length())});
                i = j - 1;
            }
        }
    }

    /** A cell's text, stripped, and where it is in the document. */
    private record Cell(String text, int start, int end) {
    }

    private static List<Cell> cells(String line, int at) {
        List<Cell> out = new ArrayList<>();
        int i = 0, n = line.length();
        while (i < n && Character.isWhitespace(line.charAt(i))) {
            i++;
        }
        if (i < n && line.charAt(i) == '|') {
            i++;
        }
        int from = i;
        for (; i <= n; i++) {
            boolean end = i == n || line.charAt(i) == '|' && (i == 0 || line.charAt(i - 1) != '\\');
            if (end) {
                int a = from, b = i;
                while (a < b && Character.isWhitespace(line.charAt(a))) {
                    a++;
                }
                while (b > a && Character.isWhitespace(line.charAt(b - 1))) {
                    b--;
                }
                if (!(i == n && a == b && !out.isEmpty())) {           // the empty piece after a closing pipe is not a cell
                    out.add(new Cell(line.substring(a, b), at + a, at + b));
                }
                from = i + 1;
            }
        }
        return out;
    }

    private static final Pattern HEADER_CODE = Pattern.compile("(?<![A-Za-z])(" + CODES + "|€|\\$|£)(?![A-Za-z])");
    private static final Pattern HEADER_SCALE = Pattern.compile("(?i)(?<![A-Za-z])(million|billion|bn|mn|m|thousand|k|000s)(?![A-Za-z])");
    /** Columns of names and references, not measures: a year, an article or an identifier in a cell is not a quantity. */
    private static final Pattern NOT_A_MEASURE = Pattern.compile("(?i)^\\W*(year|fy|date|no\\.?|#|id|code|article|section|ref|reference|page|"
            + "version|rank|lei|isin|bic|iban|phone|zip|postcode)\\b.*");
    private static final Pattern CELL_NUMBER = Pattern.compile("^([-−]?)" + NUM + "$");

    /** One table cell as a fact, typed by what it says, else by its column header; null when it is not a quantity. */
    private static Fact cell(String text, Layout layout, List<Term> terms, Cell header, Cell label, Cell cell, int table, int row, int col,
            LocalDate documentAsOf) {
        String v = cell.text();
        if (v.isEmpty()) {
            return null;
        }
        String op = "=";
        int s = cell.start();
        String lower = v.toLowerCase(Locale.ROOT);
        for (String[] o : OPS) {
            if (lower.startsWith(o[0]) && o[0].length() < v.length() && (!Character.isLetter(o[0].charAt(0)) || !Character.isLetter(lower.charAt(o[0].length())))) {
                op = o[1];
                int k = o[0].length();
                while (k < v.length() && Character.isWhitespace(v.charAt(k))) {
                    k++;
                }
                s = cell.start() + k;
                v = v.substring(k);
                break;
            }
        }
        int e = cell.end();
        String concept = conceptOf(terms, label, header);
        String subject = "t" + table + "r" + row;
        String ref = "t=" + table + ",r=" + row + ",c=" + col;
        LocalDate asOf = layout.headingAsOf(cell.start()) != null ? layout.headingAsOf(cell.start()) : documentAsOf;
        // what the cell itself says first: a date, money, a percentage, a duration
        List<Found> own = new ArrayList<>();
        own.addAll(dates(v));
        own.addAll(units(v));
        for (Found f : own) {
            if (f.start == 0 && f.end == v.length()) {
                String o = f.kind == Kind.DATE ? "=" : op;
                return new Fact(f.kind, concept, subject, o, f.value, null, text.substring(s, e), f.date, f.unit, f.currency, asOf, s, e, ref,
                        Math.min(f.confidence, 0.95));
            }
        }
        Matcher m = CELL_NUMBER.matcher(v);
        if (!m.matches() || NOT_A_MEASURE.matcher(header.text()).matches()) {
            return null;
        }
        BigDecimal value = number(m.group(2), m.group(3));
        if (!m.group(1).isEmpty()) {
            value = value.negate();
        }
        String h = header.text();
        String hl = h.toLowerCase(Locale.ROOT);
        Matcher code = HEADER_CODE.matcher(h);
        if (code.find()) {
            Matcher sc = HEADER_SCALE.matcher(h.substring(code.end()));
            String scaleWord = sc.find() ? sc.group(1).toLowerCase(Locale.ROOT) : null;
            BigDecimal amount = "000s".equals(scaleWord) ? value.multiply(BigDecimal.valueOf(1000)) : scaled(value, scaleWord);
            return new Fact(Kind.AMOUNT, concept, subject, op, amount, null, text.substring(s, e), null, null, currency(code.group(1)), asOf, s, e, ref, 0.9);
        }
        if (hl.contains("%") || hl.contains("per cent") || hl.contains("percent")) {
            return new Fact(Kind.PERCENT, concept, subject, op, value, null, text.substring(s, e), null, "%", null, asOf, s, e, ref, 0.9);
        }
        if (hl.matches(".*\\b(bps|bp|basis points?)\\b.*")) {
            return new Fact(Kind.PERCENT, concept, subject, op, value, null, text.substring(s, e), null, "10*-4", null, asOf, s, e, ref, 0.9);
        }
        Matcher d = Pattern.compile("\\b(business days?|calendar days?|days?|weeks?|months?|years?|hours?|minutes?)\\b").matcher(hl);
        if (d.find()) {
            return new Fact(Kind.DURATION, concept, subject, op, value, null, text.substring(s, e), null, durationUnit(d.group(1)), null, asOf, s, e, ref, 0.9);
        }
        boolean whole = m.group(3) == null;
        return new Fact(whole ? Kind.COUNT : Kind.QUANTITY, concept, subject, op, value, null, text.substring(s, e), null, null, null, asOf, s, e, ref,
                0.8);
    }

    /** A cell's concept: a term in its row's label, else in its column header, else the predicate the header names. */
    private static String conceptOf(List<Term> terms, Cell label, Cell header) {
        for (Cell c : List.of(label, header)) {
            for (Term t : terms) {
                if (t.start >= c.start() && t.end <= c.end()) {
                    return t.concept;
                }
            }
        }
        String slug = header.text().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        return slug.isEmpty() ? null : "urn:suci:column:" + slug;
    }

    // -------------------------------------------------------------------------------------------------------------------------- numbers

    private static BigDecimal number(String whole, String fraction) {
        return new BigDecimal(whole.replace(",", "") + (fraction == null ? "" : fraction));
    }

    private static BigDecimal scale(String word) {
        return switch (word.toLowerCase(Locale.ROOT)) {
            case "billion", "bn" -> BigDecimal.valueOf(1_000_000_000L);
            case "million", "mn", "m" -> BigDecimal.valueOf(1_000_000L);
            default -> BigDecimal.valueOf(1_000L);
        };
    }

    private static BigDecimal scaled(BigDecimal v, String word) {
        return word == null ? v : v.multiply(scale(word));
    }

    private static String currency(String symbol) {
        return switch (symbol) {
            case "€" -> "EUR";
            case "£" -> "GBP";
            case "$", "US$" -> "USD";
            case "C$" -> "CAD";
            default -> symbol.toUpperCase(Locale.ROOT);
        };
    }

    /** The plain form of a value, as facts store and hash it: no exponent, no trailing zeros. */
    public static String plain(BigDecimal v) {
        return v == null ? null : v.stripTrailingZeros().toPlainString();
    }

    /** For tests and the golden set: the facts as one line each. */
    static String describe(Fact f) {
        return f.kind() + " " + f.op() + " " + plain(f.value()) + (f.valueHi() == null ? "" : ".." + plain(f.valueHi()))
                + (f.valueDate() == null ? "" : " " + f.valueDate()) + (f.unitUcum() == null ? "" : " [" + f.unitUcum() + "]")
                + (f.currency() == null ? "" : " " + f.currency()) + " '" + f.valueText() + "'";
    }
}
