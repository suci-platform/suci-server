// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.kit.KitStore;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.query.PgGraphReader;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphScope;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The PostgreSQL provider as the conformance kit's store: a fresh database, each kit graph a Domain KG's graph under {@code ou=Data,o=Bank}
 * ({@code g4} under {@code ou=Other,o=Bank}), read with the provider's own reader through a subtree scope of the whole Library.
 */
final class PgKitStores {

    private PgKitStores() {
    }

    static KitStore open(Map<Term.Iri, List<Quad>> graphs) throws Exception {
        GraphTestDatabase db = GraphTestDatabase.create();
        try {
            PgTransactionalWriter w = new PgTransactionalWriter(db.ds);
            try (Connection c = db.ds.getConnection()) {
                c.setAutoCommit(false);
                for (Map.Entry<Term.Iri, List<Quad>> e : graphs.entrySet()) {
                    String node = e.getKey().value().endsWith("g4") ? "ou=Other,o=Bank" : "ou=Data,o=Bank";
                    GraphTestDatabase.domainKg(c, e.getKey().value().substring("urn:kg:".length()), CallNumber.parse(node));
                    PgTransactionalWriter.place(c, e.getKey(), GraphTier.DOMAIN, CallNumber.parse(node));
                    w.apply(c, List.of(new GraphChange.CreateGraph("load-" + e.getKey().value(), e.getKey(), GraphTier.DOMAIN, e.getValue())));
                }
                c.commit();
            }
            Instant later = Instant.now().plus(Duration.ofDays(1));
            GraphScope scope = new GraphScope(new GraphScope.Rule.Subtrees(List.of(CallNumber.parse("o=Bank")), List.of(), later, later), later, "tester", null);
            return new KitStore(new PgGraphReader(db.ds), scope, db);
        } catch (Exception | Error e) {
            db.close();
            throw e;
        }
    }
}
