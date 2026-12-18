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

    @Override
    void close();
}
