// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.app.shell.ShellModel;
import com.ash.suci.app.shell.Sitemap;
import com.ash.suci.core.identity.Identities;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The shell model (Drishti's thin-console design): everything the page chrome draws for this person (menus, Home tiles), each item already
 * decided by the server from the person's powers. The console renders it and decides nothing.
 */
@RestController
@RequestMapping("/api/v1/shell")
public class ShellController {

    private final Sitemap sitemap;
    private final Identities identities;
    private final Entitlements entitlements;

    public ShellController(Sitemap sitemap, Identities identities, Entitlements entitlements) {
        this.sitemap = sitemap;
        this.identities = identities;
        this.entitlements = entitlements;
    }

    @GetMapping
    public ShellModel shell(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        return sitemap.modelFor(MeController.profileOf(identities, entitlements.requireUser(p)));
    }
}
