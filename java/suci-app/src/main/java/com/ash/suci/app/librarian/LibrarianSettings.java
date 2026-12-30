// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.librarian;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The Librarian's settings ({@code suci.librarian.*}, S14 §2): the reader's daily tokens, the caps of one ask and how long the sealed text of
 * an answer is kept. Checked at start; a value out of range stops the server with one sentence. Immutable, so shared freely.
 *
 * <p>Retention is owner decision 5: 400 days by default, never under 183 (the EU AI Act asks for at least six months of logs; the schema's
 * {@code librarian_expire} refuses less whatever this says).
 */
@Component
public class LibrarianSettings {

    /** The fixed caps of S14 §2, the most a setting may raise them to. */
    static final int MAX_PASSAGES = 12, MAX_PROMPT_TOKENS = 6_000, MAX_ANSWER_TOKENS = 600, MAX_QUESTION_CHARS = 1_000;

    private final long readerDailyTokens;
    private final Duration retention;
    private final int expireBatch;
    private final int passages;
    private final int promptTokens;
    private final int answerTokens;
    private final Duration wallTime;

    public LibrarianSettings(@Value("${suci.librarian.reader.daily-tokens:200000}") long readerDailyTokens,
            @Value("${suci.librarian.retention-days:400}") int retentionDays, @Value("${suci.librarian.expire-batch:1000}") int expireBatch,
            @Value("${suci.librarian.passages:12}") int passages, @Value("${suci.librarian.prompt-tokens:6000}") int promptTokens,
            @Value("${suci.librarian.answer-tokens:600}") int answerTokens, @Value("${suci.librarian.wall-seconds:30}") int wallSeconds) {
        if (readerDailyTokens < 1_000 || readerDailyTokens > 100_000_000L) {
            throw new IllegalArgumentException("suci.librarian.reader.daily-tokens must be between 1000 and 100000000: " + readerDailyTokens);
        }
        if (retentionDays < 183 || retentionDays > 3_650) {
            throw new IllegalArgumentException("suci.librarian.retention-days must be between 183 and 3650: " + retentionDays);
        }
        if (expireBatch < 1 || expireBatch > 10_000) {
            throw new IllegalArgumentException("suci.librarian.expire-batch must be between 1 and 10000: " + expireBatch);
        }
        if (passages < 1 || passages > MAX_PASSAGES) {
            throw new IllegalArgumentException("suci.librarian.passages must be between 1 and " + MAX_PASSAGES + ": " + passages);
        }
        if (promptTokens < 500 || promptTokens > MAX_PROMPT_TOKENS) {
            throw new IllegalArgumentException("suci.librarian.prompt-tokens must be between 500 and " + MAX_PROMPT_TOKENS + ": " + promptTokens);
        }
        if (answerTokens < 50 || answerTokens > MAX_ANSWER_TOKENS) {
            throw new IllegalArgumentException("suci.librarian.answer-tokens must be between 50 and " + MAX_ANSWER_TOKENS + ": " + answerTokens);
        }
        if (wallSeconds < 1 || wallSeconds > 30) {
            throw new IllegalArgumentException("suci.librarian.wall-seconds must be between 1 and 30: " + wallSeconds);
        }
        this.readerDailyTokens = readerDailyTokens;
        this.retention = Duration.ofDays(retentionDays);
        this.expireBatch = expireBatch;
        this.passages = passages;
        this.promptTokens = promptTokens;
        this.answerTokens = answerTokens;
        this.wallTime = Duration.ofSeconds(wallSeconds);
    }

    /** Tokens one reader may spend on answers in a UTC day ({@code librarian.reader.daily-tokens}, 200,000 by default). */
    public long readerDailyTokens() {
        return readerDailyTokens;
    }

    /** How long an answer's sealed question and answer are kept; then only their hashes stay. */
    public Duration retention() {
        return retention;
    }

    /** Answers one {@code librarian.expire} run forgets at most. */
    public int expireBatch() {
        return expireBatch;
    }

    /** Passages in one prompt at most (12). */
    public int passages() {
        return passages;
    }

    /** Prompt tokens at most (6,000): the lowest-ranked passages are dropped whole to fit, never cut. */
    public int promptTokens() {
        return promptTokens;
    }

    /** Answer tokens at most (600). */
    public int answerTokens() {
        return answerTokens;
    }

    /** The wall time of one ask at most (30 s). */
    public Duration wallTime() {
        return wallTime;
    }

    /** The longest question, in characters (1,000; fixed). */
    public int maxQuestionChars() {
        return MAX_QUESTION_CHARS;
    }
}
