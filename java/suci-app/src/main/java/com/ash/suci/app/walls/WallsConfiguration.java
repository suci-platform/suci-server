// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.walls;

import com.ash.suci.app.editions.EditionSettings;
import com.ash.suci.app.editions.LocalMasterKeys;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.records.RecordsSettings;
import com.ash.suci.records.walls.Barriers;
import com.ash.suci.records.walls.BreakGlass;
import com.ash.suci.records.walls.Crossings;
import com.ash.suci.records.walls.PgBreakGlass;
import com.ash.suci.records.walls.PgCrossings;
import com.ash.suci.records.walls.PgWallScope;
import com.ash.suci.records.walls.PgWalls;
import com.ash.suci.records.walls.WallChanges;
import com.ash.suci.records.walls.WallScope;
import com.ash.suci.records.walls.Walls;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires information walls, crossings and break-glass (S17 §1, §2): the stores, the scope reader and the six maker-checker kinds (the change
 * store collects every {@link ChangeHandler} bean). The wall itself is applied in {@code PgAccessControl}, where scope is made, not here.
 */
@Configuration
public class WallsConfiguration {

    @Bean
    Barriers wallBarriers(DataSource ds, SuciConfig config, EditionSettings settings) {
        return new Barriers(ds, config.node().id(), new LocalMasterKeys(settings.keysDir(), PgEditionKeys.checks(ds)));
    }

    @Bean
    Walls walls(Barriers wallBarriers, PgAdminChanges adminChanges) {
        return new PgWalls(wallBarriers, adminChanges);
    }

    @Bean
    Crossings crossings(Barriers wallBarriers, PgAdminChanges adminChanges, RecordsSettings recordsSettings) {
        return new PgCrossings(wallBarriers, adminChanges, recordsSettings);
    }

    @Bean
    BreakGlass breakGlass(Barriers wallBarriers, PgAdminChanges adminChanges, RecordsSettings recordsSettings) {
        return new PgBreakGlass(wallBarriers, adminChanges, recordsSettings);
    }

    @Bean
    WallScope wallScope(DataSource ds) {
        return new PgWallScope(ds);
    }

    @Bean
    ChangeHandler wallOpenChange(SuciConfig config) {
        return WallChanges.open(config.node().id());
    }

    @Bean
    ChangeHandler wallInsiderAddChange(SuciConfig config) {
        return WallChanges.insiderAdd(config.node().id());
    }

    @Bean
    ChangeHandler wallNodeRemoveChange(SuciConfig config) {
        return WallChanges.nodeRemove(config.node().id());
    }

    @Bean
    ChangeHandler wallCloseChange(SuciConfig config) {
        return WallChanges.close(config.node().id());
    }

    @Bean
    ChangeHandler wallCrossChange(SuciConfig config, RecordsSettings recordsSettings) {
        return WallChanges.cross(config.node().id(), recordsSettings);
    }

    @Bean
    ChangeHandler breakGlassOpenChange(SuciConfig config, RecordsSettings recordsSettings) {
        return WallChanges.breakGlassOpen(config.node().id(), recordsSettings);
    }
}
