// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import com.ash.suci.core.CallNumber;
import java.util.List;

/**
 * Who asks, as Shelves needs to know it: built by the API from {@code Authority} for each call, so this module never decides access on its own
 * and never widens it.
 *
 * @param principal the caller
 * @param agent     the caller is an agent
 * @param behind    the people answerable for an agent (its sponsor); empty for a person. An agent with nobody behind it sees nothing
 * @param read      {@code content.read}, met for an agent with every person behind it: the scope every member answer is cut to
 * @param curate    {@code content.curate}, met the same way: edits homed Shelves, and reads history (a pin to a superseded Edition)
 * @param auditor   holds {@code audit.read}: keeps as-of access to an expired Study Table, as its owner does
 * @param permits   whether the caller holds a permission at a node (null: anywhere), met for an agent as {@code Authority.holds} does
 */
public record Viewer(String principal, boolean agent, List<String> behind, NodeScope read, NodeScope curate, boolean auditor, Permits permits) {

    /** A permission at a node, as {@code Authority.holds} answers it; {@code node} null asks whether it is held anywhere. */
    @FunctionalInterface
    public interface Permits {
        boolean holds(String permission, CallNumber node);
    }

    public Viewer {
        behind = List.copyOf(behind);
    }

    /** A person (not an agent). */
    public static Viewer person(String principal, NodeScope read, NodeScope curate, boolean auditor, Permits permits) {
        return new Viewer(principal, false, List.of(), read, curate, auditor, permits);
    }

    /** The caller and, for an agent, everyone who must also see what it sees. */
    List<String> everyone() {
        if (!agent) {
            return List.of(principal);
        }
        List<String> out = new java.util.ArrayList<>();
        out.add(principal);
        out.addAll(behind);
        return out;
    }

    /** The person an agent acts for, for the audit line. */
    String onBehalfOf() {
        return agent && !behind.isEmpty() ? behind.getFirst() : null;
    }

    boolean holdsNothing() {
        return agent && behind.isEmpty();
    }
}
