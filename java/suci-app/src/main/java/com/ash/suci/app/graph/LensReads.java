// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.graph.lens.LensPlans;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.pg.query.ScopeSql;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.LensRouter;
import com.ash.suci.graph.spi.QueryLimits;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;

/**
 * The Graph Lens's part in an explorer answer (Sprint 10, §4), and its leak boundary: the confirm step.
 *
 * <p>The explorer's edge reads go to the Lens and everything else (labels, types) to SQL. When the answer is complete, one SQL statement
 * checks, at that statement's {@code now()}, every graph any Lens read used against the reader's scope and the publication rule, and reads
 * the heads of {@code graph_outbox} and {@code publication_log} and the {@code graph-bulk} epoch. The answer stands only if every graph
 * passes, neither head is past what the Lens had applied, the epoch is the one its snapshot was built at, and no time boundary of the
 * visible Editions has passed. Otherwise, or when the Lens declines any read, the whole answer is computed again in SQL. So a stale or
 * wrong Lens costs time, never an answer the reader may not have.
 */
final class LensReads implements Explorer.Source {

    /** The Lens declined a read: the answer goes to SQL. */
    private static final class Declined extends RuntimeException {
        Declined() {
            super(null, null, false, false);
        }
    }

    /** Tests only: the planted leak of the differential test's control. With it on, the confirm step passes everything. */
    static volatile boolean controlSkipConfirm;

    /** Answers the Lens gave and SQL confirmed; answers that went to SQL (declined, or not confirmed). */
    static final AtomicLong ANSWERED = new AtomicLong(), DECLINED = new AtomicLong(), NOT_CONFIRMED = new AtomicLong();

    static final String CONFIRM_HEADS = "(SELECT COALESCE(max(position), 0) FROM graph_outbox), (SELECT COALESCE(max(position), 0) FROM publication_log), "
            + "(SELECT epoch FROM cache_epochs WHERE cache_name = 'graph-bulk'), now()";

    private final LensRouter lens;
    private final Explorer.Source sql;
    private final GraphScope scope;
    private final int timeoutMs;
    private final List<LensRouter.Answer> answers = new ArrayList<>();

    private LensReads(LensRouter lens, Explorer.Source sql, GraphScope scope, int timeoutMs) {
        this.lens = lens;
        this.sql = sql;
        this.scope = scope;
        this.timeoutMs = timeoutMs;
    }

    @Override
    public Explorer.Rows select(QueryPlan plan, int max) {
        if (LensPlans.match(plan).isEmpty()) {
            return sql.select(plan, max);
        }
        LensRouter.Answer a = lens.route(plan, scope, new QueryLimits(max, Duration.ofMillis(timeoutMs)), 0).orElseThrow(Declined::new);
        answers.add(a);
        return new Explorer.Rows(a.rows(), a.truncated());
    }

    /**
     * The neighbourhood with its edges read from the Lens, or empty when the Lens declined or the confirm step refused: the caller then
     * computes it in SQL. {@code explorer} makes the explorer over a source.
     */
    static <T> Optional<T> run(LensRouter lens, Explorer.Source sql, DataSource ds, GraphScope scope, int timeoutMs,
            java.util.function.Function<Explorer.Source, T> explorer) {
        if (!(scope.rule() instanceof GraphScope.Rule.Subtrees rule)) {
            DECLINED.incrementAndGet();
            return Optional.empty();
        }
        LensReads reads = new LensReads(lens, sql, scope, timeoutMs);
        T answer;
        try {
            answer = explorer.apply(reads);
        } catch (Declined d) {
            DECLINED.incrementAndGet();
            return Optional.empty();
        }
        if (!confirm(ds, rule, reads.answers)) {
            NOT_CONFIRMED.incrementAndGet();
            return Optional.empty();
        }
        ANSWERED.incrementAndGet();
        return Optional.of(answer);
    }

    /** The confirm step: one statement, at its own {@code now()}. */
    static boolean confirm(DataSource ds, GraphScope.Rule.Subtrees rule, List<LensRouter.Answer> answers) {
        if (controlSkipConfirm) {
            return true;
        }
        TreeSet<String> graphs = new TreeSet<>();
        long outbox = Long.MAX_VALUE, publication = Long.MAX_VALUE;
        Instant until = null;
        Long epoch = null;
        for (LensRouter.Answer a : answers) {
            a.graphsUsed().forEach(g -> graphs.add(g.value()));
            outbox = Math.min(outbox, a.outboxApplied());
            publication = Math.min(publication, a.publicationApplied());
            if (a.visibleUntil() != null && (until == null || a.visibleUntil().isBefore(until))) {
                until = a.visibleUntil();
            }
            if (epoch != null && epoch != a.bulkEpoch()) {
                return false;                                    // the reads came from two builds
            }
            epoch = a.bulkEpoch();
        }
        if (epoch == null) {
            return true;                                         // no Lens read: every row came from SQL
        }
        String sql = "SELECT (SELECT count(*) FROM rdf_graphs g WHERE g.iri = ANY(?) AND " + ScopeSql.admitsNow(rule) + "), " + CONFIRM_HEADS;
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setArray(1, c.createArrayOf("text", graphs.toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                Instant now = rs.getObject(5, OffsetDateTime.class).toInstant();
                return rs.getLong(1) == graphs.size() && rs.getLong(2) <= outbox && rs.getLong(3) <= publication && rs.getLong(4) == epoch
                        && (until == null || now.isBefore(until));
            }
        } catch (SQLException e) {
            // a confirm that cannot run confirms nothing
            System.getLogger(LensReads.class.getName()).log(System.Logger.Level.WARNING, "The Graph Lens's confirm step failed: " + e.getMessage());
            return false;
        }
    }

    /** For tests: the counters at once. */
    static long[] counts() {
        return new long[] {ANSWERED.get(), DECLINED.get(), NOT_CONFIRMED.get()};
    }
}
