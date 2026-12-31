// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.privacy;

import java.util.List;
import java.util.UUID;

/**
 * The search job (work kind dsar.search): reads every Edition whatever the officer may read, by stored terms (exact words and phrases, every
 * name form given), Tier 2 person mentions, facts and graph literals, and writes references to dsar_hits. It never writes text, and outside
 * the officer's scope it makes dsar.review tasks for the Volume's owner or curators.
 */
public interface DsarSearch {

    /** Searches one open case; how many hits it wrote. */
    int search(UUID caseId);

    /**
     * How a name becomes the terms passages were indexed with (Sprint 11's analyzer, which suci-query owns): the same text gives the same
     * terms for a passage and a search, per language group. The server passes the analyzer; a test passes its own.
     */
    interface Terms {
        /** The language groups with a stemmer of their own (a passage in any other language is in {@link #other}). */
        List<String> stemmed();

        /** The group of every other language. */
        String other();

        /** The terms of {@code text} in {@code group}, in order. */
        List<String> terms(String group, String text);
    }
}
