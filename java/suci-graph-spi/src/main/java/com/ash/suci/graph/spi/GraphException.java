// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

/** A graph operation that failed, with a kind Sūci can act on (retry, refuse, adapt). */
public final class GraphException extends RuntimeException {

    public enum Kind {
        /** A pattern was not restricted to the scope: a bug upstream; never run. */
        UNSCOPED,
        /** The plan needs something the provider does not declare (a path, a function, too many graphs). */
        UNSUPPORTED,
        /** A write with an old fencing token. */
        FENCED,
        /** The store is unreachable or overloaded: retry later, maybe on another node. */
        UNAVAILABLE,
        /** Bad input (a malformed change, an unknown option). */
        INVALID
    }

    private final Kind kind;

    public GraphException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public GraphException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
