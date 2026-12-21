// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.extract;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Tier 1 extraction (F-EXT-01): deterministic, no model, no network. From a text document (Markdown, plain text, CSV, JSON, YAML): its
 * front matter, its Markdown tables, identifiers whose check digits hold, dictionary terms (Aho-Corasick) and money amounts. The same
 * document always gives the same result, in the same order (FR-05: Tier 1 is bit-identical on re-run). Other formats (PDF, Office) wait
 * for their text from Tier 2; they are reported as skipped, never guessed at. Thread-safe.
 */
public final class Tier1 {

    /** This extractor's version, named in the provenance of every Edition graph it fed (urn:suci:software:tier1/<version>). */
    public static final String VERSION = "1";
    public static final String DEFAULT_CONTROL_IDS = "\\b(?:CTRL|CTL|KC)-\\d{2,6}\\b";

    /** What Tier 1 found, and what it could not read. */
    public record Result(List<Extract> extracts, List<String> warnings, boolean skipped) {
    }

    private static final Pattern TABLE_SEP = Pattern.compile("^\\s*\\|?\\s*:?-{3,}:?\\s*(\\|\\s*:?-{3,}:?\\s*)*\\|?\\s*$");
    private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s+(.+?)\\s*#*\\s*$");
    private static final String NUM = "(\\d{1,3}(?:[,\\u00a0 ]\\d{3})+|\\d+)(\\.\\d+)?";
    private static final String SCALE = "(?:\\s*(million|billion|bn|mn|m|thousand|k)\\b)?";
    private static final Pattern AMOUNT_BEFORE = Pattern.compile("(?<![A-Za-z])(EUR|USD|CAD|GBP|CHF|JPY|C\\$|US\\$|€|\\$|£)\\s?" + NUM + SCALE,
            Pattern.CASE_INSENSITIVE);
    private static final Pattern AMOUNT_AFTER = Pattern.compile("(?<![\\d.,])" + NUM + SCALE + "\\s?(EUR|USD|CAD|GBP|CHF|JPY)\\b");

    private final Identifiers identifiers;
    private final List<String[]> dictionary;       // term, concept
    private final AhoCorasick terms;

    public Tier1(Pattern controlIds, List<String[]> dictionary) {
        this.identifiers = new Identifiers(controlIds);
        this.dictionary = List.copyOf(dictionary);
        this.terms = new AhoCorasick(dictionary.stream().map(t -> t[0]).toList());
    }

    /** With the built-in banking dictionary and control-id pattern, plus the terms of {@code extraTerms} (a tab-separated file) if given. */
    public static Tier1 standard(String controlIds, Path extraTerms) {
        List<String[]> dict = new ArrayList<>();
        try (InputStream in = Tier1.class.getResourceAsStream("/dock/terms.tsv")) {
            dict.addAll(readTerms(new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).lines().toList()));
            if (extraTerms != null) {
                dict.addAll(readTerms(Files.readAllLines(extraTerms, StandardCharsets.UTF_8)));
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read the term dictionary: " + e.getMessage(), e);
        }
        return new Tier1(Pattern.compile(controlIds == null || controlIds.isBlank() ? DEFAULT_CONTROL_IDS : controlIds), dict);
    }

