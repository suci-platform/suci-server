// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.scim;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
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
 * through the ordinary role approval), then its key. Each step needs role.manage over the installation. The principal and the proposal are
 * made in one transaction, and the key is issued only once the role is in force, so a key can never exist for a client nobody approved.
 * Revoking here reaches only a provisioner's keys. Every refusal is audited DENIED.
 */
@RestController
public class ScimProvisionerController {

    private static final Pattern NAME = Pattern.compile("^[a-z0-9][a-z0-9._-]{1,63}$");
    private final PgPeople people;
    private final PgScim scim;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAudit audit;

    public ScimProvisionerController(PgPeople people, PgScim scim, Authority authority, Entitlements entitlements, PgAudit audit) {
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
        String action = "scim.provisioner.create";
        String name = req == null || req.name() == null ? "" : req.name().strip();
        String who = manager(p, action, name);
        if (!NAME.matcher(name).matches()) {
            throw deny(who, action, name, ErrorCode.BAD_REQUEST, "a name is 2 to 64 lowercase letters, digits, '.', '_' or '-'");
        }
        if (people.person(name).isPresent() || scim.provisioner(name)) {
            throw deny(who, action, name, ErrorCode.CONFLICT, "there is a principal " + name + " already");
        }
        UUID change;
        try {
            change = scim.createProvisioner(who, name);
        } catch (PgScim.Refusal e) {
            throw deny(who, action, name, ErrorCode.CONFLICT, e.getMessage());
        } catch (RuntimeException e) {
            audit.record(who, action, name + ": " + e.getClass().getSimpleName(), "FAILED", false);
            throw e;
        }
        audit.record(who, action, name, "ALLOWED", false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("principal", name);
        out.put("changeId", change);
        out.put("state", "PROPOSED");
        out.put("note", "a second person holding change.approve approves it: suci-admin approve " + change + "; then issue the key");
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(out);
    }

    @PostMapping("/api/v1/admin/scim/provisioners/{name}/keys")
    public ResponseEntity<Map<String, Object>> issue(@PathVariable("name") String name, @RequestBody NewKey req, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String action = "scim.key.issue";
        String who = manager(p, action, name);
        if (!scim.provisioner(name)) {
            throw deny(who, action, name, ErrorCode.CONFLICT, name + " is not an approved SCIM provisioner (the provisioner role needs its second approver first)");
        }
        int days = req == null || req.days() == null ? 90 : req.days();
        if (days < 1 || days > 365) {
            throw deny(who, action, name, ErrorCode.BAD_REQUEST, "a key lasts 1 to 365 days");
        }
        String label = req == null || req.label() == null || req.label().isBlank() ? "scim key" : req.label().strip();
        if (label.length() > 100) {
            throw deny(who, action, name, ErrorCode.BAD_REQUEST, "a label is up to 100 characters");
        }
        PgPeople.Issued issued = people.issueKey(name, label, days, who);
        audit.record(who, action, issued.key().keyId() + " for " + name + " (" + days + " days)", "ALLOWED", false);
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
        String action = "scim.key.revoke";
        String who = manager(p, action, keyId + " of " + name);
        // only a provisioner's key: anyone else's key is not this endpoint's to revoke, and answers as if it did not exist
        PgPeople.Key k = scim.provisionerOrProposed(name) ? people.key(keyId).filter(x -> x.principal().equals(name)).orElse(null) : null;
        if (k == null) {
            throw deny(who, action, keyId + " of " + name, ErrorCode.NOT_FOUND, "there is no such key");
        }
        if (k.revokedAt() == null) {
            people.revokeKey(keyId, who);
            audit.record(who, action, keyId + " of " + name, "ALLOWED", false);
        }
        return Map.of("keyId", keyId, "principal", name, "state", "REVOKED");
    }

    private String manager(Principal p, String action, String target) {
        String who = entitlements.requireUser(p);
        try {
            authority.require(who, "role.manage", null);
        } catch (SuciException e) {
            audit.record(who, action, target, "DENIED", false);
            throw e;
        }
        return who;
    }

    private SuciException deny(String who, String action, String target, ErrorCode code, String message) {
        audit.record(who, action, target + ": " + message, "DENIED", false);
        return new SuciException(code, message + (message.endsWith(".") ? "" : "."));
    }
}
