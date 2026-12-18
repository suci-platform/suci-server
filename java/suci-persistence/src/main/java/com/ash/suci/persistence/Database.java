// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import com.ash.suci.core.config.SuciConfig;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;

/** The Card Catalog's connection pool. Every connection uses the schema {@code suci} only (never {@code public}, ADR-019). */
public final class Database {

    private Database() {
    }

    /** Opens the pool and checks that the database was built from the schema file this server expects. */
    public static HikariDataSource open(SuciConfig.Database db, String nodeId) {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl(db.url());
        hc.setUsername(db.user());
        hc.setPassword(db.password());
        hc.setMaximumPoolSize(db.poolSize());
        hc.setPoolName("suci-" + nodeId);
        hc.addDataSourceProperty("currentSchema", SuciConfig.SCHEMA);       // search_path = suci, nothing else
        hc.addDataSourceProperty("ApplicationName", "suci-server/" + nodeId);
        hc.setConnectionInitSql("SET search_path = " + SuciConfig.SCHEMA);
        HikariDataSource ds = new HikariDataSource(hc);
        try (Connection c = ds.getConnection()) {
            SchemaFile.check(c);
        } catch (SQLException e) {
            ds.close();
            throw new IllegalStateException("database not usable: " + e.getMessage(), e);
        }
        return ds;
    }
}
