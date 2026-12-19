// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.persistence.SchemaFile;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** {@code suci-admin graph load}: straight to the database, in both modes, and refused cleanly when misused. */
class GraphLoadCommandTest {

    private static int run(ByteArrayOutputStream out, ByteArrayOutputStream err, String... argv) {
        return SuciAdmin.run(argv, Map.of(), Path.of("no-such-settings-file"), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @Test
    void loadsAFileInRebuildAndThenIncrementalMode() throws Exception {
        String admin = System.getenv("SUCI_TEST_DB_URL");
        Assumptions.assumeTrue(admin != null, "SUCI_TEST_DB_URL is not set: database tests skipped");
        String user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        String pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        String name = "suci_ad_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        Path dir = Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")), "admin-load");
        Path f = dir.resolve("g.nq");
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        try {
            try (Connection c = DriverManager.getConnection(url, user, pw)) {
                SchemaFile.build(c);
                try (Statement st = c.createStatement()) {     // reference data goes into a Domain KG (Sprint 9), placed at its node
                    st.execute("INSERT INTO suci.library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) "
                            + "VALUES ('o=Bank', 'Bank', '{o}', 'LIBRARY', 'Bank')");
                    st.execute("INSERT INTO suci.domain_kgs (slug, iri, display_name, node_id, created_by) "
                            + "SELECT 'x', 'urn:kg:x', 'X', node_id, 'test' FROM suci.library_nodes");
                }
            }
            Files.writeString(f, "<http://e/a> <http://e/p> \"1\" <urn:kg:x> .\n<http://e/a> <http://e/p> <http://e/b> <urn:kg:x> .\n");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            assertEquals(0, run(out, err, "graph", "load", f.toString(), "--rebuild", "--workers", "2", "--db-url", url, "--db-user", user, "--db-password", pw), err.toString());
            assertTrue(out.toString(StandardCharsets.UTF_8).contains("rebuild load: 2 quads read, 2 added"), out.toString(StandardCharsets.UTF_8));
            Files.writeString(f, "<http://e/c> <http://e/p> \"1\" <urn:kg:x> .\n");
            out.reset();
            assertEquals(0, run(out, err, "graph", "load", f.toString(), "--db-url", url, "--db-user", user, "--db-password", pw), err.toString());
            assertTrue(out.toString(StandardCharsets.UTF_8).contains("incremental load: 1 quads read, 1 added"), out.toString(StandardCharsets.UTF_8));
            try (Connection c = DriverManager.getConnection(url, user, pw); Statement st = c.createStatement();
                    ResultSet rs = st.executeQuery("SELECT count(*) FROM suci.rdf_quads")) {
                rs.next();
                assertEquals(3, rs.getInt(1));
            }
            try (Connection c = DriverManager.getConnection(url, user, pw); Statement st = c.createStatement();
                    ResultSet rs = st.executeQuery("SELECT tier || ' ' || ltree_path || ' ' || (kg_id IS NOT NULL) || ' ' || (card_id IS NULL) FROM suci.rdf_graphs")) {
                rs.next();
                assertEquals("DOMAIN Bank true true", rs.getString(1), "reference data: the KG's, at its node, with no card");
            }
            // a rebuild on a store that has statements is refused in one sentence, exit 1
            err.reset();
            assertEquals(1, run(out, err, "graph", "load", f.toString(), "--rebuild", "--db-url", url, "--db-user", user, "--db-password", pw));
            assertTrue(err.toString(StandardCharsets.UTF_8).contains("needs an empty store"), err.toString());
        } finally {
            try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            }
            try (var w = Files.walk(dir)) {
                w.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    @Test
    void withoutADatabaseItAsksForOne() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertEquals(2, run(out, err, "graph", "load", "x.nq"));
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("needs the database"));
        assertEquals(2, run(out, err, "graph", "bogus"));
    }
}
