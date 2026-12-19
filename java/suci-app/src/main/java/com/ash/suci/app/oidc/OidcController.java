// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.oidc;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.identity.Identities;
import com.ash.suci.core.identity.UserProfile;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgOidc;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Sign-in with an OpenID Connect provider, for the console's service identity only (as password sign-in): the console asks where to
 * send the person ({@code start}), the provider sends them back to the console with a code, and the console hands code and state to
 * the server ({@code finish}), which checks everything and answers with the person, as {@code POST /api/v1/auth/login} does. The
 * console then opens the session as for a password sign-in.
 */
@RestController
public class OidcController {

    public record Start(String returnTo) {
    }

    public record Finish(String state, String code) {
    }

    private final OidcSettings settings;
    private final OidcClient client;
    private final PgOidc store;
    private final Identities identities;
    private final Entitlements entitlements;
    private final PgAudit audit;

    public OidcController(OidcSettings settings, OidcClient client, PgOidc store, Identities identities, Entitlements entitlements, PgAudit audit) {
        this.settings = settings;
        this.client = client;
        this.store = store;
        this.identities = identities;
        this.entitlements = entitlements;
        this.audit = audit;
    }

    /** How people may sign in here, for the sign-in page. */
    @GetMapping("/api/v1/auth/methods")
    public Map<String, Object> methods(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        entitlements.requireService(p);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("password", true);
        out.put("oidc", settings.enabled() ? Map.of("label", settings.label()) : null);
        return out;
    }

    @PostMapping("/api/v1/auth/oidc/start")
    public Map<String, Object> start(@RequestBody(required = false) Start req, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        entitlements.requireService(p);
        on();
        String returnTo = req == null || req.returnTo() == null || !req.returnTo().startsWith("/") || req.returnTo().startsWith("//") ? "/home" : req.returnTo();
        String state = OidcClient.random(), nonce = OidcClient.random(), verifier = OidcClient.random();
        String url;
        try {
            url = client.authorizeUrl(state, nonce, verifier);
        } catch (OidcClient.OidcException e) {
            throw new SuciException(ErrorCode.UNAVAILABLE, e.getMessage());
        }
        store.begin(state, nonce, verifier, returnTo, settings.loginTtl());
        return Map.of("authorizeUrl", url, "state", state);
    }

    @PostMapping("/api/v1/auth/oidc/finish")
    public Map<String, Object> finish(@RequestBody Finish req, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        entitlements.requireService(p);
        on();
        if (req == null || req.state() == null || req.code() == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "state and code are required");
        }
        PgOidc.Pending pending = store.take(req.state())
                .orElseThrow(() -> new SuciException(ErrorCode.UNAUTHENTICATED, "this sign-in has expired or was already used: start again"));
        JsonNode claims;
        try {
            claims = client.finish(req.code(), pending.verifier(), pending.nonce());
        } catch (OidcClient.OidcException e) {
            audit.record("anonymous", "user.sign-in.oidc", null, "DENIED", false);
            throw new SuciException(ErrorCode.UNAUTHENTICATED, e.getMessage());
        }
        String subject = claims.path(settings.subjectClaim()).asText("");
        if (subject.isBlank()) {
            throw new SuciException(ErrorCode.UNAUTHENTICATED, "the provider's ID token has no " + settings.subjectClaim() + " claim");
        }
        String user = store.userFor(subject).orElseGet(() -> unknown(claims, subject));
        Set<String> groups = new TreeSet<>();
        claims.path(settings.groupsClaim()).forEach(g -> groups.add(g.asText()));
        PgOidc.GroupSync sync = claims.has(settings.groupsClaim()) ? store.syncGroups(user, groups) : new PgOidc.GroupSync(Set.of(), Set.of());
        audit.record(user, "user.sign-in.oidc", "joined " + sync.joined() + ", left " + sync.left(), "ALLOWED", false);
        UserProfile profile = identities.profile(user)
                .orElseThrow(() -> new SuciException(ErrorCode.FORBIDDEN, "this account is not active"));
        return Map.of("user", profile, "returnTo", pending.returnTo());
    }

    private String unknown(JsonNode claims, String subject) {
        if (!settings.createUnknown()) {
            audit.record("anonymous", "user.sign-in.oidc", "unknown " + subject, "DENIED", false);
            throw new SuciException(ErrorCode.FORBIDDEN, "you are not known to Sūci yet: ask an administrator to add you (your provider id: " + subject + ")");
        }
        String name = claims.path(settings.usernameClaim()).asText("").toLowerCase(Locale.ROOT);
        if (!name.matches("[a-z0-9][a-z0-9._@-]{0,254}")) {
            throw new SuciException(ErrorCode.FORBIDDEN, "the provider's " + settings.usernameClaim() + " claim cannot name an account here");
        }
        try {
            store.createUser(name, claims.path(settings.nameClaim()).asText(name), subject);
        } catch (IllegalStateException e) {
            throw new SuciException(ErrorCode.CONFLICT, e.getMessage());
        }
        return name;
    }

    private void on() {
        if (!settings.enabled()) {
            throw new SuciException(ErrorCode.NOT_FOUND, "sign-in with an OpenID Connect provider is not set up here");
        }
    }
}
