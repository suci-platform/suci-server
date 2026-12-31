// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.workflow;

import com.ash.suci.core.CallNumber;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Workflows. Binding is maker-checker (workflow.bind, workflow.manage at the node). Each step makes review.step tasks; the last approval
 * releases the Edition (RELEASED), so diff, ripple and the feed follow as for any publication. A rejection takes one sealed sentence and
 * leaves the Edition held. The SHACL gate runs first: an Edition it held enters review only when a curator resolves it.
 */
public interface Workflows {

    UUID define(String code, List<WorkflowStep> steps, String actor);

    /** The id of the proposed workflow.bind change. */
    UUID proposeBinding(CallNumber node, UUID definition, String reason, String actor);

    /** The definition bound at or above a node now, or empty. */
    Optional<WorkflowDefinition> boundAt(CallNumber node);

    void approve(UUID run, String actor);

    void reject(UUID run, String sentence, String actor);

    Optional<WorkflowRun> run(UUID run, String actor);

    List<WorkflowDefinition> definitions(String actor);
}
