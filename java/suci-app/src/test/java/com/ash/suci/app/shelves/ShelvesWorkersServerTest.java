// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.shelves;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.SchemaFile;
import com.ash.suci.shelves.NodeScope;
import com.ash.suci.shelves.PgShelves;
import com.ash.suci.shelves.Viewer;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The Shelves workers in the server: the PgShelves bean, the backfill switching a new rule on, the matcher matching an Edition published
 * after it, and the expiry closing a Study Table that fell due, all on the scheduled workers with nobody calling them.
 */
@SpringBootTest
@org.springframework.test.annotation.DirtiesContext          // its pool is given back: the test server allows 100 connections
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class ShelvesWorkersServerTest {

    static final String RULE = "{\"and\":[{\"under\":[\"ou=Risk,o=Bank\"]},{\"meta\":{\"source\":\"collected\",\"key\":\"t\",\"op\":\"eq\",\"value\":\"policy\"}}]}";
    static final CallNumber BANK = CallNumber.parse("o=Bank"), RISK = CallNumber.parse("ou=Risk,o=Bank"), CREDIT = RISK.child("ou", "Credit");
    static String admin, name, url, user, pw;
    static Path testHome;

    @Autowired
    PgShelves shelves;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_shelfw_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        try (HikariDataSource ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(BANK, NodeType.LIBRARY, "Bank");
            dir.add(RISK, NodeType.WING, "Risk");
            dir.add(CREDIT, NodeType.STACK, "Credit");
            dir.add(CREDIT.child("cn", "A"), NodeType.VOLUME, "A");
            dir.add(CREDIT.child("cn", "B"), NodeType.VOLUME, "B");
            new PgAccessControl(ds).addPrincipal("cara", PrincipalKind.USER, "Cara");
            try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
                st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-shelf', 'shelfw-1', '\\x00', '\\x00', 'LOCAL')");
            }
        }
        testHome = Files.createTempDirectory("suci-shelfw-home");
        registry.add("suci.node.id", () -> "shelfw-1");
        registry.add("suci.node.address", () -> "http://localhost:19497");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        registry.add("suci.home", testHome::toString);
        registry.add("suci.lake.root", () -> testHome.resolve("lake").toString());
        registry.add("suci.auth.token-secret", () -> "test-token-secret-0123456789abcdef-shelves");
        registry.add("suci.search.embed.models-dir", () -> testHome.resolve("no-models").toString());
        registry.add("suci.shelves.matcher-millis", () -> "200");
        registry.add("suci.shelves.backfill-millis", () -> "200");
        registry.add("suci.shelves.expire-seconds", () -> "1");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            } catch (Exception ignored) {
                // a throwaway database on a test server
            }
        }));
    }

    @AfterAll
    static void cleanUp() throws Exception {
        for (int attempt = 0; testHome != null && Files.exists(testHome) && attempt < 20; attempt++) {
            try (var all = Files.walk(testHome)) {
                for (var f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    f.toFile().setWritable(true);
                    Files.deleteIfExists(f);
                }
            } catch (java.io.IOException | java.io.UncheckedIOException e) {
                Thread.sleep(250);
            }
        }
    }

    static Viewer cara() {
        return Viewer.person("cara", NodeScope.ALL, NodeScope.ALL, false, (p, n) -> true);
    }

    /** A connection on the catalogue's schema, as the server's pool opens them. */
    static Connection connect() throws java.sql.SQLException {
        Connection c = DriverManager.getConnection(url, user, pw);
        try (Statement st = c.createStatement()) {
            st.execute("SET search_path = " + SuciConfig.SCHEMA);
        }
        return c;
    }

    static long count(String sql) throws Exception {
        try (Connection c = connect(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    static void exec(String sql) throws Exception {
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    static void await(String what, BooleanSupplier ok) throws InterruptedException {
        long until = System.nanoTime() + 30_000_000_000L;
        while (!ok.getAsBoolean()) {
            if (System.nanoTime() > until) {
                throw new AssertionError("timed out waiting for " + what);
            }
            Thread.sleep(100);
        }
    }

    static BooleanSupplier holds(String sql) {
        return () -> {
            try {
                return count(sql) > 0;
            } catch (Exception e) {
                return false;
            }
        };
    }

    /** A published Edition of {@code volume} (cn=...), straight into the catalogue: the Dock is not under test. */
    static UUID publish(String volume, int v, String meta) throws Exception {
        CallNumber cn = CREDIT.child("cn", volume);
        try (Connection c = connect()) {
            UUID card;
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, "
                    + "signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri, collected_meta) SELECT node_id, ?, ?, repeat('a', 64), '\\x00', "
                    + "'sk-shelf', '{}', 'NONE', 'delta', 's', ?, ?::jsonb FROM library_nodes WHERE ltree_path = ?::ltree RETURNING card_id")) {
                ps.setInt(1, v);
                ps.setString(2, "v=" + v + "," + cn);
                ps.setString(3, "urn:dn:" + cn + "@" + v);
                ps.setString(4, meta);
                ps.setString(5, cn.ltree());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    card = rs.getObject(1, UUID.class);
                }
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO edition_events (card_id, kind, actor) VALUES (?, 'PUBLISHED', 'test')")) {
                ps.setObject(1, card);
                ps.executeUpdate();
            }
            return card;
        }
    }

    @Test
    void theWorkersBackfillMatchAndExpireOnTheirOwn() throws Exception {
        UUID before = publish("A", 1, "{\"t\":\"policy\"}");
        UUID id = shelves.create(cara(), new PgShelves.Draft("SHELF", RISK, "Policies", null, "DYNAMIC", RULE, null)).id();
        await("the backfill to switch the rule on", () -> "ACTIVE".equals(shelves.get(cara(), id).state()));
        assertEquals(1, count("SELECT count(*) FROM shelf_matches WHERE shelf_id = '" + id + "' AND card_id = '" + before + "'"));
        UUID after = publish("B", 1, "{\"t\":\"policy\"}");
        await("the matcher to match a new Edition", holds("SELECT count(*) FROM shelf_matches WHERE card_id = '" + after + "'"));
        assertEquals(2, shelves.members(cara(), id, null, null, null, 200).members().size());
        assertEquals(1, count("SELECT count(*) FROM work_queue WHERE kind = 'shelf.match'"), "the matcher keeps its position in one row");

        UUID table = shelves.create(cara(), new PgShelves.Draft("STUDY_TABLE", null, "Mine", null, "STATIC", null, 1)).id();
        exec("UPDATE shelf_versions SET tx_to = now() WHERE shelf_id = '" + table + "' AND tx_to IS NULL");
        exec("INSERT INTO shelf_versions (shelf_id, version, name, mode, expires_at, state, active_from, created_by) SELECT shelf_id, version, name, mode, "
                + "now() - interval '1 second', state, active_from, created_by FROM shelf_versions WHERE shelf_id = '" + table + "' ORDER BY tx_from DESC LIMIT 1");
        exec("UPDATE work_queue SET available_at = now() WHERE kind = 'shelf.expire' AND payload->>'shelfId' = '" + table + "'");
        await("the expiry worker", holds("SELECT count(*) FROM audit_log WHERE action = 'shelf.expire' AND target = '" + table + "'"));
        assertTrue(count("SELECT count(*) FROM shelf_versions WHERE shelf_id = '" + table + "' AND tx_to IS NULL") == 0);
    }
}
