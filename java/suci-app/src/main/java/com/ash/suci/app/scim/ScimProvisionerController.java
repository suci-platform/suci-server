// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.scim;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AccessException;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgPeople;
import com.ash.suci.persistence.PgScim;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Setting up the identity provider's SCIM client: a SERVICE principal, the provisioner role (proposed here, approved by a second person
 * through the ordinary role approval), then its key. Each step needs role.manage over the installation. The key is issued only once the
 * role is in force, so a key can never exist for a client nobody approved.
 */
@RestController
public class ScimProvisionerController {

    private static final Pattern NAME = Pattern.compile("^[a-z0-9][a-z0-9._-]{1,63}$");
    private final AccessControl access;
    private final PgPeople people;
    private final PgScim scim;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAudit audit;

    public ScimProvisionerController(AccessControl access, PgPeople people, PgScim scim, Authority authority, Entitlements entitlements, PgAudit audit) {
        this.access = access;
        this.people = people;
        this.scim = scim;
        this.authority = authority;
        this.entitlements = entitlements;
        this.audit = audit;
    }

    public record Create(String name) {
    }

    public record NewKey(Integer days, String label) {
    }

    @PostMapping("/api/v1/admin/scim/provisioners")
    public ResponseEntity<Map<String, Object>> create(@RequestBody Create req, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = manager(p);
        String name = req.name() == null ? "" : req.name().strip();
        if (!NAME.matcher(name).matches()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "a name is 2 to 64 lowercase letters, digits, '.', '_' or '-'");
        }
        if (people.person(name).isPresent() || scim.provisioner(name)) {
            throw new SuciException(ErrorCode.CONFLICT, "there is a principal " + name + " already");
        }
        UUID change;
        try {
            access.addPrincipal(name, PrincipalKind.SERVICE, "SCIM provisioner " + name);
            change = access.proposeRole(name, "provisioner", null, "SCIM provisioner for the identity provider", who);
        } catch (AccessException e) {
            throw new SuciException(ErrorCode.CONFLICT, e.getMessage());
        }
        audit.record(who, "scim.provisioner.create", name, "ALLOWED", false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("principal", name);
        out.put("changeId", change);
        out.put("state", "PROPOSED");
        out.put("note", "a second person holding change.approve approves it: suci-admin approve " + change + "; then issue the key");
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(out);
    }

    @PostMapping("/api/v1/admin/scim/provisioners/{name}/keys")
    public ResponseEntity<Map<String, Object>> issue(@PathVariable("name") String name, @RequestBody NewKey req, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = manager(p);
        if (!scim.provisioner(name)) {
            throw new SuciException(ErrorCode.CONFLICT, name + " is not an approved SCIM provisioner (the provisioner role needs its second approver first)");
        }
        int days = req.days() == null ? 90 : req.days();
        if (days < 1 || days > 365) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "a key lasts 1 to 365 days");
        }
        String label = req.label() == null || req.label().isBlank() ? "scim key" : req.label().strip();
        if (label.length() > 100) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "a label is up to 100 characters");
        }
        PgPeople.Issued issued = people.issueKey(name, label, days, who);
        audit.record(who, "scim.key.issue", issued.key().keyId() + " for " + name + " (" + days + " days)", "ALLOWED", false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("keyId", issued.key().keyId());
        out.put("principal", name);
        out.put("expiresAt", issued.key().expiresAt());
        out.put("token", issued.token());
        out.put("note", "This is the only time the key is shown. Give it to the identity provider as its SCIM bearer token; revoke it if it may have leaked.");
        return ResponseEntity.status(HttpStatus.CREATED).body(out);
    }

    @PostMapping("/api/v1/admin/scim/provisioners/{name}/keys/{key}/revoke")
    public Map<String, Object> revoke(@PathVariable("name") String name, @PathVariable("key") String keyId, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = manager(p);
        PgPeople.Key k = people.key(keyId).filter(x -> x.principal().equals(name))
                .orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, "there is no such key"));
        if (k.revokedAt() == null) {
            people.revokeKey(keyId, who);
            audit.record(who, "scim.key.revoke", keyId + " of " + name, "ALLOWED", false);
        }
        return Map.of("keyId", keyId, "principal", name, "state", "REVOKED");
    }

    private String manager(Principal p) {
        String who = entitlements.requireUser(p);
        authority.require(who, "role.manage", null);
        return who;
    }
}
