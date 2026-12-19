// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.stream.Collectors;

/**
 * The one schema file, {@code db/suci-schema.sql} (ADR-019): it builds the whole database from an empty one. There are no migrations.
 * The file is packaged into this jar from the repository root, so the server, the tests and psql all run the same text.
 */
public final class SchemaFile {

    /** The schema version this build of Sūci Server expects in {@code suci.schema_info}. */
    public static final String VERSION = "0.10.0";

    private static final String RESOURCE = "/db/suci-schema.sql";

    private SchemaFile() {
    }

    /** The file's text. */
    public static String text() {
        try (InputStream in = SchemaFile.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("the schema file is not packaged: " + RESOURCE);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + RESOURCE, e);
        }
    }

    /**
     * Builds the database on an empty one, in the file's own transaction. psql commands (lines starting with a backslash) are for psql
     * only and are left out. A database that already has the schema is refused by the file itself, and nothing changes.
     */
    public static void build(Connection empty) throws SQLException {
        String sql = text().lines().filter(l -> !l.startsWith("\\")).collect(Collectors.joining("\n"));
        boolean auto = empty.getAutoCommit();
        empty.setAutoCommit(true);                 // the file has its own BEGIN and COMMIT
        try (Statement st = empty.createStatement()) {
            st.execute(sql);
        } catch (SQLException e) {
            try (Statement st = empty.createStatement()) {
                st.execute("ROLLBACK");            // leave the connection usable; the file's transaction is undone
            } catch (SQLException ignored) {
                // nothing was open
            }
            throw e;
        } finally {
            empty.setAutoCommit(auto);
        }
    }

    /** The version recorded in {@code suci.schema_info}; refuses a database built from another version of the file. */
    public static void check(Connection c) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT version FROM suci.schema_info")) {
            String found = rs.next() ? rs.getString(1) : null;
            if (!VERSION.equals(found)) {
                throw new SQLException("the database was built from schema " + found + "; this server needs " + VERSION
                        + " (build a new database from db/suci-schema.sql, ADR-019)");
            }
        }
    }
}
