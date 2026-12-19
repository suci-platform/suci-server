// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.app.settings.OverrideRows;
import com.ash.suci.app.settings.SettingsOrigin;
import com.ash.suci.core.identity.Identities;
import com.ash.suci.core.identity.UserProfile;
import com.ash.suci.persistence.PgConfigOverrides;
import com.ash.suci.tools.settings.SettingsFile;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin > Configuration (as Drishti's): every {@code suci.*} setting in effect with where it came from (secrets as ••••), and changes to
 * them as Admin override rows with four eyes: one administrator proposes, another (holding change.approve) approves. A server key takes
 * effect at the next start; console keys reach the consoles at their next start ({@code GET /api/v1/console/settings}).
 */
@RestController
public class AdminSettingsController {

    public record Setting(String key, String value, String origin) {
    }

    public record SettingsView(List<Setting> settings, Map<String, String> rows, List<PgConfigOverrides.Pending> pending) {
    }

    public record Change(String key, String value, boolean reset, String reason) {
    }

    private final ConfigurableEnvironment env;
    private final PgConfigOverrides overrides;
    private final Identities identities;
    private final Entitlements entitlements;

    public AdminSettingsController(ConfigurableEnvironment env, PgConfigOverrides overrides, Identities identities, Entitlements entitlements) {
        this.env = env;
        this.overrides = overrides;
        this.identities = identities;
        this.entitlements = entitlements;
    }

    @GetMapping("/api/v1/admin/settings")
    public SettingsView settings(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        admin(p);
        TreeSet<String> keys = new TreeSet<>();
        env.getPropertySources().forEach(s -> {
            if (s instanceof EnumerablePropertySource<?> e && !s.getName().equals("systemEnvironment")) {
                for (String n : e.getPropertyNames()) {
                    if (n.startsWith("suci.") || n.startsWith("server.port")) {
                        keys.add(n);
                    }
                }
            }
        });
        List<Setting> out = new ArrayList<>();
        for (String k : keys) {
            String v = env.getProperty(k);
            out.add(new Setting(k, SettingsFile.isSecret(k) && v != null && !v.isBlank() ? SettingsFile.MASK : v, SettingsOrigin.of(env, k)));
        }
        Map<String, String> rows = overrides.current("");
        return new SettingsView(out, rows, overrides.pending());
    }

    @PostMapping("/api/v1/admin/settings/changes")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> propose(@RequestBody Change change, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = admin(p).username();
        String refused = OverrideRows.refusal(change.key());
        if (refused != null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, refused);
        }
        if (!change.reset() && (change.value() == null)) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "a value, or reset: true");
        }
        UUID id = overrides.propose(change.key(), change.reset() ? null : change.value(), change.reason(), who);
        return Map.of("changeId", id, "state", "PROPOSED", "note", "a second administrator approves it; it takes effect at the next start");
    }

    @PostMapping("/api/v1/admin/settings/changes/{id}/approve")
    public Map<String, Object> approve(@PathVariable("id") UUID id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        UserProfile u = admin(p);
        if (!u.powers().contains("change.approve") && !u.powers().contains("*")) {
            throw new SuciException(ErrorCode.FORBIDDEN, "approving a change needs change.approve");
        }
        try {
            overrides.approve(id, u.username());
        } catch (IllegalArgumentException e) {
            throw new SuciException(e.getMessage().startsWith("four eyes") ? ErrorCode.FORBIDDEN : ErrorCode.CONFLICT, e.getMessage());
        }
        return Map.of("changeId", id, "state", "APPLIED");
    }

    /** The console's Admin rows, read by each console at its start (its service identity). */
    @GetMapping("/api/v1/console/settings")
    public Map<String, String> console(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        entitlements.requireService(p);
        return overrides.current("console.");
    }

    private UserProfile admin(Principal p) {
        UserProfile u = MeController.profileOf(identities, entitlements.requireUser(p));
        if (!u.admin()) {
            throw new SuciException(ErrorCode.FORBIDDEN, "only an administrator may see or change the configuration");
        }
        return u;
    }
}
