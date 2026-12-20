// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.QueryPlan;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Sends a graph query to the in-memory Graph Lens or leaves it to SQL (Sprint 10, §4). The decision is taken from the request's shape and
 * the Lens's own state only, never from the data: the Lens answers only a request that is "now" (no valid or known time), while it is ready,
 * less than its lag bound behind, past the caller's read-your-writes position, and only an anchored path on one constant or a neighbourhood
 * of two or three hops. Everything else (as-of reads, SPARQL text, MCP) goes to SQL; so does anything when the Lens is off, which is the
 * default.
 *
 * <p>An {@link Answer} is not final. The caller confirms it in one SQL statement at that statement's {@code now()}: every graph the Lens used
 * must be in the reader's scope and published, the heads of {@code graph_outbox} and {@code publication_log} must not be past the
 * positions the Lens had applied, the {@code graph-bulk} epoch must be the one its snapshot was built at, and the statement's {@code now()}
 * must be before the answer's {@code visibleUntil}. If any check fails, the query runs in SQL instead. The answer is byte-equal to SQL's, order and the
 * truncated flag included.
 */
public interface LensRouter {

    /**
     * What the Lens answered.
     *
     * @param rows               the solutions, in SQL's order
     * @param truncated          as SQL would mark it
     * @param graphsUsed         every graph a row was read from (the confirm step checks each)
     * @param outboxApplied      the {@code graph_outbox} position the Lens had applied
     * @param publicationApplied the {@code publication_log} position the Lens had applied
     * @param visibleUntil       the first instant (database clock) at which the visible Editions the Lens used may change without a log
     *                           row (a window or effective date); null when none is known
     * @param bulkEpoch          the {@code graph-bulk} epoch the Lens's snapshot was built at
     */
    record Answer(List<Map<String, Term>> rows, boolean truncated, Set<Term.Iri> graphsUsed, long outboxApplied, long publicationApplied,
            java.time.Instant visibleUntil, long bulkEpoch) {
        public Answer {
            rows = List.copyOf(rows);
            graphsUsed = Set.copyOf(graphsUsed);
        }
    }

    /**
     * The Lens's answer to {@code plan} in {@code scope}, or empty when the request goes to SQL.
     *
     * @param readYourWrites the outbox position the caller has written up to (0 for none): the Lens answers only once it has applied it
     */
    Optional<Answer> route(QueryPlan plan, GraphScope scope, QueryLimits limits, long readYourWrites);

    /** No Lens: everything goes to SQL. */
    LensRouter SQL_ONLY = (plan, scope, limits, ryw) -> Optional.empty();
}
