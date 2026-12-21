// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** The sweep of leftover test databases leaves alone what is young, in use, or not named as tests name theirs. */
class TestDatabaseSweepTest {

    @Test
    void whatIsYoungOrInUseIsLeftAloneAndTheRestIsDropped() throws SQLException {
        String admin = System.getenv("SUCI_TEST_DB_URL");
        Assumptions.assumeTrue(admin != null, "SUCI_TEST_DB_URL is not set: database tests skipped");
        String user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres"), password = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        String young = "suci_sweep_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + young);
            try {
                assertEquals(0, TestDatabase.sweep(admin, user, password, "sweep", "6 hours"), "young");
                try (Connection busy = DriverManager.getConnection(admin.replaceFirst("/[^/?]*(\\?|$)", "/" + young + "$1"), user, password)) {
                    assertEquals(0, TestDatabase.sweep(admin, user, password, "sweep", "-1 seconds"), "in use: " + busy);
                }
                st.execute("SELECT pg_sleep(0.5)");                  // the server process of a closed connection takes a moment to end
                assertEquals(1, TestDatabase.sweep(admin, user, password, "sweep", "-1 seconds"), "old and unused");
            } finally {
                st.execute("DROP DATABASE IF EXISTS " + young);
            }
        }
    }
}
