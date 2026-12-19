// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.oidc;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.core.env.Environment;

/**
 * Sign-in with an OpenID Connect provider ({@code suci.auth.oidc.*}): Microsoft Entra ID, Okta, Ping or any other. The person is found
 * by the provider's id for them ({@code subject-claim}; for Entra ID use {@code oid}) in {@code principals.external_id}.
 *
 * @param requireMfa  refuse an ID token whose {@code amr} claim does not include {@code mfa} (the production profile insists on it)
 * @param createUnknown  let a person the installation does not know yet sign in, as a new account with no role (off: they are refused)
 */
public record OidcSettings(boolean enabled, String label, String issuer, String clientId, String clientSecret, String redirectUri, String scopes,
        String subjectClaim, String usernameClaim, String nameClaim, String groupsClaim, boolean requireMfa, boolean createUnknown, Duration loginTtl) {

    static final String P = "suci.auth.oidc.";

    public static OidcSettings from(Environment env) {
        boolean on = Boolean.parseBoolean(env.getProperty(P + "enabled", "false"));
        String secret = env.getProperty(P + "client-secret", "");
        String secretFile = env.getProperty(P + "client-secret-file", "");
        if (!secretFile.isBlank()) {
            try {
                secret = Files.readAllLines(Path.of(secretFile)).stream().findFirst().orElse("").strip();
            } catch (IOException e) {
                throw new IllegalStateException(P + "client-secret-file: cannot read " + secretFile, e);
            }
        }
        OidcSettings s = new OidcSettings(on, env.getProperty(P + "label", "your organisation's sign-in"), strip(env.getProperty(P + "issuer", "")),
                env.getProperty(P + "client-id", ""), secret, env.getProperty(P + "redirect-uri", ""),
                env.getProperty(P + "scopes", "openid profile email"), env.getProperty(P + "subject-claim", "sub"),
                env.getProperty(P + "username-claim", "preferred_username"), env.getProperty(P + "name-claim", "name"),
                env.getProperty(P + "groups-claim", "groups"), Boolean.parseBoolean(env.getProperty(P + "require-mfa", "true")),
                Boolean.parseBoolean(env.getProperty(P + "create-unknown", "false")),
                Duration.ofSeconds(Long.parseLong(env.getProperty(P + "login-seconds", "600"))));
        List<String> wrong = s.problems();
        if (!wrong.isEmpty()) {
            throw new IllegalStateException("OpenID Connect sign-in is on but " + String.join("; ", wrong));
        }
        return s;
    }

    /** What is missing or unsafe, when sign-in with the provider is on. */
    public List<String> problems() {
        List<String> out = new ArrayList<>();
        if (!enabled) {
            return out;
        }
        if (issuer.isBlank()) {
            out.add(P + "issuer is not set (Entra ID: https://login.microsoftonline.com/<tenant id>/v2.0)");
        } else if (!secureOrLocal(issuer)) {
            out.add(P + "issuer must be https (http only for a provider on this machine)");
        }
        if (clientId.isBlank()) {
            out.add(P + "client-id is not set");
        }
        if (redirectUri.isBlank()) {
            out.add(P + "redirect-uri is not set (the console's /login/oidc/callback, as registered with the provider)");
        }
        return out;
    }

    static boolean secureOrLocal(String url) {
        URI u = URI.create(url);
        return "https".equals(u.getScheme()) || "http".equals(u.getScheme()) && ("localhost".equals(u.getHost()) || "127.0.0.1".equals(u.getHost()));
    }

    private static String strip(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
}
