// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.asof;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

/**
 * The scrubber's marks over HTTP (S14 §5, §6): {@code GET /api/v1/stacks/{volume}/ticks}, the Volume named by its Call Number. Only for one
 * Volume ({@link Ticks}); a Volume the reader cannot read now and one that does not exist are the same 404.
 */
@RestController
public class TicksController {

    private final Ticks ticks;
    private final Entitlements entitlements;

    public TicksController(Ticks ticks, Entitlements entitlements) {
        this.ticks = ticks;
        this.entitlements = entitlements;
    }

    @GetMapping("/api/v1/stacks/{volume}/ticks")
    public Map<String, Object> ticks(@PathVariable("volume") String volume, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber cn;
        try {
            cn = CallNumber.parse(volume == null ? "" : volume.strip());
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "volume is a Call Number, such as cn=Credit Policy,ou=Risk,o=Bank.");
        }
        return ticks.of(who, cn);
    }
}
