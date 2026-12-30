// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import com.ash.suci.app.diff.DiffViewers;
import com.ash.suci.app.graph.GraphScopes;
import com.ash.suci.app.security.Authority;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.diff.DiffViewer;
import com.ash.suci.ripple.Boundary;
import com.ash.suci.ripple.PgBoundary;
import com.ash.suci.ripple.PgDependents;
import com.ash.suci.ripple.PgVolumeOwners;
import com.ash.suci.ripple.RippleMatcher;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * What leakage v10 plants in the server, test-only and off unless a control turns it on (S16 §6: "a planted leak on purpose, which the suite
 * must catch"). Import {@link Beans} with {@code @Import}. The flags are static: the v10 classes run one at a time, and each control turns its
 * flag off again in a {@code finally}.
 *
 * <ul>
 * <li>{@link #diffLeak}: the diff's viewer is built as the server builds it, then its compare scope is widened to every node. A Volume the
 * caller may not read is then compared like any other, so its Editions' references (card ids, items, counts, hash) are shown where the 404 of a
 * missing Volume belonged. The {@code diff} family's hidden-against-missing probe must catch it.</li>
 * <li>{@link #boundaryOff}: the boundary rule switched off ("the boundary rule switched off in the test"): every edge counts, so a dependent
 * whose owner cannot read the source gets a task row and is counted in the run's tasks by kind, where it belonged only in {@code withheld}.
 * The {@code ripple} family's boundary probe must catch it.</li>
 * </ul>
 */
public final class V10Plants {

    /** While on, every diff viewer may compare everywhere. */
    public static volatile boolean diffLeak;

    /** While on, the ripple's boundary rule counts every edge. */
    public static volatile boolean boundaryOff;

    private V10Plants() {
    }

    @TestConfiguration
    public static class Beans {

        /** The server's own viewers behind the plant: the same rule, widened only while {@link #diffLeak} is on. */
        @Bean
        @Primary
        DiffViewers v10PlantedDiffViewers(Authority authority, AccessControl access, GraphScopes scopes, DataSource ds) {
            return new PlantedViewers(authority, access, scopes, ds);
        }

        /**
         * The matcher the ripple's workers drive, built as {@code RippleConfiguration.rippleMatcher} builds it, with the boundary behind the
         * plant. The server's own matcher bean stays, undriven: the workers take the primary one.
         */
        @Bean
        @Primary
        RippleMatcher v10PlantedRippleMatcher(DataSource ds, Cluster cluster, SuciConfig config, AccessControl access, PgVolumeOwners rippleVolumeOwners) {
            PgBoundary real = new PgBoundary(access);
            return new RippleMatcher(ds, cluster, config.node().id(), Duration.ofSeconds(30), new PgDependents(), () -> planted(real.forRun()),
                    rippleVolumeOwners);
        }
    }

    /** The run's own boundary, unless the plant is on: then every edge counts. */
    static Boundary planted(Boundary real) {
        return (c, edge, owner, newCard) -> boundaryOff || real.counts(c, edge, owner, newCard);
    }

    /** {@link DiffViewers} unchanged unless {@link #diffLeak} is on. */
    static final class PlantedViewers extends DiffViewers {

        PlantedViewers(Authority authority, AccessControl access, GraphScopes scopes, DataSource ds) {
            super(authority, access, scopes, ds);
        }

        @Override
        public DiffViewer of(String who) {
            DiffViewer v = super.of(who);
            if (!diffLeak) {
                return v;
            }
            return new DiffViewer(v.principal(), v.onBehalfOf(), v.privileged(), n -> true, v.curate(), (vol, at) -> true, v.graphs());
        }
    }
}
