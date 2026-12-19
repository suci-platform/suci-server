// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ml.client;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.ash.suci.ml.v1.EntitiesRequest;
import com.ash.suci.ml.v1.ExtractGrpc;
import com.ash.suci.ml.v1.Passage;
import org.junit.jupiter.api.Test;

/** The stubs are generated from suci-ml's contract, and a request survives the wire unchanged (field numbers are the contract). */
class MlContractTest {

    @Test
    void theExtractServiceAndARequestRoundTrip() throws Exception {
        assertEquals("suci.ml.v1.Extract", ExtractGrpc.SERVICE_NAME);
        assertEquals("suci.ml.v1.Extract/Entities", ExtractGrpc.getEntitiesMethod().getFullMethodName());
        EntitiesRequest r = EntitiesRequest.newBuilder().addLabels("organization").addPassages(Passage.newBuilder().setId("p1").setText("Ålesund 🚢 Bank"))
                .setModelSha256("0".repeat(64)).build();
        assertEquals(r, EntitiesRequest.parseFrom(r.toByteArray()));
    }
}
