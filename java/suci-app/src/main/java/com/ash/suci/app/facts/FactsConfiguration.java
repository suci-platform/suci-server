// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.facts;

import com.ash.suci.dock.lake.LakeEditions;
import com.ash.suci.dock.lake.LakeTables;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.persistence.PgFacts;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Facts and tables (Sprint 10), wired in their own package: the facts store, the lake copies and their after-publish job. The lake copies are
 * on unless {@code suci.lake.tables.enabled} is false.
 */
@Configuration
public class FactsConfiguration {

    public static final String ENABLED = "suci.lake.tables.enabled";

    @Bean
    PgFacts pgFacts(DataSource ds) {
        return new PgFacts(ds);
    }

    @Bean
    LakeTables lakeTables(LakeEditions lake, DataSource ds) {
        return new LakeTables(lake, library -> lock(ds, library));
    }

    @Bean
    TablesJob tablesJob(PgFacts facts, LakeTables lake, PgEditionKeys keys, Environment env) {
        return new TablesJob(facts, lake, keys, env.getProperty(ENABLED, Boolean.class, true));
    }

    /**
     * One Library's lake tables, locked across nodes while a commit runs: a transaction-scoped advisory lock, so it is let go when the
     * connection's transaction ends however the commit ends, and never stays with a pooled connection.
     */
    static AutoCloseable lock(DataSource ds, java.util.UUID library) {
        Connection c = null;
        try {
            c = ds.getConnection();
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
                ps.setString(1, "suci-lake-tables:" + library);
                ps.execute();
            }
        } catch (SQLException e) {
            if (c != null) {
                try {
                    c.close();
                } catch (SQLException ignored) {
                    // the pool discards a connection that fails to close
                }
            }
            throw new IllegalStateException("the lake tables' lock could not be taken: " + e.getMessage(), e);
        }
        Connection held = c;
        return () -> {
            try (held) {
                held.rollback();
            }
        };
    }
}
