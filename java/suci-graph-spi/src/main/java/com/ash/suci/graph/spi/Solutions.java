// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import com.ash.suci.graph.model.Term;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * The rows of a SELECT: a stream that is closed after use (it may hold a database cursor or an HTTP response). Each row maps a
 * variable to its term; an unbound variable is absent.
 */
public interface Solutions extends Iterator<Map<String, Term>>, AutoCloseable {

    List<String> vars();

    /** True when the provider stopped at the caller's row or time limit; the answer is then partial and is marked so. */
    boolean truncated();

    /** Why an answer is partial. */
    enum Truncation {
        /** The caller's row limit. */
        ROWS,
        /** The caller's time limit (or the store's limit on temporary space, which a long query reaches the same way). */
        TIME,
        /** A repeated property path stopped at the provider's depth cap with pairs further away not followed. */
        DEPTH
    }

    /** Why the answer is partial, or null when it is not; a provider that cannot tell says ROWS. */
    default Truncation truncatedBy() {
        return truncated() ? Truncation.ROWS : null;
    }

    @Override
    void close();
}
