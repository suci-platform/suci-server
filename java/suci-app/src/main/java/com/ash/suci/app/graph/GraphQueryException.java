// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

/**
 * A graph query refused or failed with a status the API's own codes do not cover (429 for too many queries at once, and 500 for a failure,
 * whose one fixed sentence travels with the {@code queryId} that finds the detail in the server log).
 */
public final class GraphQueryException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final int status;
    private final String code;
    private final String queryId;

    GraphQueryException(int status, String code, String detail, String queryId) {
        super(detail);
        this.status = status;
        this.code = code;
        this.queryId = queryId;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    /** The id the server log knows this failure by (null when there is nothing in the log). */
    public String queryId() {
        return queryId;
    }
}
