// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.shelves;

import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.shelves.PgShelves;
import com.ash.suci.shelves.PgTypeExpander;
import com.ash.suci.shelves.ShelfBackfill;
import com.ash.suci.shelves.ShelfExpiry;
import com.ash.suci.shelves.ShelfMatcher;
import com.ash.suci.shelves.TypeExpander;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires Shelves (S13): the store every Shelf door goes through, and its background work (the matcher, the backfill and the Study Table expiry,
 * driven by {@link ShelvesWorkers}).
 */
@Configuration
public class ShelvesConfiguration {

    /** The matcher's lease: renewed every tick, so a node that dies hands it over within this. */
    static final Duration MATCHER_LEASE = Duration.ofSeconds(30);

    @Bean
    TypeExpander shelfTypeExpander(DataSource ds) {
        return new PgTypeExpander(ds);
    }

    @Bean
    PgShelves pgShelves(DataSource ds, SuciConfig config, TypeExpander shelfTypeExpander) {
        return new PgShelves(ds, config.node().id(), shelfTypeExpander);
    }

    @Bean
    ShelfMatcher shelfMatcher(DataSource ds, Cluster cluster, TypeExpander shelfTypeExpander, SuciConfig config) {
        return new ShelfMatcher(ds, cluster, shelfTypeExpander, config.node().id(), MATCHER_LEASE);
    }

    @Bean
    ShelfBackfill shelfBackfill(DataSource ds, TypeExpander shelfTypeExpander, SuciConfig config) {
        return new ShelfBackfill(ds, shelfTypeExpander, config.node().id());
    }

    @Bean
    ShelfExpiry shelfExpiry(DataSource ds, PgShelves pgShelves, SuciConfig config) {
        return new ShelfExpiry(ds, pgShelves, config.node().id());
    }

    @Bean
    ChangeHandler shelfRehomeChange(PgShelves pgShelves, ShelfViewers viewers) {
        return new ShelfMoveChange(pgShelves, viewers, false);
    }

    @Bean
    ChangeHandler shelfPublishChange(PgShelves pgShelves, ShelfViewers viewers) {
        return new ShelfMoveChange(pgShelves, viewers, true);
    }
}
