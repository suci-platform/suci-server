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

    /** The confirm step as a function: production always uses {@link #CONFIRM}; tests hand in a broken one for the planted-leak control. */
    @FunctionalInterface
    interface Confirm {
        boolean confirm(DataSource ds, GraphScope.Rule.Subtrees rule, List<LensRouter.Answer> answers);
    }

    /**
     * Which parts of the confirm step run. Production runs all of them ({@link #ALL}); only the differential test's controls build another,
     * to show that each part, alone, is needed.
     */
    record Checks(boolean graphs, boolean heads, boolean until) {
        static final Checks ALL = new Checks(true, true, true);
    }

    /** The longest the confirm statement may run; past it nothing is confirmed, and SQL answers. */
    static final int CONFIRM_SECONDS = 2;

    static final Confirm CONFIRM = (ds, rule, answers) -> confirm(ds, rule, answers, Checks.ALL);

    /** Answers the Lens gave and SQL confirmed; answers that went to SQL (declined, not confirmed, or the Lens failed). */
    static final AtomicLong ANSWERED = new AtomicLong(), DECLINED = new AtomicLong(), NOT_CONFIRMED = new AtomicLong(), FAILED = new AtomicLong();

    static final String CONFIRM_HEADS = "(SELECT COALESCE(max(position), 0) FROM graph_outbox), (SELECT COALESCE(max(position), 0) FROM publication_log), "
            + "(SELECT epoch FROM cache_epochs WHERE cache_name = 'graph-bulk'), now()";

    private final LensRouter lens;
    private final Explorer.Source sql;
    private final GraphScope scope;
    private final Instant deadline;
    private final List<LensRouter.Answer> answers = new ArrayList<>();

    private LensReads(LensRouter lens, Explorer.Source sql, GraphScope scope, Instant deadline) {
        this.lens = lens;
        this.sql = sql;
        this.scope = scope;
        this.deadline = deadline;
    }

    @Override
    public Explorer.Rows select(QueryPlan plan, int max) {
        if (LensPlans.match(plan).isEmpty()) {
            return sql.select(plan, max);
        }
        Duration left = Duration.between(Instant.now(), deadline);
        if (left.isNegative() || left.isZero()) {
            throw new Declined();
        }
        LensRouter.Answer a = lens.route(plan, scope, new QueryLimits(max, left), 0).orElseThrow(Declined::new);
        answers.add(a);
        return new Explorer.Rows(a.rows(), a.truncated());
    }

    /**
     * The neighbourhood with its edges read from the Lens, or empty when the Lens declined, failed or the confirm step refused: the caller
     * then computes it in SQL, within what is left before {@code deadline}. {@code explorer} makes the explorer over a source.
     */
    static <T> Optional<T> run(LensRouter lens, Explorer.Source sql, DataSource ds, GraphScope scope, Instant deadline,
            java.util.function.Function<Explorer.Source, T> explorer) {
        return run(lens, sql, ds, scope, deadline, explorer, CONFIRM);
    }

    /** As above with the confirm step given: package-private, for the differential test's controls only. */
    static <T> Optional<T> run(LensRouter lens, Explorer.Source sql, DataSource ds, GraphScope scope, Instant deadline,
            java.util.function.Function<Explorer.Source, T> explorer, Confirm confirm) {
        if (!(scope.rule() instanceof GraphScope.Rule.Subtrees rule) || rule.shelf() != null) {   // a Shelf scope reads through SQL (S13)
            DECLINED.incrementAndGet();
            return Optional.empty();
        }
        LensReads reads = new LensReads(lens, sql, scope, deadline);
        T answer;
        try {
            answer = explorer.apply(reads);
        } catch (Declined d) {
            DECLINED.incrementAndGet();
            return Optional.empty();
        } catch (RuntimeException e) {
            // a Lens that fails is a Lens that declined: SQL answers (an SQL read failing here fails the same way there, and is reported)
            System.getLogger(LensReads.class.getName()).log(System.Logger.Level.WARNING, "The Graph Lens failed a read; SQL answers: " + e);
            FAILED.incrementAndGet();
            return Optional.empty();
        }
        if (!confirm.confirm(ds, rule, reads.answers)) {
            NOT_CONFIRMED.incrementAndGet();
            return Optional.empty();
        }
        ANSWERED.incrementAndGet();
        return Optional.of(answer);
    }

    /** The confirm step: one statement, at its own {@code now()}. */
    static boolean confirm(DataSource ds, GraphScope.Rule.Subtrees rule, List<LensRouter.Answer> answers, Checks checks) {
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
            ps.setQueryTimeout(CONFIRM_SECONDS);
            ps.setArray(1, c.createArrayOf("text", graphs.toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                Instant now = rs.getObject(5, OffsetDateTime.class).toInstant();
                // the head check also covers read-your-writes: a caller's own write is behind the graph_outbox head the Lens had applied
                return (!checks.graphs() || rs.getLong(1) == graphs.size()) && (!checks.heads() || rs.getLong(2) <= outbox && rs.getLong(3) <= publication)
                        && rs.getLong(4) == epoch && (!checks.until() || until == null || now.isBefore(until));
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
