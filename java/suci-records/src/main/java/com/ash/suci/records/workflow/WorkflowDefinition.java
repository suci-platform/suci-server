// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.workflow;

import java.util.List;
import java.util.UUID;

/** A definition at one version: at most five steps, no script, no conditions; hashed and append-only. */
public record WorkflowDefinition(UUID id, String code, int version, List<WorkflowStep> steps, String sha256) {

    /** The built-in definition's code: review, then approve; the author is neither. */
    public static final String BUILT_IN = "review-approve";

    public WorkflowDefinition {
        steps = List.copyOf(steps);
        if (steps.isEmpty() || steps.size() > 5) {
            throw new IllegalArgumentException("A workflow has one to five steps.");
        }
    }
}
