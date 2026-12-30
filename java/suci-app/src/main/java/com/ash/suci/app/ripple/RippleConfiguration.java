// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.ripple;

import com.ash.suci.app.editions.EditionSettings;
import com.ash.suci.app.editions.LocalMasterKeys;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.ripple.AnswerNotices;
import com.ash.suci.ripple.PgBoundary;
import com.ash.suci.ripple.PgDependents;
import com.ash.suci.ripple.PgVolumeOwners;
import com.ash.suci.ripple.RippleMatcher;
import com.ash.suci.ripple.RippleRuns;
import com.ash.suci.ripple.Tasks;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the Impact Ripple (S16 §3): the matcher with its boundary and dependents, and the reads of tasks, notices, runs and owners. */
@Configuration
public class RippleConfiguration {

    /** The matcher's lease: renewed every tick, so a node that dies hands it over within this. */
    static final Duration MATCHER_LEASE = Duration.ofSeconds(30);

    @Bean
    PgVolumeOwners rippleVolumeOwners(DataSource ds, SuciConfig config) {
        return new PgVolumeOwners(ds, config.node().id());
    }

    @Bean
    RippleMatcher rippleMatcher(DataSource ds, Cluster cluster, SuciConfig config, AccessControl access, PgVolumeOwners rippleVolumeOwners) {
        PgBoundary boundary = new PgBoundary(access);
        return new RippleMatcher(ds, cluster, config.node().id(), MATCHER_LEASE, new PgDependents(), boundary::forRun, rippleVolumeOwners);
    }

    @Bean
    Tasks rippleTasks(DataSource ds, SuciConfig config, EditionSettings settings) {
        return new Tasks(ds, config.node().id(), new LocalMasterKeys(settings.keysDir(), PgEditionKeys.checks(ds)));
    }

    @Bean
    AnswerNotices rippleNotices(DataSource ds) {
        return new AnswerNotices(ds);
    }

    @Bean
    RippleRuns rippleRuns(DataSource ds) {
        return new RippleRuns(ds);
    }
}
