// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence.epoch;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.SchemaFile;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;

/**
 * A database for the epoch tests and the "nodes" that share it: each node is its own pool, its own epoch listener (a dedicated connection
 * named {@code suci-epochs-<node>}, so a test can terminate it), its own {@link NowAccess} and {@link VisibleNow}. On the relay's
 * PostgreSQL when {@code SUCI_TEST_RELAY_DB_URL} is set: VisibleNow's cursor waits for the server-wide snapshot horizon, which another
 * build's long transaction on the shared server would hold back.
 */
final class EpochWorld implements AutoCloseable {

    static final CallNumber BANK = CallNumber.parse("o=Bank");
    static final int WINGS = 3;
    static final int STACKS = 4;
    static final int VOLUMES_PER_STACK = 3;

    final String admin;
    final String user;
    final String password;
    final String name = "suci_ep_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    final String url;
    final HikariDataSource ds;
    final AccessControl direct;
    final List<CallNumber> wings = new ArrayList<>();
    final List<CallNumber> stacks = new ArrayList<>();
    final List<UUID> volumes = new ArrayList<>();
    private final List<Node> nodes = new ArrayList<>();

    /** One server's view of the shared database. */
    final class Node implements AutoCloseable {
        final String id;
        final HikariDataSource ds;
        final PgEpochClock clock;
        final NowAccess access;
        final VisibleNow visible;

        Node(String id, boolean start) {
            this.id = id;
            this.ds = Database.open(new SuciConfig.Database(url, user, password, 4), id);
            this.clock = new PgEpochClock(ds, () -> listener(id));
            this.access = new NowAccess(direct, ds, clock, 10_000);
            this.visible = new VisibleNow(ds, clock, Duration.ofSeconds(20), Duration.ofMillis(500));
            if (start) {
                clock.start();
                visible.start();
            }
        }

        /** Ends this node's listener connection from the server side, as a failover or a network cut would. */
        int killListener() throws SQLException {
            try (Connection c = EpochWorld.this.ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                    "SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity WHERE application_name = 'suci-epochs-" + id + "' AND datname = current_database()")) {
                rs.next();
                return rs.getInt(1);
            }
        }

        @Override
        public void close() {
            visible.close();
            clock.close();
            ds.close();
        }
    }

    EpochWorld() throws SQLException {
        String main = System.getenv("SUCI_TEST_DB_URL");
        admin = System.getenv().getOrDefault("SUCI_TEST_RELAY_DB_URL", main);
        Assumptions.assumeTrue(admin != null, "SUCI_TEST_DB_URL is not set: database tests skipped");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        password = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, password)) {
            SchemaFile.build(c);
        }
        ds = Database.open(new SuciConfig.Database(url, user, password, 6), "mutator");
        direct = new PgAccessControl(ds);
        PgDirectory dir = new PgDirectory(ds);
        dir.add(BANK, NodeType.LIBRARY, "Bank");
        for (int w = 0; w < WINGS; w++) {
            CallNumber wing = CallNumber.parse("ou=W" + w + ",o=Bank");
            dir.add(wing, NodeType.WING, "W" + w);
            wings.add(wing);
        }
        for (int s = 0; s < STACKS; s++) {
            CallNumber stack = CallNumber.parse("ou=S" + s + "," + wings.get(s % WINGS));
            dir.add(stack, NodeType.STACK, "S" + s);
            stacks.add(stack);
            for (int v = 0; v < VOLUMES_PER_STACK; v++) {
                volumes.add(dir.add(CallNumber.parse("cn=V" + s + "-" + v + "," + stack), NodeType.VOLUME, "V" + s + "-" + v).id());
            }
        }
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
        }
        for (String u : List.of("root", "u0", "u1", "u2", "u3", "u4", "u5")) {
            direct.addPrincipal(u, PrincipalKind.USER, u);
        }
        for (String g : List.of("g0", "g1", "g2")) {
            direct.addPrincipal(g, PrincipalKind.GROUP, g);
        }
    }

    Node node(String id, boolean start) {
        Node n = new Node(id, start);
        nodes.add(n);
        return n;
    }

    Connection listener(String id) throws SQLException {
        Properties p = new Properties();
        p.setProperty("user", user);
        p.setProperty("password", password);
        p.setProperty("socketTimeout", "30");
        p.setProperty("currentSchema", "suci");
        p.setProperty("ApplicationName", "suci-epochs-" + id);
        return DriverManager.getConnection(url, p);
    }

    @Override
    public void close() throws SQLException {
        for (Node n : nodes) {
            n.close();
        }
        ds.close();
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        }
    }
}
