// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.scim;

import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.persistence.PgScim;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** SCIM's own wiring (Sprint 8), kept out of the shared configuration class. */
@Configuration
public class ScimConfiguration {

    @Bean
    PgScim scim(DataSource ds, SuciConfig config) {
        return new PgScim(ds, config.node().id());
    }
}
