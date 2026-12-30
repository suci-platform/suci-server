// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import com.ash.suci.core.CallNumber;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Who asks for a diff, as the diff needs to know it: built by the API from {@code Authority} for each request, so this module never decides
 * access on its own and never widens it (as {@code Viewer} in Shelves).
 *
 * @param principal  the caller
 * @param onBehalfOf for an agent, the person it acts for (the audit line's {@code on_behalf_of}); null for a person
 * @param privileged the read reaches content through system-admin (the audit line's flag)
 * @param compare    where the caller may compare now: {@code edition.compare} and {@code content.read} now, met for an agent with every
 *                   person behind it (S13's intersection); an agent with nobody behind it covers nothing
 * @param curate     where the caller holds {@code content.curate} now, met the same way: only there may a held Edition be one side
 * @param then       the caller's card as of an instant (S14's as-of rule, met with every person behind an agent), or null for the
 *                   development stand-in, whom nothing narrows
 * @param graphs     which Domain KGs the caller may read ({@code GraphScope}): a KG's statements appear in a diff only for them
 */
public record DiffViewer(String principal, String onBehalfOf, boolean privileged, Covers compare, Covers curate, Then then, Graphs graphs) {

    /** Whether a scope reaches a node. */
    @FunctionalInterface
    public interface Covers {
        boolean covers(CallNumber node);

        /** Nothing at all. */
        Covers NONE = n -> false;
    }

    /** Whether the caller's card as of {@code at} reached the Volume. */
    @FunctionalInterface
    public interface Then {
        boolean covers(CallNumber volume, Instant at);
    }

    /** Whether the caller may read a Domain KG. */
    @FunctionalInterface
    public interface Graphs {
        boolean shows(UUID kg);

        /** No Domain KG. */
        Graphs NONE = kg -> false;
    }

    public DiffViewer {
        Objects.requireNonNull(principal, "principal");
        Objects.requireNonNull(compare, "compare");
        Objects.requireNonNull(curate, "curate");
        Objects.requireNonNull(graphs, "graphs");
    }
}
