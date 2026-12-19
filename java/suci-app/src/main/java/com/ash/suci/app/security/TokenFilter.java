// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.security;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.identity.Tokens;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Every API call carries the console's short-lived HS256 token ({@code Authorization: Bearer}), as in Drishti; the filter verifies it and
 * sets the {@link Principal}. Open without a token: health and the cluster map (the console needs them to find a server). With
 * {@code auth.enabled: false} (development) every call acts as the development user.
 */
@Component
@org.springframework.core.annotation.Order(10)
public class TokenFilter extends OncePerRequestFilter {

    public static final String DEV_USER = "suci-dev-admin";   // the development user when sign-in is off (the seed admin's name)
    private final SuciConfig.Auth auth;
    private final byte[] secret;

    private final com.ash.suci.persistence.PgPeople people;

    public TokenFilter(SuciConfig config, com.ash.suci.persistence.PgPeople people) {
        this.people = people;
        this.auth = config.auth();
        this.secret = auth.tokenSecret().getBytes(StandardCharsets.UTF_8);
    }

    static boolean open(String path) {
        return path.startsWith("/api/v1/health") || path.equals("/api/v1/cluster");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) {
        return !req.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        if (open(req.getRequestURI())) {
            chain.doFilter(req, res);
            return;
        }
        if (!auth.enabled()) {
            req.setAttribute(Principal.ATTRIBUTE, new Principal(DEV_USER, List.of("*", "service")));
            chain.doFilter(req, res);
            return;
        }
        String h = req.getHeader("Authorization");
        if (h != null && h.startsWith("Bearer suci_ak_")) {
            // an access key: an agent's Library Card, or a person's key for the CLI; it carries no rights of its own
            Optional<String> who = people.authenticate(h.substring(7).strip());
            if (who.isEmpty()) {
                res.setStatus(401);
                res.setContentType("application/problem+json");
                res.getWriter().write("{\"status\":401,\"code\":\"" + ErrorCode.UNAUTHENTICATED.code() + "\",\"detail\":\"this key is unknown, expired or revoked\"}");
                return;
            }
            req.setAttribute(Principal.ATTRIBUTE, new Principal(who.get(), List.of()));
            chain.doFilter(req, res);
            return;
        }
        Optional<Tokens.Claims> claims = h != null && h.startsWith("Bearer ") ? Tokens.verify(h.substring(7), secret, Instant.now()) : Optional.empty();
        if (claims.isEmpty()) {
            res.setStatus(401);
            res.setContentType("application/problem+json");
            res.getWriter().write("{\"status\":401,\"code\":\"" + ErrorCode.UNAUTHENTICATED.code() + "\",\"detail\":\"a valid token is required\"}");
            return;
        }
        if (people.deactivated(claims.get().subject())) {
            // a token outlives a deactivation by up to its lifetime unless it is checked here, on every request
            res.setStatus(401);
            res.setContentType("application/problem+json");
            res.getWriter().write("{\"status\":401,\"code\":\"" + ErrorCode.UNAUTHENTICATED.code() + "\",\"detail\":\"a valid token is required\"}");
            return;
        }
        req.setAttribute(Principal.ATTRIBUTE, new Principal(claims.get().subject(), claims.get().roles()));
        chain.doFilter(req, res);
    }
}
