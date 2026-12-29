// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Sprint 0: the server sees every module, and Sūci Lake (built on Sūci Tools) resolves from its release. */
class WiringTest {

    @Test
    void everyModuleIsWired() {
        List<String> modules = List.of(
                com.ash.suci.core.CoreModule.ARTIFACT,
                com.ash.suci.graph.GraphModule.ARTIFACT,
                com.ash.suci.persistence.PersistenceModule.ARTIFACT,
                com.ash.suci.ontology.OntologyModule.ARTIFACT,
                com.ash.suci.dock.DockModule.ARTIFACT,
                com.ash.suci.query.QueryModule.ARTIFACT,
                com.ash.suci.trust.TrustModule.ARTIFACT,
                com.ash.suci.records.RecordsModule.ARTIFACT,
                com.ash.suci.shelves.ShelvesModule.ARTIFACT,
                com.ash.suci.llm.bundled.BundledModule.ARTIFACT,
                com.ash.suci.mcp.McpModule.ARTIFACT,
                com.ash.suci.eval.EvalModule.ARTIFACT,
                AppModule.ARTIFACT);
        assertEquals(13, modules.stream().distinct().count());
    }

    @Test
    void suciLakeIsOnTheClassPath() {
        assertDoesNotThrow(() -> Class.forName("com.ash.suci.lake.spi.Expr"));
    }
}
