// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.exam;

import java.time.Instant;
import java.util.List;

/** What an exam asks: the extractor, model or search under test. The server and the CLI each supply their own. */
public final class Subjects {

    private Subjects() {
    }

    /** A span found: {@code label} is the extract's kind and label ({@code AMOUNT:EUR}, {@code ENTITY:person}). */
    public record Span(String label, int start, int end) {
    }

    /** Tier 1 or Tier 2 over one corpus file. Must be safe to call from several threads at once. */
    public interface SpanExtractor {
        List<Span> extract(String file, String text) throws Exception;

        /** What runs (the rule pack version, the worker's model), for the report. */
        String describe();
    }

    /** One item a model gave and the gateway's checks kept: its value as written, its comparison, its concept and its span. */
    public record Item(String value, String op, String concept, String span) {
    }

    /**
     * What the model answered for one passage. {@code invalid}: the answer failed its schema; {@code failed}: the provider did not answer
     * (one sentence, never quoting the passage); {@code dropped}: items whose span is not in the passage, or whose value is not in its span;
     * {@code raw}: the model's text as received (kept so saved answers can be checked again).
     */
    public record Answer(List<Item> items, int dropped, boolean invalid, String failed, String raw) {
        public Answer(List<Item> items, int dropped, boolean invalid, String failed) {
            this(items, dropped, invalid, failed, null);
        }

        public static Answer failure(String sentence) {
            return new Answer(List.of(), 0, false, sentence, null);
        }
    }

    /** Tier 3 over one passage, through the same checks as the gateway (schema, then span grounding). */
    public interface Tier3Reader {
        /** @param lang the passage's language (ISO 639-1); it decides how numbers in spans are read */
        Answer read(String passage, String lang);

        /** The provider and model digest, for the report. */
        String describe();
    }

    /** The model's text for one Librarian question ({@code raw}), or one sentence saying why there is none ({@code failed}). */
    public record Reply(String raw, String failed) {
        public static Reply failure(String sentence) {
            return new Reply(null, sentence);
        }
    }

    /** The Librarian's model under test (S14): asked as the gateway asks it, with the passages between delimiters tagged {@code tag}. */
    public interface AnswerReader {
        Reply ask(String question, List<String> passages, String tag);

        /** The SHA-256 of the template asked with (null: no template). */
        default String promptSha256() {
            return null;
        }

        /** The cap on an answer's tokens (0: none). */
        default int answerTokens() {
            return 0;
        }

        /** The provider and model digest, for the report. */
        String describe();
    }

    /** Who asks a search question: the exam's own reader (READ on the whole exam Library) or one who must see nothing. */
    public enum Reader {
        EXAM, BLIND
    }

    /**
     * What a search answered: the exam documents ({@code <wing>/<stack>/<volume>}) in rank order, and whether anything at all was answered
     * (a hit outside the exam Library is counted there, never named).
     */
    public record Hits(List<String> documents, boolean any) {
    }

    public interface Searcher {
        Hits search(Reader reader, String query, String under, Instant validAt, int k) throws Exception;

        String describe();

        /** What the report records about how the questions were searched, under {@code search}; empty records nothing. */
        default java.util.Map<String, Object> facts() {
            return java.util.Map.of();
        }
    }
}
