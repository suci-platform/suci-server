// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.identity.Tokens;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.SchemaFile;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;
import org.springframework.test.context.DynamicPropertyRegistry;

/** A throwaway database, home and directory for the in-server embedder's server tests (S11): one writer, one reader, one Volume. */
final class InServerFixture {

    static final String SECRET = "test-token-secret-0123456789abcdef-inserver";
    static final String RISK = "ou=Risk,o=Bank", CREDIT = "ou=Credit," + RISK, VOLUME = "cn=Notes," + CREDIT;
    static final String PIN = "ca456c06b3a9505ddfd9131408916dd79290368331e7d76bb621f1cba6bc8665";

    final String admin, user, pw, name, url;
    final Path home;

    InServerFixture(DynamicPropertyRegistry registry, String prefix, Path modelsDir) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        try (HikariDataSource ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse(RISK), NodeType.WING, "Risk");
            dir.add(CallNumber.parse(CREDIT), NodeType.STACK, "Credit");
            dir.add(CallNumber.parse(VOLUME), NodeType.VOLUME, "Notes");
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(60);
            for (String[] p : List.of(new String[] {"wes", "writer", "o=Bank"}, new String[] {"rita", "reader", RISK})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                ac.assignRole(p[0], p[1], CallNumber.parse(p[2]), before, "setup");
            }
        }
        // the test's own folder under the module's target (java.io.tmpdir there), never the system's /tmp
        home = Files.createTempDirectory(prefix + "home");
        registry.add("suci.node.id", () -> "inserver-1");
        registry.add("suci.node.address", () -> "http://localhost:19495");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.dock.poll-millis", () -> "200");
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.search.embed.models-dir", modelsDir::toString);
        registry.add("suci.search.embed.passage-threads", () -> "2");
    }

    void drop() {
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        } catch (Exception ignored) {
            // a throwaway database on a test server
        }
        try (var all = Files.walk(home)) {
            for (Path f : all.sorted(Comparator.reverseOrder()).toList()) {
                f.toFile().setWritable(true);
                Files.deleteIfExists(f);
            }
        } catch (Exception ignored) {
            // the module's target folder; mvn clean removes it
        }
    }

    static String bearer(String sub) {
        return "Bearer " + Tokens.mint(sub, List.of(), Instant.now().plusSeconds(3600), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    List<String> sql(String query) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, pw); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(query)) {
            List<String> out = new ArrayList<>();
            while (rs.next()) {
                out.add(rs.getString(1));
            }
            return out;
        }
    }

    /**
     * The models folder with the real files: {@code SUCI_TEST_MODELS_DIR}, else {@code suci-models} beside the checkout. When the model is not there the
     * test is skipped, or fails with {@code SUCI_TEST_REQUIRE_MODELS=1}.
     */
    static Path realModels() {
        String set = System.getenv("SUCI_TEST_MODELS_DIR");
        Path dir = set != null && !set.isBlank() ? Path.of(set.strip()).toAbsolutePath() : null;
        for (Path p = Path.of("").toAbsolutePath(); dir == null && p != null; p = p.getParent()) {
            if (Files.isRegularFile(p.resolve("models").resolve("multilingual-e5-small").resolve("pieces.json"))) {
                dir = p.resolveSibling("suci-models");
            }
        }
        if (dir == null || !Files.isDirectory(dir.resolve("multilingual-e5-small"))) {
            String why = "no multilingual-e5-small in " + dir + " (set SUCI_TEST_MODELS_DIR)";
            if ("1".equals(System.getenv("SUCI_TEST_REQUIRE_MODELS"))) {
                throw new AssertionError(why);
            }
            Assumptions.abort(why);
        }
        return dir;
    }
}
