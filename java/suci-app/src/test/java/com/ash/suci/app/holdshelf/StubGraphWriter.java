// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.holdshelf;

import com.ash.suci.dock.graph.NQuads;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphPosition;
import com.ash.suci.graph.spi.GraphProviders;
import com.ash.suci.graph.spi.TransactionalGraphWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPOutputStream;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.stereotype.Component;

/**
 * For the tests only, while no graph provider of the configured name is on the class path (the PostgreSQL provider is built in another
 * lane): a transactional writer that records each change in {@code graph_outbox} on the caller's connection, as the real one does, and
 * keeps the graphs in memory. Once the real provider is on the class path this stub steps aside and the tests run against it.
 */
@Component
@Conditional(StubGraphWriter.NoProvider.class)
public class StubGraphWriter implements TransactionalGraphWriter {

    /** The graphs written, by IRI (a dropped graph is removed). */
    public static final Map<String, List<Quad>> GRAPHS = new ConcurrentHashMap<>();

    static final class NoProvider implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return !GraphProviders.all(null).containsKey(context.getEnvironment().getProperty("suci.graph.provider", "postgres"));
        }
    }

    @Override
    public GraphPosition apply(Connection c, List<GraphChange> changes) {
        long at = 0;
        try {
            for (GraphChange ch : changes) {
                String kind, iri;
                byte[] body;
                switch (ch) {
                    case GraphChange.CreateGraph g -> {
                        kind = "CREATE_GRAPH";
                        iri = g.graph().value();
                        body = gzip(String.join("\n", g.quads().stream().map(NQuads::line).toList()));
                    }
                    case GraphChange.DropGraph d -> {
                        kind = "DROP_GRAPH";
                        iri = d.graph().value();
                        body = gzip("");
                    }
                    default -> throw new IllegalArgumentException("the stub writes Edition graphs only");
                }
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO graph_outbox (change_id, kind, graph_iri, body) VALUES (?, ?, ?, ?) "
                        + "ON CONFLICT (change_id) DO NOTHING RETURNING position")) {
                    ps.setString(1, ch.changeId());
                    ps.setString(2, kind);
                    ps.setString(3, iri);
                    ps.setBytes(4, body);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            at = Math.max(at, rs.getLong(1));
                            if (ch instanceof GraphChange.CreateGraph g) {
                                GRAPHS.put(iri, g.quads());
                            } else {
                                GRAPHS.remove(iri);
                            }
                        }
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
        return new GraphPosition(at);
    }

    @Override
    public GraphPosition apply(List<GraphChange> changes, GraphPosition upTo, long fencingToken) {
        throw new UnsupportedOperationException("the stub writes inside the caller's transaction only");
    }

    private static byte[] gzip(String s) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream z = new GZIPOutputStream(out)) {
            z.write(s.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }
}