    static List<String[]> readTerms(List<String> lines) {
        List<String[]> out = new ArrayList<>();
        for (String line : lines) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] p = line.split("\t");
            if (p.length >= 2 && !p[0].isBlank()) {
                out.add(new String[] {p[0].strip(), p[1].strip()});
            }
        }
        return out;
    }

    public int dictionarySize() {
        return dictionary.size();
    }

    /** Whether Tier 1 reads this content type. */
    public static boolean reads(String contentType) {
        String t = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT).split(";")[0].strip();
        return t.startsWith("text/") || t.equals("application/json") || t.equals("application/yaml") || t.equals("application/x-yaml")
                || t.equals("application/markdown");
    }

    public Result extract(byte[] document, String contentType) {
        if (!reads(contentType)) {
            return new Result(List.of(), List.of("Tier 1 reads text documents; " + (contentType == null ? "this one has no type" : contentType)
                    + " waits for its text from Tier 2"), true);
        }
        Optional<String> text = text(document);
        return text.isEmpty() ? new Result(List.of(), List.of("the document is not UTF-8 text"), true) : extract(text.get());
    }

    /** The text every tier and the index read, with the offsets their spans use; empty when the document is not UTF-8. */
    public static Optional<String> text(byte[] document) {
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(document)).toString();
        } catch (CharacterCodingException e) {
            return Optional.empty();
        }
        if (text.startsWith("﻿")) {
            text = " " + text.substring(1);                          // keep offsets: the mark becomes a space
        }
        return Optional.of(text);
    }

    public Result extract(String text) {
        List<Extract> out = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        frontMatter(text, out, warnings);
        tables(text, out);
        out.addAll(identifiers.find(text));
        for (AhoCorasick.Match m : terms.find(text)) {
            String[] t = dictionary.get(m.entry());
            out.add(new Extract(Extract.Kind.TERM, t[1], text.substring(m.start(), m.end()), m.start(), m.end()));
        }
        amounts(text, out);
        out.sort(Comparator.comparingInt(Extract::start).thenComparing(e -> e.kind().ordinal()).thenComparing(Extract::label));
        return new Result(List.copyOf(out), List.copyOf(warnings), false);
    }

    private static void frontMatter(String text, List<Extract> out, List<String> warnings) {
        if (!(text.startsWith("---\n") || text.startsWith("---\r\n"))) {
            return;
        }
        Matcher end = Pattern.compile("(?m)^(?:---|\\.\\.\\.)\\s*$").matcher(text);
        if (!end.find(3)) {
            warnings.add("the front matter is not closed (no second ---)");
            return;
        }
        Object doc;
        try {
            doc = new Yaml(new SafeConstructor(new LoaderOptions())).load(text.substring(text.indexOf('\n') + 1, end.start()));
        } catch (RuntimeException e) {
            warnings.add("the front matter is not valid YAML: " + e.getMessage().lines().findFirst().orElse(""));
            return;
        }
        if (doc instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                out.add(new Extract(Extract.Kind.FRONTMATTER, String.valueOf(e.getKey()), plain(e.getValue()), 0, end.end()));
            }
        } else if (doc != null) {
            warnings.add("the front matter is not a mapping of keys");
        }
    }

    /** YAML values as plain JSON: dates and other scalars as strings, so the result never depends on the time zone or the Java type. */
    private static Object plain(Object v) {
        if (v == null || v instanceof String || v instanceof Boolean || v instanceof Integer || v instanceof Long) {
            return v;
        }
        if (v instanceof java.util.Date d) {
            return d.toInstant().toString();
        }
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> o = new LinkedHashMap<>();
            m.forEach((k, x) -> o.put(String.valueOf(k), plain(x)));
            return o;
        }
        if (v instanceof List<?> l) {
            return l.stream().map(Tier1::plain).toList();
        }
        return String.valueOf(v);
    }

    private static void tables(String text, List<Extract> out) {
        String[] lines = text.split("\n", -1);
        int[] offset = new int[lines.length + 1];
        for (int i = 0; i < lines.length; i++) {
            offset[i + 1] = offset[i] + lines[i].length() + 1;
        }
        String heading = null;
        int n = 0;
        for (int i = 0; i < lines.length; i++) {
            Matcher h = HEADING.matcher(lines[i].stripTrailing());
            if (h.matches()) {
                heading = h.group(1);
            }
            if (i + 1 < lines.length && lines[i].contains("|") && TABLE_SEP.matcher(lines[i + 1].stripTrailing()).matches()) {
                List<String> columns = cells(lines[i]);
                List<List<String>> rows = new ArrayList<>();
                int j = i + 2;
                while (j < lines.length && lines[j].contains("|") && !lines[j].isBlank()) {
                    List<String> r = cells(lines[j]);
                    while (r.size() < columns.size()) {
                        r.add("");
                    }
                    rows.add(r.subList(0, Math.max(columns.size(), 0)));
                    j++;
                }
                n++;
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("columns", columns);
                v.put("rows", rows);
                out.add(new Extract(Extract.Kind.TABLE, heading == null ? "table " + n : heading, v, offset[i], Math.min(offset[j], text.length())));
                i = j - 1;
            }
        }
    }

    private static List<String> cells(String line) {
        String s = line.strip();
        if (s.startsWith("|")) {
            s = s.substring(1);
        }
        if (s.endsWith("|") && !s.endsWith("\\|")) {
            s = s.substring(0, s.length() - 1);
        }
        List<String> out = new ArrayList<>();
        for (String c : s.split("(?<!\\\\)\\|", -1)) {
            out.add(c.strip().replace("\\|", "|"));
        }
        return out;
    }

    private static void amounts(String text, List<Extract> out) {
        List<int[]> taken = new ArrayList<>();
        Matcher m = AMOUNT_BEFORE.matcher(text);
        while (m.find()) {
            add(out, taken, currency(m.group(1)), m.group(2), m.group(3), m.group(4), m.start(), m.end());
        }
        m = AMOUNT_AFTER.matcher(text);
        while (m.find()) {
            add(out, taken, m.group(4).toUpperCase(Locale.ROOT), m.group(1), m.group(2), m.group(3), m.start(), m.end());
        }
    }

    private static void add(List<Extract> out, List<int[]> taken, String currency, String whole, String fraction, String scale, int start, int end) {
        for (int[] t : taken) {
            if (start < t[1] && t[0] < end) {
                return;
            }
        }
        BigDecimal v = new BigDecimal(whole.replaceAll("[,\\u00a0 ]", "") + (fraction == null ? "" : fraction));
        if (scale != null) {
            v = v.multiply(switch (scale.toLowerCase(Locale.ROOT)) {
                case "billion", "bn" -> BigDecimal.valueOf(1_000_000_000L);
                case "million", "mn", "m" -> BigDecimal.valueOf(1_000_000L);
                default -> BigDecimal.valueOf(1_000L);
            });
        }
        taken.add(new int[] {start, end});
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("amount", v.stripTrailingZeros().toPlainString());
        value.put("currency", currency);
        out.add(new Extract(Extract.Kind.AMOUNT, currency, value, start, end));
    }

    private static String currency(String symbol) {
        return switch (symbol.toUpperCase(Locale.ROOT)) {
            case "€" -> "EUR";
            case "£" -> "GBP";
            case "$", "US$" -> "USD";
            case "C$" -> "CAD";
            default -> symbol.toUpperCase(Locale.ROOT);
        };
    }
}
