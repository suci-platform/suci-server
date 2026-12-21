// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.profile.ProductionProfile;
import com.ash.suci.app.tier2.EmbedClient;
import com.ash.suci.persistence.PgEditionKeys;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** The embed job (Sprint 11), only on nodes that name a worker; a node that names none neither queues the job nor takes one. */
@Configuration
public class EmbedConfiguration {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(EmbedConfiguration.class);

    @Bean
    EmbedSettings embedSettings(Environment env) {
        EmbedSettings s = EmbedSettings.from(env::getProperty);
        if (s.remote() && !env.getProperty(EmbedSettings.ALLOW_PLAINTEXT_REMOTE, Boolean.class, false)) {
            String refusal = EmbedSettings.PREFIX + "endpoint " + s.endpoint() + " is not on this host and the connection is plaintext; set "
                    + EmbedSettings.ALLOW_PLAINTEXT_REMOTE + "=true only if the network between them is trusted";
            if (ProductionProfile.production(env)) {
                throw new IllegalStateException(ProductionProfile.message(List.of(refusal)));
            }
            LOG.warn("Embeddings: {} (refused under the production profile)", refusal);
        }
        return s;
    }

    @Bean(destroyMethod = "close")
    EmbedClient embedClient(EmbedSettings s) {
        return s.on() ? new EmbedClient(s.endpoint(), s.concurrency(), s.deadline(), s.attempts(), s.backoff()) : null;
    }

    @Bean(destroyMethod = "close")
    QueryVectors queryVectors(EmbedSettings s) {
        return new QueryVectors(s);
    }

    @Bean
    EmbedJob embedJob(EmbedSettings s, ObjectProvider<EmbedClient> client, PgEditionKeys keys, DataSource ds) {
        EmbedClient c = client.getIfAvailable();
        return c == null ? null : new EmbedJob(c, keys, ds, s.batch());
    }
}
