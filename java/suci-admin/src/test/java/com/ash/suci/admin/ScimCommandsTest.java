// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** {@code suci-admin scim provisioner ...} against a stand-in server: the requests it sends and what it says. */
class ScimCommandsTest {

    HttpServer server;
    final List<String> seen = new ArrayList<>();

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String path = ex.getRequestURI().getPath();
            seen.add(ex.getRequestMethod() + " " + path + " " + body + " auth=" + ex.getRequestHeaders().getFirst("Authorization"));
            String res = path.endsWith("/revoke") ? "{\"keyId\":\"ak_1\",\"state\":\"REVOKED\"}"
                    : path.endsWith("/keys") ? "{\"keyId\":\"ak_1\",\"principal\":\"entra\",\"expiresAt\":\"2027-01-01\",\"token\":\"suci_ak_SECRET\",\"note\":\"only time\"}"
                    : "{\"principal\":\"entra\",\"changeId\":\"c-1\",\"state\":\"PROPOSED\"}";
            byte[] b = res.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(path.endsWith("/provisioners") ? 202 : 200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    int run(ByteArrayOutputStream out, String... argv) {
        return SuciAdmin.run(argv, Map.of("SUCI_SERVER", "http://127.0.0.1:" + server.getAddress().getPort(), "SUCI_KEY", "suci_ak_admin"),
                Path.of("/nonexistent/admin.properties"), new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(new ByteArrayOutputStream()));
    }

    @Test
    void createProposesAndSaysWhoApproves() {
        var out = new ByteArrayOutputStream();
        assertEquals(0, run(out, "scim", "provisioner", "create", "--name", "entra"));
        String text = out.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("suci-admin approve c-1") && text.contains("second person"), text);
        assertTrue(seen.get(0).startsWith("POST /api/v1/admin/scim/provisioners {\"name\":\"entra\"}"), seen.get(0));
    }

    @Test
    void keyIsShownOnceAndRevoked() {
        var out = new ByteArrayOutputStream();
        assertEquals(0, run(out, "scim", "provisioner", "key", "--name", "entra", "--days", "30"));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("suci_ak_SECRET"));
        assertTrue(seen.get(0).contains("POST /api/v1/admin/scim/provisioners/entra/keys") && seen.get(0).contains("\"days\":30"), seen.get(0));
        var out2 = new ByteArrayOutputStream();
        assertEquals(0, run(out2, "scim", "provisioner", "key", "revoke", "--name", "entra", "ak_1"));
        assertTrue(seen.get(1).startsWith("POST /api/v1/admin/scim/provisioners/entra/keys/ak_1/revoke"), seen.get(1));
        assertTrue(out2.toString(StandardCharsets.UTF_8).contains("revoked"));
    }

    @Test
    void misuseIsRefusedBeforeAnyCall() {
        var out = new ByteArrayOutputStream();
        assertEquals(2, run(out, "scim", "provisioner", "create"));
        assertEquals(2, run(out, "scim", "frob", "create"));
        assertEquals(2, run(out, "scim", "provisioner", "key", "--name", "e", "--days", "many"));
        assertEquals(2, run(out, "scim", "provisioner", "key", "revoke", "--name", "e"));
        assertEquals(2, run(out, "scim", "provisioner", "nope"));
        assertTrue(seen.isEmpty(), seen.toString());
    }
}
