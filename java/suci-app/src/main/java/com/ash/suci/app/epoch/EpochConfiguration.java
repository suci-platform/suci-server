// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.epoch;

import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.persistence.PgOntologies;
import com.ash.suci.persistence.epoch.NowAccess;
import com.ash.suci.persistence.epoch.NowBindings;
import com.ash.suci.persistence.epoch.PgEpochClock;
import com.ash.suci.persistence.epoch.VisibleNow;
import java.sql.DriverManager;
import java.util.Properties;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The epoch caches (Sprint 10, §3): one listener per node on its own connection (never one from the pool), the caches of access now, of
 * ontology bindings now, and VisibleNow. The Graph Lens and S11 search take {@link VisibleNow} and {@link NowAccess} from here.
 */
@Configuration
public class EpochConfiguration {

    /** Entries per cache: a principal's card per permission, and its rights at the nodes it asked about. */
    static final int ENTRIES = 50_000;

    @Bean(destroyMethod = "close")
    PgEpochClock epochClock(DataSource ds, SuciConfig config) {
        SuciConfig.Database db = config.database();
        return new PgEpochClock(ds, () -> {
            Properties p = new Properties();
            p.setProperty("user", db.user());
            if (db.password() != null) {
                p.setProperty("password", db.password());
            }
            p.setProperty("socketTimeout", "30");              // a ping that hangs on a silent socket fails within 30 s
            p.setProperty("currentSchema", SuciConfig.SCHEMA);
            p.setProperty("ApplicationName", "suci-epochs/" + config.node().id());
            p.setProperty("tcpKeepAlive", "true");
            return DriverManager.getConnection(db.url(), p);
        }).start();
    }

    @Bean
    NowAccess nowAccess(AccessControl access, DataSource ds, PgEpochClock clock) {
        return new NowAccess(access, ds, clock, ENTRIES);
    }

    @Bean
    NowBindings nowBindings(PgOntologies ontologies, DataSource ds, PgEpochClock clock) {
        return new NowBindings(ontologies, ds, clock, ENTRIES);
    }

    @Bean(destroyMethod = "close")
    VisibleNow visibleNow(DataSource ds, PgEpochClock clock) {
        return new VisibleNow(ds, clock).start();
    }
}
