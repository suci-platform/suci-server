// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import java.util.List;
import java.util.Set;

/**
 * Expands a {@code type} atom's class into the class and every subclass, from ontology Editions, at compile time (never per card), so whether
 * an Edition matches depends only on its own graph and the pinned ontology.
 */
@FunctionalInterface
public interface TypeExpander {

    /** The class and its subclasses, and the ontology Editions (version IRIs) that declared them: the version's {@code compiled_for}. */
    record Expansion(Set<String> classes, Set<String> editions) {
        public Expansion {
            classes = Set.copyOf(classes);
            editions = Set.copyOf(editions);
        }
    }

    /**
     * @param pinned the version IRIs to expand against (a version's {@code compiled_for}, for a recompile); empty for the newest Edition of
     *               every ontology (a new rule)
     */
    Expansion expand(String classIri, List<String> pinned);

    /** For rules with no type atom, or tests: refuses any type atom. */
    TypeExpander NONE = (c, p) -> {
        throw ShelfException.invalid("No ontology declares the class " + c + ".");
    };
}
