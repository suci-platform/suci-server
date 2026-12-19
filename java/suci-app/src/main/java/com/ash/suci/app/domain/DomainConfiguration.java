// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.domain;

import com.ash.suci.app.dock.DockService;
import com.ash.suci.ontology.ShaclGate;
import io.micrometer.core.instrument.MeterRegistry;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Domain KGs (Sprint 9): the Dock's route step. The two change kinds are {@code @Component}s of this package. */
@Configuration
public class DomainConfiguration {

    @Bean
    DomainRouter domainRouter(DataSource ds, ShaclGate shacl, ObjectProvider<MeterRegistry> meters) {
        return new DomainRouter(ds, shacl, meters.getIfAvailable());
    }

    @Bean
    SmartInitializingSingleton domainRouterWiring(DockService dock, DomainRouter router) {
        return () -> dock.router(router);
    }
}
