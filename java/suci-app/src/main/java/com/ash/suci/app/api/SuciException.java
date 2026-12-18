// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

/** A refusal with its code; {@link ApiExceptionHandler} answers it as RFC 9457 problem JSON. */
public class SuciException extends RuntimeException {

    private final ErrorCode code;

    public SuciException(ErrorCode code, String message) {
        super(message);
        this.code = code;
    }

    public ErrorCode errorCode() {
        return code;
    }
}
