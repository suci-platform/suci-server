// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.records;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.core.CallNumber;
import com.ash.suci.records.RecordsException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/** What the holds, retention and disposition doors share: the records' refusals as the API's, and ids that name nothing as missing things. */
final class RecordsHttp {

    private RecordsHttp() {
    }

    /** The records' refusals as the API's: missing 404, a rule 409, a bad value 400, a failure 500. Never a 403. */
    static <T> T call(Supplier<T> body) {
        try {
            return body.get();
        } catch (RecordsException e) {
            throw new SuciException(switch (e.kind()) {
                case MISSING -> ErrorCode.NOT_FOUND;
                case REFUSED -> ErrorCode.CONFLICT;
                case INVALID -> ErrorCode.BAD_REQUEST;
                case FAILED -> ErrorCode.FAILED;
            }, e.getMessage());
        }
    }

    static void run(Runnable body) {
        call(() -> {
            body.run();
            return null;
        });
    }

    /** An id that is not a UUID names nothing: the same 404 as one that is not there. */
    static UUID id(String given, String missing) {
        try {
            return UUID.fromString(given == null ? "" : given.strip());
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.NOT_FOUND, missing);
        }
    }

    /** A Call Number that does not parse names no node: the 404 of a missing one. */
    static CallNumber node(String given, String missing) {
        try {
            return CallNumber.parse(given == null ? "" : given.strip());
        } catch (RuntimeException e) {
            throw new SuciException(ErrorCode.NOT_FOUND, missing);
        }
    }

    static LocalDate day(String given, String what) {
        if (given == null || given.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(given.strip());
        } catch (DateTimeParseException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, what + " is a day written as YYYY-MM-DD.");
        }
    }

    /** A day, or null when none or a malformed one is given (the store then refuses it, after checking the right). */
    static LocalDate dayOrNull(String given) {
        try {
            return given == null || given.isBlank() ? null : LocalDate.parse(given.strip());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** Refuses a caller who may not read these things with the 404 of a missing one. */
    static void readable(boolean may, String missing) {
        if (!may) {
            throw new SuciException(ErrorCode.NOT_FOUND, missing);
        }
    }

    static Map<String, Object> proposed(UUID change) {
        return Map.of("changeId", change.toString(), "state", "PROPOSED");
    }

    static String text(Object o) {
        return o == null ? null : o.toString();
    }
}
