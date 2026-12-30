// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.privacy;

import java.util.UUID;

/**
 * The search job (work kind dsar.search): reads every Edition whatever the officer may read, by stored terms (exact words and phrases, every
 * name form given), Tier 2 person mentions, facts and graph literals, and writes references to dsar_hits. It never writes text, and outside
 * the officer's scope it makes dsar.review tasks for the Volume's owner or curators.
 */
public interface DsarSearch {

    /** Searches one open case; how many hits it wrote. */
    int search(UUID caseId);
}
