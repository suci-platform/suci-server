// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.workflow;

/** One step: a permission at the node and how many people (1 to 5) must approve. */
public record WorkflowStep(String permission, int people) {
    public WorkflowStep {
        if (permission == null || !permission.matches("[a-z]+(\\.[a-z]+)+") || people < 1 || people > 5) {
            throw new IllegalArgumentException("A step names a permission and one to five people.");
        }
    }
}
