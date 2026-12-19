// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
/**
 * The Graph Lens (Sprint 10, §4; built by the s10-lens lane, off by default): a read-only, in-memory copy of the object edges, fed by
 * {@code OutboxCursor} over {@code graph_outbox} and rebuilt when the {@code graph-bulk} epoch moves. It answers through
 * {@link com.ash.suci.graph.spi.LensRouter}; SQL confirms every answer, so a stale Lens costs time, never correctness.
 */
package com.ash.suci.graph.lens;
