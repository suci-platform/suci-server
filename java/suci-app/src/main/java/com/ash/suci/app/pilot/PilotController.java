// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.pilot;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.profile.DemoMark;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.identity.Identities;
import com.ash.suci.core.identity.IdentityException;
import com.ash.suci.core.identity.UserProfile;
import com.ash.suci.persistence.PgAudit;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * The pilot's two doors (S18 contract §2), both closed unless the installation runs under the demo mark: then they answer 404, as for a path that
 * does not exist. {@code POST /api/v1/admin/people/{id}/demo-password} makes a random password for a demo person, marked demo, and returns it
 * once: the kit writes it to the owner-only {@code sign-ins.txt}; the server never logs or audits it. {@code GET /api/v1/auth/demo-people} gives
 * the console's sign-in page the demo people and their roles, never a password.
 */
@RestController
public class PilotController {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String NOT_HERE = "there is no such page on this installation";

    private final boolean demo;
    private final Identities identities;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAudit audit;

    public PilotController(DemoMark mark, Identities identities, Authority authority, Entitlements entitlements, PgAudit audit) {
        this.demo = mark.signIns();      // the mark on, not production, no OpenID Connect provider
        this.identities = identities;
        this.authority = authority;
        this.entitlements = entitlements;
        this.audit = audit;
    }

    /** Only an administrator over the whole installation, only for an active person, only under the demo mark. */
    @PostMapping("/api/v1/admin/people/{id}/demo-password")
    public ResponseEntity<Map<String, Object>> demoPassword(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        requireDemo();
        String who = entitlements.requireUser(p);
        if (!authority.holds(who, "role.assign", null)) {
            audit.record(who, "principal.demo-password", id, "DENIED", false);          // S18 review, non-blocking 12
            throw new SuciException(ErrorCode.FORBIDDEN, "this needs role.assign over the installation");
        }
        if (idempotencyKey != null) {
            // S18 review B2: a stored reply would keep the password in clear and replay it, so the door takes no key at all
            throw new SuciException(ErrorCode.BAD_REQUEST, "a demo password is made once and never kept, so this request takes no Idempotency-Key");
        }
        String password = password();
        try {
            identities.setDemoPassword(id, password);
        } catch (IdentityException e) {
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no active person " + id);
        }
        audit.record(who, "principal.demo-password", id, "ALLOWED", false);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("password", password);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    /** For the console's sign-in page (its service identity): each demo person's id, name and roles. */
    @GetMapping("/api/v1/auth/demo-people")
    public List<Map<String, Object>> demoPeople(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        requireDemo();
        entitlements.requireService(p);
        List<Map<String, Object>> out = new ArrayList<>();
        for (String id : identities.demoUsernames()) {
            identities.profile(id).ifPresent(u -> out.add(view(u)));
        }
        return out;
    }

    private static Map<String, Object> view(UserProfile u) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", u.username());
        m.put("name", u.displayName());
        m.put("roles", u.roles());
        return m;
    }

    private void requireDemo() {
        if (!demo) {
            throw new SuciException(ErrorCode.NOT_FOUND, NOT_HERE);
        }
    }

    /** 144 random bits, base64url: 24 characters. */
    static String password() {
        byte[] b = new byte[18];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }
}
