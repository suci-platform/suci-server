// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.feed;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The change feed's kinds (S12 §1), by audience, so that a reader never learns why something disappeared: a reader hears only that the Edition
 * they see changed ({@code to} null: they no longer see one), whether it was quarantined, shredded, superseded or its window shut; curators
 * hear what happened; governance kinds go only to those who may audit there.
 */
enum FeedKind {

    VOLUME_EDITION_CHANGED("volume.edition.changed", Audience.READER, null),
    ONTOLOGY_PUBLISHED("ontology.published", Audience.READER, "ONTOLOGY_PUBLISHED"),
    EDITION_PUBLISHED("edition.published", Audience.CURATOR, "PUBLISHED"),
    SUPERSEDED("superseded", Audience.CURATOR, "SUPERSEDED"),
    QUARANTINED("quarantined", Audience.CURATOR, "QUARANTINED"),
    RELEASED("released", Audience.CURATOR, "RELEASED"),
    HELD("held", Audience.CURATOR, "HELD"),
    UNHELD("unheld", Audience.CURATOR, "UNHELD"),
    SHREDDED("shredded", Audience.CURATOR, "SHREDDED"),
    WINDOW_OPENED("window.opened", Audience.CURATOR, "WINDOW_OPENED"),
    WINDOW_CLOSED("window.closed", Audience.CURATOR, "WINDOW_CLOSED"),
    ACL_CHANGED("acl.changed", Audience.GOVERNANCE, "ACL_CHANGED"),
    ROLE_CHANGED("role.changed", Audience.GOVERNANCE, "ROLE_CHANGED"),
    MODEL_CARD_APPROVED("model.card.approved", Audience.MODELS, "MODEL_CARD_APPROVED"),
    EXAM_COMPLETED("exam.completed", Audience.MODELS, "EXAM_COMPLETED");

    enum Audience {
        /** content.read at the document (or anywhere, for an ontology) */
        READER,
        /** content.curate at the document */
        CURATOR,
        /** audit.read or acl.manage at the node */
        GOVERNANCE,
        /** model.approve */
        MODELS
    }

    /** The log kinds that can change the Edition a reader sees. HELD and UNHELD are legal holds: they change nothing a reader sees. */
    static final Set<String> READER_VISIBLE = Set.of("PUBLISHED", "RELEASED", "QUARANTINED", "SUPERSEDED", "SHREDDED", "WINDOW", "WINDOW_OPENED",
            "WINDOW_CLOSED");
    /** The log kinds that name a document. */
    static final Set<String> DOCUMENT = Set.of("PUBLISHED", "RELEASED", "QUARANTINED", "SUPERSEDED", "SHREDDED", "HELD", "UNHELD", "WINDOW",
            "WINDOW_OPENED", "WINDOW_CLOSED");

    final String wire;
    final Audience audience;
    /** The publication_log kind it is told from (null: told from several, by comparing what a reader sees). */
    final String logKind;

    FeedKind(String wire, Audience audience, String logKind) {
        this.wire = wire;
        this.audience = audience;
        this.logKind = logKind;
    }

    /** The kind named on the wire, if there is one. */
    static Optional<FeedKind> of(String wire) {
        return Arrays.stream(values()).filter(k -> k.wire.equals(wire)).findFirst();
    }

    /** The kind told to its own audience for a log row (not the reader's {@link #VOLUME_EDITION_CHANGED}), if there is one. */
    static Optional<FeedKind> direct(String logKind) {
        return Arrays.stream(values()).filter(k -> logKind.equals(k.logKind)).findFirst();
    }

    /** The kinds as a comma-separated list on the wire; null or blank: every kind (each still told only to its audience). */
    static Set<FeedKind> parse(String text) {
        if (text == null || text.isBlank()) {
            return EnumSet.allOf(FeedKind.class);
        }
        EnumSet<FeedKind> out = EnumSet.noneOf(FeedKind.class);
        for (String w : text.split(",")) {
            out.add(of(w.strip()).orElseThrow(() -> new IllegalArgumentException(w.strip())));
        }
        return out;
    }

    static List<String> wires(Set<FeedKind> kinds) {
        return kinds.stream().map(k -> k.wire).toList();
    }

    /** The log kinds any of {@code kinds} is told from: the rows a page reads at all. */
    static Set<String> logKinds(Set<FeedKind> kinds) {
        Set<String> out = new java.util.TreeSet<>();
        for (FeedKind k : kinds) {
            if (k == VOLUME_EDITION_CHANGED) {
                out.addAll(READER_VISIBLE);
            } else {
                out.add(k.logKind);
            }
        }
        return out;
    }
}
