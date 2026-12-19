// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.change;

import com.ash.suci.core.CallNumber;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Optional;

/**
 * One kind of administrative change under maker-checker (Sprint 9): whatever grants or widens access is proposed by one person and
 * applied only when a second approves. The generic store ({@code admin_changes}) keeps the change; a handler knows what its kind means.
 *
 * <p>The store asks the handler, when the change is proposed, where it applies ({@link #scope}: the approver needs change.approve covering
 * it), whom it concerns ({@link #subject}: never its approver), what it does ({@link #describe}) and what the state it changes looks like
 * now ({@link #basis}). At approval, in one transaction holding the change {@code FOR UPDATE}, it asks for the basis again: if it differs,
 * the world moved since the proposal and the change is refused as stale instead of applied over something its approver never saw. Then
 * {@link #apply} runs in that same transaction.
 *
 * <p>The payload is the change's canonical JSON, exactly as proposed; it is never altered once stored.
 */
public interface ChangeHandler {

    /** The kind this handler applies, e.g. {@code role.assign}, {@code setting.change}, {@code graph.domain.create}. */
    String kind();

    /** The Directory node the change applies at; null for the whole installation. Refuses a payload it cannot read (IllegalArgumentException). */
    CallNumber scope(String payloadJson);

    /** The principal the change is about (who receives the role, who joins the group), if any: that principal may not approve it. */
    Optional<String> subject(String payloadJson);

    /** What the change does, for the approver: a one-line summary and the before and after as JSON ({@code {"before":…,"after":…}}). */
    Description describe(Connection c, String payloadJson) throws SQLException;

    /** SHA-256 (hex) over the canonical form of the state the change would alter, as it is now in {@code c}'s transaction. */
    String basis(Connection c, String payloadJson) throws SQLException;

    /** Applies the approved change in the caller's transaction; the caller records the decision and the audit line in the same one. */
    void apply(Connection c, String payloadJson, String approver) throws SQLException;

    /** @param summary one plain sentence  @param diffJson {@code {"before":…,"after":…}} */
    record Description(String summary, String diffJson) {
        public Description {
            if (summary == null || summary.isBlank() || diffJson == null) {
                throw new IllegalArgumentException("a change is described by a summary and a diff");
            }
        }
    }
}
