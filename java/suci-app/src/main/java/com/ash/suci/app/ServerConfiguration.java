// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app;

import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.identity.Identities;
import com.ash.suci.app.settings.SecretFiles;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgCatalog;
import com.ash.suci.persistence.PgConfigOverrides;
import com.ash.suci.persistence.PgOidc;
import com.ash.suci.app.oidc.OidcClient;
import com.ash.suci.app.oidc.OidcSettings;
import com.ash.suci.persistence.PgRoleViews;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgCluster;
import com.ash.suci.persistence.PgIdentities;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The server's parts: its configuration (the {@code suci.*} properties), the database pool and the PostgreSQL stores. */
@Configuration
public class ServerConfiguration {

    /** The {@code suci.*} properties (application.yaml, the site file, the settings files, environment, command line), checked. */
    @Bean
    @ConditionalOnMissingBean
    SuciConfig suciConfig(Environment env) {
        Map<String, String> flat = Binder.get(env).bind(SuciConfig.PREFIX, Bindable.mapOf(String.class, String.class)).orElse(Map.of());
        return SuciConfig.fromProperties(SecretFiles.resolve(flat));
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
    PgAudit audit(DataSource ds, SuciConfig config) {
        return new PgAudit(ds, config.node().id());
    }

    @Bean
    OidcSettings oidcSettings(Environment env) {
        return OidcSettings.from(env);
    }

    @Bean
    OidcClient oidcClient(OidcSettings settings) {
        return new OidcClient(settings);
    }

    @Bean
    PgOidc oidc(DataSource ds) {
        return new PgOidc(ds);
    }

    @Bean
    PgRoleViews roleViews(DataSource ds) {
        return new PgRoleViews(ds);
    }

    @Bean
    PgCatalog catalog(DataSource ds) {
        return new PgCatalog(ds);
    }

    @Bean
    PgConfigOverrides configOverrides(DataSource ds) {
        return new PgConfigOverrides(ds);
    }

    @Bean
    @ConditionalOnMissingBean
    Cluster cluster(DataSource ds) {
        return new PgCluster(ds);
    }
}
