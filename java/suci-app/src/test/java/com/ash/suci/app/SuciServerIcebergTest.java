// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app;

import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** {@link SuciServerTest}'s lake tests ({@link LakeParity}) on an Iceberg lake: the same methods, the same assertions. */
@ExtendWith(LakeParity.OnlyMarked.class)
class SuciServerIcebergTest extends SuciServerTest {

    @DynamicPropertySource
    static void iceberg(DynamicPropertyRegistry registry) {
        registry.add("suci.lake.format", () -> "iceberg");
    }

    @Override
    String lakeFormat() {
        return "iceberg";
    }
}
