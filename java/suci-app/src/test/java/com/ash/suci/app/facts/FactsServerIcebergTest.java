// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.facts;

import com.ash.suci.app.LakeParity;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** {@link FactsServerTest}'s lake tests ({@link LakeParity}) on an Iceberg lake: the same methods, the same assertions. */
@ExtendWith(LakeParity.OnlyMarked.class)
class FactsServerIcebergTest extends FactsServerTest {

    @DynamicPropertySource
    static void iceberg(DynamicPropertyRegistry registry) {
        registry.add("suci.lake.format", () -> "iceberg");
    }
}
