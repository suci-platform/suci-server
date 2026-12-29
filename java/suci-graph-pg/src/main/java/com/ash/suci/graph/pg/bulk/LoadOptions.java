// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.bulk;

/**
 * How one load runs. {@code rebuild}: the store's quads are empty, so their indexes are dropped for the COPY and built again, one
 * partition per connection; otherwise the quads go through an UNLOGGED staging table into the live indexes.
 *
 * @param workers          parser/hasher threads, each with its own pair of connections (default 8: the server's connection limit is shared)
 * @param indexWorkers     connections building indexes in a rebuild
 * @param maintenanceWorkMem  per index-building connection (PostgreSQL size text, e.g. 1GB)
 * @param workMem          for the sorts that de-duplicate terms
 * @param defaultGraph     the graph for statements that name none
 * @param tier             DOMAIN, the one tier the load creates: an Edition graph belongs to a card, so it is never bulk loaded, and a SHELF
 *                         graph placed at a node would be a grant by placement (Sprint 13), so none is
 * @param ltreePath        the Directory node whose ACLs govern the new graphs, or null (then no scoped reader sees them)
 */
public record LoadOptions(boolean rebuild, int workers, int indexWorkers, String maintenanceWorkMem, String workMem, String defaultGraph,
        String tier, String ltreePath) {

    public LoadOptions {
        if (workers < 1 || indexWorkers < 1) {
            throw new IllegalArgumentException("workers must be at least 1");
        }
        if (!tier.equals("DOMAIN")) {
            throw new IllegalArgumentException("the bulk loader writes DOMAIN graphs only, not " + tier);
        }
        if (!maintenanceWorkMem.matches("\\d+(kB|MB|GB)") || !workMem.matches("\\d+(kB|MB|GB)")) {
            throw new IllegalArgumentException("memory sizes look like 512MB or 1GB");
        }
    }

    public static LoadOptions defaults() {
        return new LoadOptions(false, 8, 12, "512MB", "512MB", "urn:kg:default", "DOMAIN", null);
    }

    public LoadOptions rebuild(boolean v) {
        return new LoadOptions(v, workers, indexWorkers, maintenanceWorkMem, workMem, defaultGraph, tier, ltreePath);
    }

    public LoadOptions workers(int v) {
        return new LoadOptions(rebuild, v, indexWorkers, maintenanceWorkMem, workMem, defaultGraph, tier, ltreePath);
    }

    public LoadOptions indexWorkers(int v) {
        return new LoadOptions(rebuild, workers, v, maintenanceWorkMem, workMem, defaultGraph, tier, ltreePath);
    }

    public LoadOptions defaultGraph(String v) {
        return new LoadOptions(rebuild, workers, indexWorkers, maintenanceWorkMem, workMem, v, tier, ltreePath);
    }

    public LoadOptions ltreePath(String v) {
        return new LoadOptions(rebuild, workers, indexWorkers, maintenanceWorkMem, workMem, defaultGraph, tier, v);
    }
}
