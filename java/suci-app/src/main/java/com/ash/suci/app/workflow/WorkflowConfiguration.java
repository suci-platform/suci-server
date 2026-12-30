// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.workflow;

import com.ash.suci.app.dock.DockService;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.records.store.RecordsStore;
import com.ash.suci.records.workflow.PgRecordTasks;
import com.ash.suci.records.workflow.PgWorkflows;
import com.ash.suci.records.workflow.WorkflowChanges;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires review workflows (S17 §7): the store, the workflow.bind change kind, the S17 task reader and the Dock's review gate. */
@Configuration
public class WorkflowConfiguration {

    @Bean
    PgWorkflows workflows(RecordsStore recordsStore, PgAdminChanges adminChanges, AccessControl accessControl, PgDock dock) {
        return new PgWorkflows(recordsStore, adminChanges, accessControl, dock);
    }

    @Bean
    PgRecordTasks recordTasks(RecordsStore recordsStore, AccessControl accessControl) {
        return new PgRecordTasks(recordsStore, accessControl);
    }

    @Bean
    ChangeHandler workflowBindChange(RecordsStore recordsStore) {
        return new WorkflowChanges(recordsStore);
    }

    /** Before the Dock's workers start; until then the graph step waits. */
    @Bean
    SmartInitializingSingleton reviewGateWiring(DockService dock, PgWorkflows workflows) {
        return () -> dock.reviewGate(workflows::holdForReview);
    }
}
