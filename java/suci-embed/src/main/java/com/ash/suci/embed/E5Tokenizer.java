// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The tokenizer of multilingual-e5-small (XLM-RoBERTa's SentencePiece Unigram), written in Java from the format of its {@code tokenizer.json}
 * so that the server needs no native library for it. It does what that file says, in the same order as the Rust tokenizer the worker uses:
 * the special tokens are split off the raw text; each other part is normalised by the {@code Precompiled} character map (applied per grapheme)
 * and {@code " {2,}" -> " "}, split by {@code Metaspace} (spaces become {@code ▁}, one is put in front, a piece starts at each {@code ▁}),
 * and cut into pieces by Viterbi over the Unigram vocabulary, unknown characters scored {@code min - 10} and runs of them fused into one
 * {@code <unk>}; then truncated to {@code maxTokens - 2} and wrapped in {@code <s> … </s>}. Parity with the worker is shown by token ids
 * equal on fixed fixtures (E5TokenizerTest), not assumed. Immutable and thread-safe.
 */
public final class E5Tokenizer {

    /** The token ids of a text, and whether the text was longer than {@code maxTokens}. */
    public record Encoding(long[] ids, boolean truncated) {
    }

    private static final double UNK_PENALTY = 10.0;
    private static final Pattern SPACES = Pattern.compile(" {2,}");

    private final Map<String, Integer> ids;
    private final double[] scores;
    private final int maxPieceChars;
    private final int unkId, bosId, eosId;
    private final double unkScore;
    private final Precompiled precompiled;
    private final String[] specials;
    private final int[] specialIds;
    private final int maxTokens;

    private E5Tokenizer(JsonNode root, int maxTokens) {
        JsonNode model = root.path("model");
        if (!"Unigram".equals(model.path("type").asText())) {
            throw new IllegalArgumentException("the tokenizer is not a Unigram model");
        }
        JsonNode vocab = model.path("vocab");
        ids = new HashMap<>(vocab.size() * 2);
        scores = new double[vocab.size()];
        double min = Double.POSITIVE_INFINITY;
        int longest = 1;
        for (int i = 0; i < vocab.size(); i++) {
            String piece = vocab.get(i).get(0).asText();
            double score = vocab.get(i).get(1).asDouble();
            ids.putIfAbsent(piece, i);
            scores[i] = score;
            min = Math.min(min, score);
            longest = Math.max(longest, piece.length());
        }
        maxPieceChars = longest;
        unkScore = min - UNK_PENALTY;
        unkId = model.path("unk_id").asInt();
        JsonNode normalizers = root.path("normalizer").path("normalizers");
        Precompiled pc = null;
        for (JsonNode n : normalizers) {
            switch (n.path("type").asText()) {
                case "Precompiled" -> pc = new Precompiled(Base64.getDecoder().decode(n.path("precompiled_charsmap").asText()));
                case "Replace" -> {
                    if (!" {2,}".equals(n.path("pattern").path("Regex").asText()) || !" ".equals(n.path("content").asText())) {
                        throw new IllegalArgumentException("the tokenizer has a Replace normaliser this class does not know");
                    }
                }
                default -> throw new IllegalArgumentException("the tokenizer has a normaliser this class does not know: " + n.path("type").asText());
            }
        }
        if (pc == null || !"Metaspace".equals(root.path("pre_tokenizer").path("type").asText())
                || !"▁".equals(root.path("pre_tokenizer").path("replacement").asText())) {
            throw new IllegalArgumentException("the tokenizer is not the Precompiled and Metaspace one this class reads");
        }
        precompiled = pc;
        List<String> sp = new ArrayList<>();
        List<Integer> spId = new ArrayList<>();
        for (JsonNode t : root.path("added_tokens")) {
            if (t.path("normalized").asBoolean() || t.path("lstrip").asBoolean() || t.path("rstrip").asBoolean() || t.path("single_word").asBoolean()) {
                throw new IllegalArgumentException("the tokenizer has an added token this class does not handle: " + t.path("content").asText());
            }
            sp.add(t.path("content").asText());
            spId.add(t.path("id").asInt());
        }
        specials = sp.toArray(String[]::new);
        specialIds = spId.stream().mapToInt(Integer::intValue).toArray();
        bosId = ids.get("<s>");
        eosId = ids.get("</s>");
        this.maxTokens = maxTokens;
    }

