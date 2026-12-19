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

    /** Set on a request the filter has vouched for as a SCIM provisioner's: the SCIM endpoints refuse every call without it. */
    public static final String SCIM_ATTRIBUTE = "suci.scim";
    private static final java.util.regex.Pattern SCIM_PATH = java.util.regex.Pattern.compile(
            "^/api/v1/scim/v2(/(ServiceProviderConfig|ResourceTypes|Schemas|Users|Groups)(/[A-Za-z0-9_.:-]{1,200})?)?/?$");
    private final com.ash.suci.persistence.PgPeople people;
    private final com.ash.suci.persistence.PgScim scim;

    public TokenFilter(SuciConfig config, com.ash.suci.persistence.PgPeople people, com.ash.suci.persistence.PgScim scim) {
        this.people = people;
        this.scim = scim;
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
        boolean scimArea = req.getRequestURI().toLowerCase(java.util.Locale.ROOT).startsWith("/api/v1/scim");
        if (!auth.enabled()) {
            if (scimArea) {
                refuse(req, res, null, "SCIM needs sign-in to be on");
                return;
            }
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
            // The one place that keeps the SCIM key to SCIM and SCIM to the SCIM key: a provisioner's key is good only on a SCIM path (read
            // strictly: no dot segments, no encoding), and nothing else may enter the SCIM area.
            boolean provisioner = scim.provisioner(who.get());
            if (provisioner != scimArea || (provisioner && (!SCIM_PATH.matcher(req.getRequestURI()).matches() || req.getRequestURI().contains("..")))) {
                refuse(req, res, who.get(), provisioner ? "a SCIM key is good only for SCIM" : "SCIM needs a provisioner's access key");
                return;
            }
            if (provisioner) {
                req.setAttribute(SCIM_ATTRIBUTE, Boolean.TRUE);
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
        if (scimArea || scim.provisioner(claims.get().subject())) {
            // a console token never calls SCIM, and a provisioner's name never works as a token
            refuse(req, res, claims.get().subject(), "SCIM takes only a provisioner's access key");
            return;
        }
        req.setAttribute(Principal.ATTRIBUTE, new Principal(claims.get().subject(), claims.get().roles()));
        chain.doFilter(req, res);
    }

    private void refuse(HttpServletRequest req, HttpServletResponse res, String who, String why) throws IOException {
        if (who != null) {
            scim.audit(who, "scim.refused", req.getMethod() + " " + req.getRequestURI().replaceAll("[\\p{Cntrl}]", "?"), "DENIED", why);
        }
        res.setStatus(403);
        if (req.getRequestURI().toLowerCase(java.util.Locale.ROOT).startsWith("/api/v1/scim")) {
            res.setContentType("application/scim+json");
            res.getWriter().write("{\"schemas\":[\"urn:ietf:params:scim:api:messages:2.0:Error\"],\"status\":\"403\",\"detail\":\"" + why + "\"}");
        } else {
            res.setContentType("application/problem+json");
            res.getWriter().write("{\"status\":403,\"code\":\"" + ErrorCode.FORBIDDEN.code() + "\",\"detail\":\"" + why + "\"}");
        }
    }
}
