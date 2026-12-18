// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.security;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import org.springframework.stereotype.Component;

/** Checks shared by the controllers (as Drishti's {@code Entitlements}); content access itself is the Library Card's, per call. */
@Component
public class Entitlements {

    /** Only the console's service identity may verify sign-ins and open or check sessions. */
    public void requireService(Principal p) {
        if (p == null || !p.isService()) {
            throw new SuciException(ErrorCode.FORBIDDEN, "only the console's service identity may do this");
        }
    }

    /** A person (not the service identity). */
    public String requireUser(Principal p) {
        if (p == null || (p.isService() && !p.roles().contains("*"))) {
            throw new SuciException(ErrorCode.UNAUTHENTICATED, "sign in first");
        }
        return p.user();
    }
}