    /** Reads {@code tokenizer.json}; texts longer than {@code maxTokens} (with {@code <s>} and {@code </s>}) are cut. */
    public static E5Tokenizer load(Path tokenizerJson, int maxTokens) throws IOException {
        return new E5Tokenizer(new ObjectMapper().readTree(Files.readAllBytes(tokenizerJson)), maxTokens);
    }

    public Encoding encode(String text) {
        List<Integer> out = new ArrayList<>();
        int from = 0;
        while (from <= text.length()) {
            // leftmost, then longest, special token
            int at = -1, which = -1;
            for (int s = 0; s < specials.length; s++) {
                int i = text.indexOf(specials[s], from);
                if (i >= 0 && (at < 0 || i < at || i == at && specials[s].length() > specials[which].length())) {
                    at = i;
                    which = s;
                }
            }
            String part = text.substring(from, at < 0 ? text.length() : at);
            if (!part.isEmpty()) {
                model(part, out);
            }
            if (at < 0) {
                break;
            }
            out.add(specialIds[which]);
            from = at + specials[which].length();
        }
        boolean truncated = out.size() > maxTokens - 2;
        int n = Math.min(out.size(), maxTokens - 2);
        long[] r = new long[n + 2];
        r[0] = bosId;
        for (int i = 0; i < n; i++) {
            r[i + 1] = out.get(i);
        }
        r[n + 1] = eosId;
        return new Encoding(r, truncated);
    }

    /** Normalise, split at {@code ▁}, and run Unigram on each piece. */
    private void model(String part, List<Integer> out) {
        String norm = SPACES.matcher(precompiled.normalize(part)).replaceAll(" ");
        if (norm.isEmpty()) {
            return;
        }
        String s = norm.replace(' ', '▁');
        if (s.charAt(0) != '▁') {
            s = "▁" + s;
        }
        // MergedWithNext: each ▁ begins a new piece
        int start = 0;
        for (int i = 1; i <= s.length(); i++) {
            if (i == s.length() || s.charAt(i) == '▁') {
                unigram(s.substring(start, i), out);
                start = i;
            }
        }
    }

    /** The best segmentation of one pre-token, as the Rust {@code encode_optimized} finds it (the first of equal scores is kept). */
    private void unigram(String s, List<Integer> out) {
        int len = s.length();
        double[] best = new double[len + 1];
        int[] startOf = new int[len + 1];
        int[] idOf = new int[len + 1];
        java.util.Arrays.fill(startOf, -1);
        int pos = 0;
        while (pos < len) {
            double till = best[pos];
            int mblen = Character.charCount(s.codePointAt(pos));
            boolean single = false;
            int end = pos;
            for (int chars = 0; chars < maxPieceChars && end < len;) {
                int cl = Character.charCount(s.codePointAt(end));
                end += cl;
                chars += cl;
                Integer id = ids.get(s.substring(pos, end));
                if (id != null) {
                    double cand = scores[id] + till;
                    if (startOf[end] < 0 || cand > best[end]) {
                        best[end] = cand;
                        startOf[end] = pos;
                        idOf[end] = id;
                    }
                    if (end - pos == mblen) {
                        single = true;
                    }
                }
            }
            if (!single) {
                int e = pos + mblen;
                double cand = unkScore + till;
                if (startOf[e] < 0 || cand > best[e]) {
                    best[e] = cand;
                    startOf[e] = pos;
                    idOf[e] = unkId;
                }
            }
            pos += mblen;
        }
        // back from the end; runs of unknown characters become one token, looked up by its text as the Rust model does
        List<String> pieces = new ArrayList<>();
        StringBuilder unk = new StringBuilder();
        int end = len;
        List<String> unkRun = new ArrayList<>();
        while (end > 0) {
            int st = startOf[end];
            if (idOf[end] == unkId) {
                unkRun.add(s.substring(st, end));
            } else {
                if (!unkRun.isEmpty()) {
                    pieces.add(concatReversed(unkRun, unk));
                    unkRun.clear();
                }
                pieces.add(s.substring(st, end));
            }
            end = st;
        }
        if (!unkRun.isEmpty()) {
            pieces.add(concatReversed(unkRun, unk));
        }
        for (int i = pieces.size() - 1; i >= 0; i--) {
            out.add(ids.getOrDefault(pieces.get(i), unkId));
        }
    }

