// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;

/**
 * A request body read with a bound: refused (413) by its Content-Length before a byte is read, and, when it gives none (chunked), refused
 * once one byte more than the limit has arrived. Nothing larger than the limit is ever held. Callers check rights first, then read.
 */
public final class Bodies {

    private Bodies() {
    }

    /** The body, up to {@code max} bytes; {@code what} names it in the refusal ("an Edition", "an ontology bundle"). Empty: zero bytes. */
    public static byte[] read(HttpServletRequest req, long max, String what) {
        long declared = req.getContentLengthLong();
        if (declared > max) {
            throw tooLarge(max, what, declared);
        }
        try (InputStream in = req.getInputStream()) {
            byte[] body = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, max + 1));
            if (body.length > max) {
                throw tooLarge(max, what, -1);
            }
            return body;
        } catch (IOException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "the request body could not be read: " + e.getMessage());
        }
    }

    private static SuciException tooLarge(long max, String what, long has) {
        return new SuciException(ErrorCode.TOO_LARGE, what + " may hold up to " + max + " bytes; this one has " + (has >= 0 ? has : "more") + ".");
    }
}
