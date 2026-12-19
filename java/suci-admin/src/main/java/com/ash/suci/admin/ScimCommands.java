// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;

/**
 * {@code suci-admin scim provisioner ...}: sets up the identity provider's SCIM client. Creating it proposes its role, and a second
 * person approves (the usual {@code suci-admin approve}); the key is issued only after that, and shown once.
 */
final class ScimCommands {

    static final String USAGE = """
              scim provisioner create --name NAME             the SCIM client (a service); its role waits for a second approver
              scim provisioner key --name NAME [--days N] [--label TEXT]    its key, once the role is approved (shown once)
              scim provisioner key revoke --name NAME KEY_ID
            """;
    private static final ObjectMapper JSON = new ObjectMapper();
    private final SuciAdmin admin;

    ScimCommands(SuciAdmin admin) {
        this.admin = admin;
    }

    void run(SuciAdmin.Args a) throws IOException, InterruptedException {
        if (!"provisioner".equals(a.required("provisioner"))) {
            throw new SuciAdmin.Misuse("scim takes: provisioner create | key | key revoke");
        }
        String verb = a.required("create, key or key revoke");
        String base = "/api/v1/admin/scim/provisioners";
        switch (verb) {
            case "create" -> {
                String name = a.requiredOption("name");
                JsonNode r = admin.call("POST", base, JSON.createObjectNode().put("name", name));
                admin.show(r, () -> {
                    admin.out.println("created " + r.path("principal").asText() + ". Its provisioner role is proposed: change " + r.path("changeId").asText());
                    admin.out.println("A second person holding change.approve runs:  suci-admin approve " + r.path("changeId").asText());
                    admin.out.println("Then:  suci-admin scim provisioner key --name " + r.path("principal").asText());
                });
            }
            case "key" -> {
                if (!a.positional.isEmpty() && "revoke".equals(a.positional.peek())) {
                    a.positional.pop();
                    String name = a.requiredOption("name");
                    admin.done(admin.call("POST", base + "/" + SuciAdmin.seg(name) + "/keys/" + SuciAdmin.seg(a.required("KEY_ID")) + "/revoke", JSON.createObjectNode()), "revoked");
                    return;
                }
                String name = a.requiredOption("name");
                ObjectNode body = JSON.createObjectNode().put("label", a.option("label"));
                if (a.option("days") != null) {
                    body.put("days", a.number("days"));
                }
                JsonNode k = admin.call("POST", base + "/" + SuciAdmin.seg(name) + "/keys", body);
                admin.show(k, () -> {
                    admin.out.println("key " + k.path("keyId").asText() + " for " + k.path("principal").asText() + ", until " + k.path("expiresAt").asText());
                    admin.out.println();
                    admin.out.println("  " + k.path("token").asText());
                    admin.out.println();
                    admin.out.println(k.path("note").asText());
                });
            }
            default -> throw new SuciAdmin.Misuse("scim provisioner takes: create | key | key revoke");
        }
    }
}
