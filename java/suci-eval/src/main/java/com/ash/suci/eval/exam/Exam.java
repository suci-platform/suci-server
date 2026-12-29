// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.exam;

import com.ash.suci.llm.Hashes;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * One Library Exam (S12, section 3), read from YAML in {@code suci-eval/exams/}: an id, a version, a kind, the corpus lock it runs on, its
 * items and its thresholds. {@link #sha256()} is the hash of the exam as parsed (canonical JSON), so a report names exactly what was asked.
 *
 * <p>Items by kind: T1_EXTRACT and T2_EXTRACT give gold spans per corpus file ({@code label}, {@code start}, {@code end} and the
 * {@code text} they cover, checked on load); T3_EXTRACT gives the quantities a passage states, per language; SEARCH gives a query and the
 * documents that answer it; LEAKAGE gives queries only. A threshold is {@code metric: {min: x}} or {@code {max: x}}.
 */
public record Exam(String id, String version, ExamKind kind, String title, String corpusLock, List<String> labels, int k, List<Threshold> thresholds,
        List<SpanItem> spanItems, List<Tier3Item> tier3Items, List<SearchItem> searchItems, String sha256) {

    private static final Pattern ID = Pattern.compile("^[a-z0-9][a-z0-9-]{0,63}$");

    public record Gold(String label, int start, int end, String text) {
    }

    public record SpanItem(String file, List<Gold> spans) {
    }

    /** A quantity a passage states: the words that name its subject (any one), the comparison and the value as written. */
    public record Fact(List<String> subject, String op, String value) {
    }

    public record Tier3Item(String id, String lang, String file, List<Fact> facts) {
    }

    /** {@code under}: a document prefix ({@code <wing>} or {@code <wing>/<stack>}) the search is narrowed to; {@code validAt}: ISO instant. */
    public record SearchItem(String id, String query, String under, String validAt, List<String> expect) {
    }

    public record Threshold(String metric, boolean min, double bound) {
        public boolean met(Double value) {
            return value != null && !value.isNaN() && (min ? value >= bound : value <= bound);
        }

        public String text() {
            return metric + (min ? " >= " : " <= ") + bound;
        }
    }

    /** The packaged exam {@code id} ({@code /exams/<id>.yaml}). */
    public static Exam load(Corpus.Source source, String id) {
        if (!ID.matcher(id).matches()) {
            throw new IllegalArgumentException("There is no exam " + id + ".");
        }
        byte[] yaml;
        try {
            yaml = source.read(id + ".yaml");
        } catch (IOException e) {
            throw new IllegalArgumentException("There is no exam " + id + ".", e);
        }
        Exam e = parse(new String(yaml, StandardCharsets.UTF_8));
        if (!e.id().equals(id)) {
            throw new IllegalArgumentException("The exam file " + id + ".yaml has the id " + e.id() + ".");
        }
        return e;
    }

    /** The ids of the packaged exams, from {@code exams.txt}. */
    public static List<String> packaged(Corpus.Source source) {
        try {
            return new String(source.read("exams.txt"), StandardCharsets.UTF_8).lines().map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("#"))
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    @SuppressWarnings("unchecked")
    public static Exam parse(String yaml) {
        Object doc;
        try {
            doc = new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("The exam is not valid YAML.");
        }
        if (!(doc instanceof Map<?, ?> m)) {
            throw new IllegalArgumentException("The exam is not a mapping of keys.");
        }
        Map<String, Object> root = (Map<String, Object>) m;
        String id = text(root, "id");
        if (!ID.matcher(id).matches()) {
            throw new IllegalArgumentException("An exam id is lower-case letters, digits and '-'.");
        }
        ExamKind kind;
        try {
            kind = ExamKind.valueOf(text(root, "kind"));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("The exam " + id + " has no kind of T1_EXTRACT, T2_EXTRACT, T3_EXTRACT, SEARCH or LEAKAGE.");
        }
        List<Threshold> thresholds = new ArrayList<>();
        if (root.get("thresholds") instanceof Map<?, ?> t) {
            for (Map.Entry<?, ?> e : t.entrySet()) {
                if (!(e.getValue() instanceof Map<?, ?> b) || b.size() != 1 || !(b.containsKey("min") || b.containsKey("max"))
                        || !(b.values().iterator().next() instanceof Number n)) {
                    throw new IllegalArgumentException("The exam " + id + " gives the threshold " + e.getKey() + " as {min: x} or {max: x}.");
                }
                thresholds.add(new Threshold(String.valueOf(e.getKey()), b.containsKey("min"), n.doubleValue()));
            }
        }
        List<String> labels = root.get("labels") instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of();
        int k = root.get("k") instanceof Number n ? n.intValue() : 10;
        List<SpanItem> spans = new ArrayList<>();
        List<Tier3Item> t3 = new ArrayList<>();
        List<SearchItem> search = new ArrayList<>();
        Set<String> ids = new LinkedHashSet<>();
        Object items = root.get("items");
        if (!(items instanceof List<?> list) || list.isEmpty()) {
            throw new IllegalArgumentException("The exam " + id + " has no items.");
        }
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> im)) {
                throw new IllegalArgumentException("An item of the exam " + id + " is not a mapping of keys.");
            }
            Map<String, Object> item = (Map<String, Object>) im;
            switch (kind) {
                case T1_EXTRACT, T2_EXTRACT -> {
                    List<Gold> gold = new ArrayList<>();
                    for (Object g : list(item, "spans")) {
                        Map<String, Object> gm = (Map<String, Object>) g;
                        gold.add(new Gold(text(gm, "label"), number(gm, "start"), number(gm, "end"), optional(gm, "text")));
                    }
                    spans.add(new SpanItem(text(item, "file"), List.copyOf(gold)));
                    if (!ids.add(text(item, "file"))) {
                        throw new IllegalArgumentException("The exam " + id + " names the file " + item.get("file") + " twice.");
                    }
                }
                case T3_EXTRACT -> {
                    List<Fact> facts = new ArrayList<>();
                    for (Object f : list(item, "facts")) {
                        Map<String, Object> fm = (Map<String, Object>) f;
                        facts.add(new Fact(list(fm, "subject").stream().map(String::valueOf).toList(), text(fm, "op"), text(fm, "value")));
                    }
                    String lang = text(item, "lang").toLowerCase(Locale.ROOT);
                    t3.add(new Tier3Item(text(item, "id"), lang, text(item, "file"), List.copyOf(facts)));
                    unique(ids, text(item, "id"), id);
                }
                case SEARCH, LEAKAGE -> {
                    List<String> expect = item.get("expect") == null ? List.of() : list(item, "expect").stream().map(String::valueOf).toList();
                    if (kind == ExamKind.SEARCH && expect.isEmpty()) {
                        throw new IllegalArgumentException("The search item " + item.get("id") + " of the exam " + id + " expects no document.");
                    }
                    search.add(new SearchItem(text(item, "id"), text(item, "query"), optional(item, "under"), optional(item, "validAt"), expect));
                    unique(ids, text(item, "id"), id);
                }
            }
        }
        String canonical = Hashes.canonical(root);
        return new Exam(id, text(root, "version"), kind, optional(root, "title"), text(root, "corpus"), labels, k, List.copyOf(thresholds), List.copyOf(spans),
                List.copyOf(t3), List.copyOf(search), Hashes.sha256(canonical));
    }

    /** Checks the exam against its corpus: every file it names is pinned, and every gold span covers the text it says. */
    public void check(Corpus corpus) {
        for (SpanItem s : spanItems) {
            String text = corpus.text(s.file());
            for (Gold g : s.spans()) {
                if (g.start() < 0 || g.end() <= g.start() || g.end() > text.length()) {
                    throw new IllegalArgumentException("The exam " + id + " has a span outside " + s.file() + ".");
                }
                if (g.text() != null && !g.text().equals(text.substring(g.start(), g.end()))) {
                    throw new IllegalArgumentException("A gold span of " + s.file() + " does not cover the text the exam gives for it.");
                }
            }
        }
        for (Tier3Item t : tier3Items) {
            corpus.bytes(t.file());
        }
    }

    /** Every corpus file this exam reads (for SEARCH and LEAKAGE: the whole corpus, which the exam Library holds). */
    public List<String> files(Corpus corpus) {
        return switch (kind) {
            case T1_EXTRACT, T2_EXTRACT -> spanItems.stream().map(SpanItem::file).toList();
            case T3_EXTRACT -> tier3Items.stream().map(Tier3Item::file).toList();
            case SEARCH, LEAKAGE -> List.copyOf(corpus.files().keySet());
        };
    }

    /** The languages of a Tier 3 exam, in order of first appearance. */
    public List<String> languages() {
        return tier3Items.stream().map(Tier3Item::lang).distinct().toList();
    }

    public Map<String, Object> summary() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("version", version);
        m.put("kind", kind.name());
        m.put("title", title);
        m.put("sha256", sha256);
        m.put("items", spanItems.size() + tier3Items.size() + searchItems.size());
        return m;
    }

    private static void unique(Set<String> ids, String itemId, String exam) {
        if (!ids.add(itemId)) {
            throw new IllegalArgumentException("The exam " + exam + " has the item " + itemId + " twice.");
        }
    }

    private static String text(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (v == null || String.valueOf(v).isBlank()) {
            throw new IllegalArgumentException("The exam has no " + key + " where one is needed.");
        }
        return String.valueOf(v);
    }

    private static String optional(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private static int number(Map<String, Object> m, String key) {
        if (!(m.get(key) instanceof Integer i)) {
            throw new IllegalArgumentException("The exam gives " + key + " as a whole number.");
        }
        return i;
    }

    private static List<?> list(Map<String, Object> m, String key) {
        if (!(m.get(key) instanceof List<?> l)) {
            throw new IllegalArgumentException("The exam gives " + key + " as a list.");
        }
        return l;
    }
}
