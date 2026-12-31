// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.holds;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Legal matters (hold.manage). Opening and adding a scope apply at once (they only keep); release is maker-checker (matter.release). The
 * first matter that covers an Edition writes HELD on edition_events and the feed, and the last one to let go writes UNHELD: a record for
 * curators, never what a destruction reads. Custodians get a hold.notice task with the code and the instruction to keep, and no document.
 */
public interface Matters {

    UUID open(String code, String title, List<MatterScope> scopes, List<String> custodians, String actor);

    void addScope(UUID matter, MatterScope scope, String actor);

    /** The id of the proposed matter.release change. */
    UUID proposeRelease(UUID matter, String reason, String actor);

    /** A custodian acknowledges their notice, once. */
    void acknowledge(UUID matter, String actor);

    Optional<Matter> matter(UUID matter, String actor);

    List<Matter> matters(String actor);
}
