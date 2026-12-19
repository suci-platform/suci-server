// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

/** The API's error codes ({@code SUC-nnnn}, as Drishti's {@code DRS-nnnn}): one code, one HTTP status, stable for clients. */
public enum ErrorCode {
    BAD_REQUEST(400, "SUC-1000"),
    UNAUTHENTICATED(401, "SUC-1001"),
    FORBIDDEN(403, "SUC-1003"),
    NOT_FOUND(404, "SUC-1004"),
    CONFLICT(409, "SUC-1009"),
    GONE(410, "SUC-1010"),
    TOO_LARGE(413, "SUC-1013"),
    TOO_MANY(429, "SUC-1029"),
    FAILED(500, "SUC-5000"),
    INTEGRITY(500, "SUC-5001"),
    UNAVAILABLE(503, "SUC-5003");

    private final int status;
    private final String code;

    ErrorCode(int status, String code) {
        this.status = status;
        this.code = code;
    }

    public int httpStatus() {
        return status;
    }

    public String code() {
        return code;
    }
}
