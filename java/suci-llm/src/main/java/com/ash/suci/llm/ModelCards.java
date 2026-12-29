// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm;

import java.util.UUID;

/** Whether a language model may run, by its pinned digest (Sprint 12: the server's model cards). */
public interface ModelCards {

    /** @param cardId the card it runs under, or null  @param held why it must not run, one sentence, or null when it may */
    record Verdict(UUID cardId, String held) {
    }

    /** No cards: everything runs, under none. */
    ModelCards NONE = digest -> new Verdict(null, null);

    Verdict of(String modelDigest);
}
