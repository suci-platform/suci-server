// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.leakage.LeakageV9Recorder;
import com.ash.suci.app.leakage.V9;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Leakage v9, the {@code routes} family: {@link SearchRoutesLeakageTest} unchanged at 384 (S15 §7, "SearchRoutesLeakageTest and PlanGuard's
 * plan-shape test"), each of its tests a v9 probe: the two copied worlds' answers and times on every route a carved reader reaches, a carved
 * reader never on an index route, the unfiltered route on the model's own HNSW index, and every statement by index under the plan guard. Its
 * planted leak is the family's control here. The same at 1024 is {@link LeakageV9PlanShapeTest}.
 */
@ExtendWith(LeakageV9Recorder.class)
@V9(family = "routes")
class LeakageV9SearchRoutesTest extends SearchRoutesLeakageTest {

    @Test
    @Override
    @V9(control = true)
    void theProbeSeesAPlantedLeak() throws Exception {
        super.theProbeSeesAPlantedLeak();
    }
}
