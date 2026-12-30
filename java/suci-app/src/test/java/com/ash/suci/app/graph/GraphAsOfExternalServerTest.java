// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphCapabilities;
import com.ash.suci.graph.spi.GraphPosition;
import com.ash.suci.graph.spi.GraphReader;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.GraphStore;
import com.ash.suci.graph.spi.GraphWriter;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.graph.spi.Solutions;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * An external graph store with no history of its own (Sprint 12, the SPARQL plugin's capabilities): an as-of read of Domain KG graphs is
 * refused in one sentence and audited, while an as-of read of Edition graphs, and any read as of now, is answered. The refusal is the same
 * for every reader, one whose scope admits nothing included, so it says nothing about hidden graphs.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class GraphAsOfExternalServerTest {

    static final GraphFixture F = new GraphFixture("test-token-secret-0123456789abcdef-graphx");
    static final String BANK = "o=Bank", RISK = "ou=Risk,o=Bank";
    static final String ALL = "SELECT ?g ?s ?p ?o WHERE { GRAPH ?g { ?s ?p ?o } }";
    static final String SENTENCE = "This graph store cannot read Domain KG graphs as they were known earlier; ask with graphs=editions, or without knownAt.";

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_graphx_", "graphx-1", ds -> {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse(BANK), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse(RISK), NodeType.WING, "Risk");
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(3_600);
            ac.addPrincipal("priya", PrincipalKind.USER, "priya");
            ac.assignRole("priya", "reader", CallNumber.parse(RISK), before, "setup");
            ac.addPrincipal("nobody", PrincipalKind.USER, "nobody");
        });
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    /** The node's store is an external one without history, opened in place of the configured provider. */
    @TestConfiguration
    static class ExternalStore {
        @Bean(destroyMethod = "close")
        @Primary
        GraphStores externalGraphStores(DataSource ds) {
            return new GraphStores(() -> null, new SuciConfig.Graph("external-test", null, Map.of()), ds, NoHistoryStore::new);
        }
    }

    @Test
    void anAsOfReadOfDomainGraphsIsRefusedInOneSentenceAndAudited() throws Exception {
        String earlier = Instant.now().minusSeconds(600).toString();
        for (String graphs : new String[] {null, "domain", "all"}) {
            var body = F.body(ALL).put("knownAt", earlier);
            if (graphs != null) {
                body.put("graphs", graphs);
            }
            JsonNode r = F.read(F.query(mvc, "priya", body).andExpect(status().isBadRequest()));
            assertEquals(SENTENCE, r.path("detail").asText(), r.toString());
        }
        List<String> refused = F.sql("SELECT outcome FROM suci.audit_log WHERE action = 'graph.query' AND principal_id = 'priya' "
                + "AND outcome IN ('DENIED', 'FAILED') AND detail->>'knownAt' = '" + earlier + "'");
        assertEquals(3, refused.size(), "each refusal is audited: " + refused);
    }

    @Test
    void editionGraphsAsOfAndEverythingAsOfNowAreAnswered() throws Exception {
        String earlier = Instant.now().minusSeconds(600).toString();
        F.query(mvc, "priya", F.body(ALL).put("knownAt", earlier).put("graphs", "editions")).andExpect(status().isOk());
        F.query(mvc, "priya", F.body(ALL)).andExpect(status().isOk());
        F.query(mvc, "priya", F.body(ALL).put("validAt", earlier)).andExpect(status().isOk());
    }

    @Test
    void aReaderWhoMaySeeNothingIsRefusedInTheSameSentence() throws Exception {
        String earlier = Instant.now().minusSeconds(600).toString();
        JsonNode r = F.read(F.query(mvc, "nobody", F.body(ALL).put("knownAt", earlier)).andExpect(status().isBadRequest()));
        assertEquals(SENTENCE, r.path("detail").asText(), r.toString());
        JsonNode now = F.read(F.query(mvc, "nobody", F.body(ALL)).andExpect(status().isOk()));
        assertEquals(0, now.path("results").path("bindings").size(), "as of now: no rows");
        JsonNode editions = F.read(F.query(mvc, "nobody", F.body(ALL).put("knownAt", earlier).put("graphs", "editions")).andExpect(status().isOk()));
        assertEquals(0, editions.path("results").path("bindings").size(), "Edition graphs as of then: no rows");
    }

    /** No data, no history, outside the catalogue's transaction: what GraphQueries does around it is the subject here. */
    static final class NoHistoryStore implements GraphStore {
        private final GraphReader reader = new GraphReader() {
            @Override
            public Solutions select(QueryPlan plan, GraphScope scope, QueryLimits limits) {
                return new Solutions() {
                    @Override
                    public List<String> vars() {
                        return List.of();
                    }

                    @Override
                    public boolean truncated() {
                        return false;
                    }

                    @Override
                    public void close() {
                    }

                    @Override
                    public boolean hasNext() {
                        return false;
                    }

                    @Override
                    public Map<String, Term> next() {
                        throw new java.util.NoSuchElementException();
                    }
                };
            }

            @Override
            public boolean ask(QueryPlan plan, GraphScope scope, QueryLimits limits) {
                return false;
            }

            @Override
            public Stream<Quad> graph(Term.Iri graph, GraphScope scope) {
                return Stream.empty();
            }
        };

        @Override
        public String provider() {
            return "external-test";
        }

        @Override
        public GraphCapabilities capabilities() {
            return new GraphCapabilities(false, false, true, -1, false, 2_000, Set.of());
        }

        @Override
        public GraphReader reader() {
            return reader;
        }

        @Override
        public GraphWriter writer() {
            return (changes, upTo, token) -> upTo;
        }

        @Override
        public GraphPosition position() {
            return GraphPosition.ZERO;
        }

        @Override
        public void clear(String confirm) {
        }

        @Override
        public boolean healthy() {
            return true;
        }

        @Override
        public void close() {
        }
    }
}
