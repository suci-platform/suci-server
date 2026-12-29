// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.change;

import com.ash.suci.core.CallNumber;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;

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
 *
 * <p>Refusals: throw IllegalArgumentException for a payload that is wrong (answered 400) and IllegalStateException for a state that does not
 * allow the change (answered 409), each with one plain sentence. Thrown from {@link #apply}, either records the change FAILED with it.
 */
public interface ChangeHandler {

    /** The kind this handler applies, e.g. {@code role.assign}, {@code setting.change}, {@code graph.domain.create}. */
    String kind();

    /**
     * The permission its proposer must hold over {@link #scope} (over the whole installation when the scope is null), checked by the store
     * when the change is proposed, for example {@code graph.manage}. Null (the default) when whoever calls the store checks it itself.
     */
    default String proposePermission() {
        return null;
    }

    /**
     * The permission its approver must hold over {@link #scope}: change.approve unless the kind has an approver of its own (a model card's is
     * model.approve).
     */
    default String approvePermission() {
        return "change.approve";
    }

    /** The Directory node the change applies at; null for the whole installation. Refuses a payload it cannot read (IllegalArgumentException). */
    CallNumber scope(String payloadJson);

    /** The principal the change is about (who receives the role, who joins the group), if any: that principal may not approve it. */
    Optional<String> subject(String payloadJson);

    /** What the change does, for the approver: a one-line summary and the before and after as JSON ({@code {"before":…,"after":…}}). */
    Description describe(Connection c, String payloadJson) throws SQLException;

    /** SHA-256 (hex) over the canonical form of the state the change would alter, as it is now in {@code c}'s transaction. */
    String basis(Connection c, String payloadJson) throws SQLException;

    /**
     * Applies the approved change in the caller's transaction; the caller records the decision and the audit line in the same one. A
     * handler that records which change made a row (a {@code change_id} column) or who proposed it reads both with {@link #applying}.
     * Throwing refuses the change: it is rolled back and recorded FAILED with the exception's message, so make that one plain sentence.
     */
    void apply(Connection c, String payloadJson, String approver) throws SQLException;

    /**
     * The change being applied in {@code c}'s transaction. The store sets it (transaction-local) just before {@link #apply}, so the
     * interface stays the same for every handler while those that need the id or the proposer still have them.
     */
    static Applying applying(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT current_setting('suci.change_id', true), current_setting('suci.change_proposer', true)");
                ResultSet rs = ps.executeQuery()) {
            rs.next();
            String id = rs.getString(1);
            if (id == null || id.isEmpty()) {
                throw new IllegalStateException("no change is being applied in this transaction");
            }
            return new Applying(UUID.fromString(id), rs.getString(2));
        }
    }

    /** @param changeId the {@code admin_changes} row  @param proposer who proposed it (never the approver) */
    record Applying(UUID changeId, String proposer) {
    }

    /** @param summary one plain sentence  @param diffJson {@code {"before":…,"after":…}} */
    record Description(String summary, String diffJson) {
        public Description {
            if (summary == null || summary.isBlank() || diffJson == null) {
                throw new IllegalArgumentException("a change is described by a summary and a diff");
            }
        }
    }
}
