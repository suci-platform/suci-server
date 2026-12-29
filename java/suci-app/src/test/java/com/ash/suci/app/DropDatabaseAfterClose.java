// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.support.AbstractTestExecutionListener;

/**
 * Drops a server test's own database once its Spring context is closed (S13 §0, the FeedGate teardown flake). A JVM shutdown hook that drops
 * the database runs beside Spring's own hook, not after it: the context's pool, still open, reconnects as soon as {@code DROP ... WITH (FORCE)}
 * ends its connections, the drop then finds the database in use, and the database is left behind. With this listener the class is
 * {@code @DirtiesContext(classMode = AFTER_CLASS)}: the context (its pool, its sweepers, its streams) is closed first, and the database is
 * dropped after, without FORCE, so a connection something still holds fails the class by name instead of being cut and hidden.
 *
 * <p>Use: {@code @TestExecutionListeners(listeners = DropDatabaseAfterClose.class, mergeMode = MERGE_WITH_DEFAULTS)} beside
 * {@code @DirtiesContext(classMode = AFTER_CLASS)}. The database is the one {@code suci.database.url} names.
 */
public final class DropDatabaseAfterClose extends AbstractTestExecutionListener {

    private static final String URL = DropDatabaseAfterClose.class.getName() + ".url";

    /** Before every other listener, so its {@code afterTestClass} runs after all of theirs, the context's closing included. */
    @Override
    public int getOrder() {
        return 0;
    }

    @Override
    public void prepareTestInstance(TestContext t) {
        if (!t.hasAttribute(URL)) {
            t.setAttribute(URL, t.getApplicationContext().getEnvironment().getProperty("suci.database.url"));
        }
    }

    @Override
    public void afterTestClass(TestContext t) throws Exception {
        String url = (String) t.removeAttribute(URL);
        if (url == null) {
            return;
        }
        String db = url.replaceFirst("^.*/([^/?]+)(\\?.*)?$", "$1");
        if (!db.matches("suci_[a-z0-9_]+")) {
            throw new IllegalStateException("The test database " + db + " is not one a test made, so it is not dropped.");
        }
        String admin = System.getenv("SUCI_TEST_DB_URL");
        String user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres"), pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            try {
                st.execute("DROP DATABASE IF EXISTS " + db);       // PostgreSQL waits up to 5 s for backends that are ending
            } catch (SQLException inUse) {
                throw new AssertionError("The test database " + db + " could not be dropped after its server stopped: still connected: "
                        + holders(c, db) + ".", inUse);
            }
        }
    }

    private static List<String> holders(Connection c, String db) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT coalesce(nullif(application_name, ''), 'unnamed') || ' (' || state || ')' "
                + "FROM pg_stat_activity WHERE datname = ?")) {
            ps.setString(1, db);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return out;
    }
}
