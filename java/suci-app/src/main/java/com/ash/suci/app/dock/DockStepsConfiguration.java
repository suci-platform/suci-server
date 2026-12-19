// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.dock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Hands the Dock every {@link DockStep} and {@link DockJob} bean (Sprint 10), once all beans exist and before the workers start, so a lane
 * adds a step or a job as a bean in its own package and nobody edits the Dock or the server's configuration.
 */
@Configuration
public class DockStepsConfiguration {

    @Bean
    SmartInitializingSingleton dockStepsWiring(DockService dock, ObjectProvider<DockStep> steps, ObjectProvider<DockJob> jobs) {
        return () -> dock.register(steps.orderedStream().toList(), jobs.orderedStream().toList());
    }
}