    private static String concatReversed(List<String> run, StringBuilder sb) {
        sb.setLength(0);
        for (int i = run.size() - 1; i >= 0; i--) {
            sb.append(run.get(i));
        }
        return sb.toString();
    }

    /**
     * SentencePiece's precompiled character map: a double-array trie (darts-clone) over UTF-8 bytes whose values point into a block of
     * NUL-terminated replacement strings. A grapheme shorter than 6 bytes is looked up whole first; otherwise, or when it has no entry, each
     * of its characters is looked up on its own. The first (shortest) prefix found gives the replacement, as in the Rust {@code Precompiled}.
     */
    static final class Precompiled {
        private final int[] array;
        private final byte[] normalized;

        Precompiled(byte[] blob) {
            ByteBuffer b = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN);
            int trieSize = b.getInt();
            array = new int[trieSize / 4];
            for (int i = 0; i < array.length; i++) {
                array[i] = b.getInt();
            }
            normalized = java.util.Arrays.copyOfRange(blob, 4 + trieSize, blob.length);
        }

        String normalize(String text) {
            StringBuilder out = new StringBuilder(text.length() + 8);
            BreakIterator graphemes = BreakIterator.getCharacterInstance(Locale.ROOT);
            graphemes.setText(text);
            for (int start = graphemes.first(), end = graphemes.next(); end != BreakIterator.DONE; start = end, end = graphemes.next()) {
                String g = text.substring(start, end);
                byte[] gb = g.getBytes(StandardCharsets.UTF_8);
                if (gb.length < 6) {
                    String t = transform(gb);
                    if (t != null) {
                        out.append(t);
                        continue;
                    }
                }
                for (int i = 0; i < g.length();) {
                    int cp = g.codePointAt(i);
                    String c = new String(Character.toChars(cp));
                    String t = transform(c.getBytes(StandardCharsets.UTF_8));
                    out.append(t != null ? t : c);
                    i += Character.charCount(cp);
                }
            }
            return out.toString();
        }

        /** The replacement of the first prefix of {@code key} in the trie, or null. */
        private String transform(byte[] key) {
            int node = 0;
            int unit = array[node];
            node ^= offset(unit);
            for (byte kb : key) {
                int c = kb & 0xFF;
                if (c == 0) {
                    break;
                }
                node ^= c;
                unit = array[node];
                if (label(unit) != c) {
                    return null;
                }
                node ^= offset(unit);
                if (hasLeaf(unit)) {
                    int index = value(array[node]);
                    int end = index;
                    while (end < normalized.length && normalized[end] != 0) {
                        end++;
                    }
                    return new String(normalized, index, end - index, StandardCharsets.UTF_8);
                }
            }
            return null;
        }

        private static boolean hasLeaf(int unit) {
            return ((unit >>> 8) & 1) == 1;
        }

        private static int value(int unit) {
            return unit & 0x7FFFFFFF;
        }

        private static int label(int unit) {
            return unit & (0x80000000 | 0xFF);
        }

        private static int offset(int unit) {
            return (unit >>> 10) << ((unit & (1 << 9)) >>> 6);
        }
    }
}
