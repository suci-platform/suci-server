// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.graph.spi.GraphCapabilities;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphStore;
import com.ash.suci.tools.settings.SettingSpec;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The provider's options: checked once, named in every refusal, never quoted; and the store's capabilities. */
class SparqlSettingsTest {

    static Map<String, String> base() {
        Map<String, String> o = new HashMap<>();
        o.put("query-endpoint", "https://store.example:3030/ds/query");
        o.put("update-endpoint", "https://store.example:3030/ds/update");
        o.put("log-retention-days", "7");
        return o;
    }

    static String refused(Map<String, String> o) {
        var e = assertThrows(GraphException.class, () -> SparqlSettings.of(o));
        assertEquals(GraphException.Kind.INVALID, e.kind());
        assertTrue(e.getMessage().endsWith(".") && !e.getMessage().contains("\n"), e.getMessage());
        return e.getMessage();
    }

    @Test
    void theDefaultsAreTheContractsAndSecretsAreMarked() {
        SparqlSettings s = SparqlSettings.of(base());
        assertEquals(2_000, s.maxScopeGraphs(), "contract §4: starts at 2,000");
        assertEquals(1 << 20, s.maxRequestBytes());
        assertEquals("fuseki", s.timeoutHint());
        assertTrue(SparqlSettings.SPECS.stream().filter(SettingSpec::secret).map(SettingSpec::name).toList()
                .containsAll(java.util.List.of("password", "bearer-token", "truststore-password")));
    }

    @Test
    void unknownAndMissingOptionsAreRefusedByName() {
        Map<String, String> o = base();
        o.put("endpoint", "x");
        assertTrue(refused(o).contains("'endpoint'"));
        Map<String, String> q = base();
        q.remove("update-endpoint");
        assertTrue(refused(q).contains("update-endpoint"));
        Map<String, String> r = base();
        r.remove("log-retention-days");
        assertTrue(refused(r).contains("log-retention-days"), "owner decision 6: the store's log retention is stated");
    }

    @Test
    void logRetentionAboveTheCapIsRefused() {
        Map<String, String> o = base();
        o.put("log-retention-days", String.valueOf(SparqlSettings.MAX_LOG_RETENTION_DAYS + 1));
        assertTrue(refused(o).contains("log-retention-days"));
    }

    @Test
    void credentialsAreNeverSentInClearTextExceptToThisMachineAndNeverQuoted() {
        Map<String, String> o = base();
        o.put("query-endpoint", "http://store.example:3030/ds/query");
        o.put("username", "suci");
        o.put("password", "s3cret-value");
        String m = refused(o);
        assertFalse(m.contains("s3cret"), m);
        o.put("query-endpoint", "http://127.0.0.1:3030/ds/query");
        o.put("update-endpoint", "http://localhost:3030/ds/update");
        assertFalse(SparqlSettings.of(o).toString().contains("s3cret"));
        o.put("bearer-token", "tok");
        assertTrue(refused(o).contains("not both"));
        Map<String, String> half = base();
        half.put("username", "suci");
        refused(half);
        Map<String, String> inUrl = base();
        inUrl.put("query-endpoint", "https://suci:pw@store.example/ds/query");
        assertFalse(refused(inUrl).contains("pw"));
    }

    @Test
    void numbersAreCheckedAgainstTheirRange() {
        Map<String, String> o = base();
        o.put("max-scope-graphs", "0");
        assertTrue(refused(o).contains("max-scope-graphs"));
        o.put("max-scope-graphs", "lots");
        refused(o);
        Map<String, String> h = base();
        h.put("timeout-hint", "maybe");
        refused(h);
    }

    @Test
    void theStoreIsExternalWithoutHistoryAndAnswersPathsOverItsScope() {
        Map<String, String> o = base();
        o.put("query-endpoint", "http://127.0.0.1:1/ds/query");          // nothing listens on port 1
        try (GraphStore s = new SparqlProvider().open(o, null)) {
            GraphCapabilities c = s.capabilities();
            assertFalse(c.sameTransactionAsCatalog());
            assertFalse(c.history(), "the server refuses as-of reads of Domain KG graphs on it");
            assertTrue(c.propertyPaths());
            assertFalse(c.rdfStar());
            assertEquals(2_000, c.maxScopeGraphs());
            assertEquals("sparql", s.provider());
            assertFalse(s.healthy(), "nothing listens there");
        }
    }
}
