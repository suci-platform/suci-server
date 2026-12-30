// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.workflow;

import java.util.UUID;

/** One run for one held Edition, on the definition version it started with; {@code step} is the step waiting. */
public record WorkflowRun(UUID id, UUID cardId, UUID definitionId, String author, int step, WorkflowState state) {
}
