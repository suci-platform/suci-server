// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.lens;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.graph.spi.LensRouter;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

/**
 * The Graph Lens's sizes, positions and counters (Sprint 10, §4), for administrators. They move with the data, so they are not in the
 * unauthenticated readiness check; anyone else is told the route does not exist.
 */
@RestController
public class AdminLensController {

    private final LensRouter lens;
    private final Authority authority;
    private final Entitlements entitlements;

    public AdminLensController(LensRouter lens, Authority authority, Entitlements entitlements) {
        this.lens = lens;
        this.authority = authority;
        this.entitlements = entitlements;
    }

    @GetMapping("/api/v1/admin/graph-lens")
    public Map<String, Object> details(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        if (!authority.admin(who)) {
            throw new SuciException(ErrorCode.NOT_FOUND, "No such resource.");
        }
        return LensConfiguration.details(lens);
    }
}
