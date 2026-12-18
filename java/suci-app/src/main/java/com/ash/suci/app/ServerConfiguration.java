// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app;

import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.identity.Identities;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgCluster;
import com.ash.suci.persistence.PgIdentities;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The server's parts: its configuration ({@code -Dsuci.config}), the database pool and the PostgreSQL stores. */
@Configuration
public class ServerConfiguration {

    @Bean
    @ConditionalOnMissingBean
    SuciConfig suciConfig() {
        return SuciConfig.load();
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(DataSource.class)
    DataSource dataSource(SuciConfig config) {
        return Database.open(config.database(), config.node().id());
    }

    @Bean
    @ConditionalOnMissingBean
    Identities identities(DataSource ds) {
        return new PgIdentities(ds);
    }

    @Bean
    @ConditionalOnMissingBean
    AccessControl accessControl(DataSource ds) {
        return new PgAccessControl(ds);
    }

    @Bean
    @ConditionalOnMissingBean
    Cluster cluster(DataSource ds) {
        return new PgCluster(ds);
    }
}
