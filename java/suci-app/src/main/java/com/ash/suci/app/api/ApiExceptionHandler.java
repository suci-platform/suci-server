// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

import com.ash.suci.core.access.AccessException;
import com.ash.suci.core.identity.IdentityException;
import com.ash.suci.core.keys.KeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Every refusal as problem JSON with {@code code} (RFC 9457), as Drishti's server answers. */
@RestControllerAdvice
public class ApiExceptionHandler {

    static ProblemDetail problem(ErrorCode code, String detail) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.valueOf(code.httpStatus()), detail);
        p.setProperty("code", code.code());
        return p;
    }

    @ExceptionHandler(SuciException.class)
    ProblemDetail suci(SuciException e) {
        return problem(e.errorCode(), e.getMessage());
    }

    @ExceptionHandler(AccessException.class)
    ProblemDetail access(AccessException e) {
        return problem(ErrorCode.FORBIDDEN, e.getMessage());
    }

    @ExceptionHandler({IdentityException.class, KeyException.class, IllegalArgumentException.class})
    ProblemDetail refused(RuntimeException e) {
        return problem(ErrorCode.BAD_REQUEST, e.getMessage());
    }
}
