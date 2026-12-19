// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.profile;

import com.ash.suci.app.changes.MakerCheckerConfiguration;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgAudit;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * What a start says about itself (Sprint 9 gate): an audit line stating whether maker-checker is on, so a period run without the second
 * person is on record; and a warning when the server's database role has no ceiling on temporary space ({@code temp_file_limit = -1}),
 * which a recursive graph path can fill. Under the production profile a missing ceiling refuses the start, unless
 * {@code suci.database.allow-unlimited-temp-files} is true; then the readiness check reports it instead.
 */
@Component
public class StartChecks {

    private static final Logger LOG = LoggerFactory.getLogger(StartChecks.class);
    static final String NO_TEMP_CEILING = "the database role has no temp_file_limit: set one at deployment (see LIMITS)";
    public static final String ALLOW_UNLIMITED_TEMP = "suci.database.allow-unlimited-temp-files";

    private final DataSource ds;
    private final PgAudit audit;
    private final PgAdminChanges changes;
    private final boolean production;
    private final boolean tempUnlimited;

    public StartChecks(DataSource ds, PgAudit audit, PgAdminChanges changes, Environment env) {
        this.ds = ds;
        this.audit = audit;
        this.changes = changes;
        this.production = ProductionProfile.production(env);
        String limit = tempFileLimit(ds);
        tempUnlimited = "-1".equals(limit);
        String refusal = refusal(env, limit);
        if (refusal != null) {
            throw new IllegalStateException(ProductionProfile.message(List.of(refusal)));
        }
    }

    /** Why the production profile refuses this start over temporary space, or null when it does not. */
    static String refusal(Environment env, String tempFileLimit) {
        if (ProductionProfile.production(env) && "-1".equals(tempFileLimit)
                && !Boolean.parseBoolean(env.getProperty(ALLOW_UNLIMITED_TEMP, "false").strip())) {
            return "the database role has no temp_file_limit (-1), so a recursive graph path may fill the database's disk. Fix: "
                    + "ALTER ROLE <role> SET temp_file_limit = '2GB', or set " + ALLOW_UNLIMITED_TEMP + "=true to accept it";
        }
        return null;
    }

    private static String tempFileLimit(DataSource ds) {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT current_setting('temp_file_limit')")) {
            rs.next();
            return rs.getString(1).strip();
        } catch (SQLException e) {
            LOG.warn("Could not read temp_file_limit: {}", e.getMessage());
            return null;
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void started() {
        try {
            audit.record("system", "admin.maker-checker", MakerCheckerConfiguration.SWITCH + "=" + changes.enabled(), "ALLOWED", false);
        } catch (RuntimeException e) {
            LOG.error("Could not write the maker-checker start line to the audit log: {}", e.getMessage());
        }
        if (tempUnlimited) {
            LOG.warn("The database role has no temp_file_limit (-1): a recursive graph path may fill the database's disk. Set one at deployment: "
                    + "ALTER ROLE <role> SET temp_file_limit = '2GB'");
        }
    }

    /** What the readiness check reports under the production profile: the missing temporary-space ceiling, if it is missing. */
    public List<String> productionProblems() {
        return production && tempUnlimited ? List.of(NO_TEMP_CEILING) : List.of();
    }
}
