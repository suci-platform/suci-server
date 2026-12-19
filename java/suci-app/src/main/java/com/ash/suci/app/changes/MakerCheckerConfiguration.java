// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.changes;

import com.ash.suci.app.profile.ProductionProfile;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.RoleAssignChange;
import com.ash.suci.persistence.ScimMemberAddChange;
import com.ash.suci.persistence.SettingChange;
import java.util.List;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Maker-checker's wiring (Sprint 9): the change store over every {@link ChangeHandler} bean in the application (other packages add their
 * kinds just by declaring one), and the development switch {@code suci.admin.maker-checker.enabled}. Off, the server behaves as before
 * Sprint 9 (a grant to someone else applies at once; change.approve held anywhere approves); the production profile refuses to start so.
 */
@Configuration
public class MakerCheckerConfiguration {

    public static final String SWITCH = "suci.admin.maker-checker.enabled";
    private static final Logger LOG = LoggerFactory.getLogger(MakerCheckerConfiguration.class);

    @Bean
    ChangeHandler roleAssignChange() {
        return new RoleAssignChange();
    }

    @Bean
    ChangeHandler scimMemberAddChange() {
        return new ScimMemberAddChange();
    }

    @Bean
    ChangeHandler settingChange() {
        return new SettingChange();
    }

    @Bean
    PgAdminChanges adminChanges(DataSource ds, List<ChangeHandler> handlers, SuciConfig config, Environment env) {
        boolean enabled = env.getProperty(SWITCH, Boolean.class, true);
        if (!enabled) {
            if (ProductionProfile.production(env)) {
                throw new IllegalStateException(ProductionProfile.message(List.of(SWITCH + " is false: in production every grant waits for a second person")));
            }
            LOG.warn("Maker-checker is off ({}=false): grants to others apply at once. Development only", SWITCH);
        }
        PgAdminChanges changes = new PgAdminChanges(ds, handlers, config.node().id(), enabled);
        LOG.info("Maker-checker kinds: {}", changes.kinds());
        return changes;
    }
}
