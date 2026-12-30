// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.exam;

/** What an exam tests, as {@code exam_runs.exam_kind} records it, and the kind of model card it can pass. */
public enum ExamKind {
    T1_EXTRACT("EXTRACT_T1"), T2_EXTRACT("EXTRACT_T2"), T3_EXTRACT("LLM"), SEARCH("EMBED"), LEAKAGE(null), ANSWER("LLM");

    private final String cardKind;

    ExamKind(String cardKind) {
        this.cardKind = cardKind;
    }

    /** The {@code model_cards.kind} this exam tests; null: none (a leakage exam tests no model). */
    public String cardKind() {
        return cardKind;
    }
}
