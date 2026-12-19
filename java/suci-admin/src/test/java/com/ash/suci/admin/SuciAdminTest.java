// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SuciAdminTest {

    record Run(int code, String out, String err) {
    }

    static Run run(String... argv) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int code = SuciAdmin.run(argv, Map.of("SUCI_SERVER", "http://127.0.0.1:9"), Path.of("/nonexistent/admin.properties"),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Run(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void helpAndMisuse() {
        assertEquals(0, run("help").code());
        assertTrue(run("help").out().contains("issue-key"));
        assertEquals(2, run().code());
        Run unknown = run("frobnicate");
        assertEquals(2, unknown.code());
        assertTrue(unknown.err().contains("no command 'frobnicate'"), unknown.err());
        assertEquals(2, run("add-person", "bot").code(), "--kind is needed");
        assertEquals(2, run("issue-key", "bot", "--days", "many").code());
        assertEquals(2, run("issue-key", "bot", "--label").code(), "--label needs a value");
    }

    @Test
    void anUnreachableServerIsSaidPlainly() {
        Run r = run("whoami");
        assertEquals(1, r.code());
        assertTrue(r.err().contains("cannot reach http://127.0.0.1:9"), r.err());
    }

    @Test
    void pathsAndQueriesAreEncoded() {
        assertEquals("ou%3DRisk%2Co%3DBank%20of%20Example", SuciAdmin.seg("ou=Risk,o=Bank of Example"));
        assertEquals("?q=a+b&files=true", SuciAdmin.query("q", "a b", "kind", null, "files", "true"));
    }
}
