// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

/** The task kinds S16 owns ({@code tasks.kind}, the schema's tasks_kind CHECK). S17's workflow adds its own kinds to the same table. */
public enum TaskKind {
    /** The document quotes a fact the source changed or removed (same concept, subject, kind, unit and currency, and the old value). */
    QUOTE("ripple.quote"),
    /** The document's graph cites the source Volume, or an entity the new Edition no longer states. */
    CITATION("ripple.citation"),
    /** A Shelf pins the source's previous Edition; the task has no assignee and is for the Shelf's editors, read through its shelf_id. */
    PIN("ripple.pin");

    private final String code;

    TaskKind(String code) {
        this.code = code;
    }

    /** The kind as stored. */
    public String code() {
        return code;
    }

    /** The kind stored as {@code code}. */
    public static TaskKind of(String code) {
        for (TaskKind k : values()) {
            if (k.code.equals(code)) {
                return k;
            }
        }
        throw new IllegalArgumentException("There is no ripple task kind of that name.");
    }
}
