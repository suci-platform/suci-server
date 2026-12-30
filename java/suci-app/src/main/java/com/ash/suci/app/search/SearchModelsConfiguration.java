// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgAudit;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The model switch (S15 §3): its two maker-checker kinds, the re-embed job and the operations behind the API and {@code suci-admin search}.
 * The embedding policy's kind ({@link EmbedPolicyChange}) is a component of its own; the policy itself is {@code EmbedConfiguration}'s bean.
 */
@Configuration
public class SearchModelsConfiguration {

    @Bean
    SearchModelChange.Add searchModelAdd(EmbedSettings s) {
        return new SearchModelChange.Add(SearchModels.reach(s));
    }

    @Bean
    SearchModelChange.Use searchModelUse(EmbedSettings s) {
        return new SearchModelChange.Use(SearchModels.reach(s));
    }

    /** None on a node without an embedder, as the embed job: it neither takes nor runs a re-embed. */
    @Bean
    ReembedJob reembedJob(ObjectProvider<EmbedJob> embed, DataSource ds) {
        EmbedJob e = embed.getIfAvailable();
        return e == null ? null : new ReembedJob(e, ds);
    }

    @Bean
    SearchModels searchModels(DataSource ds, EmbedSettings s, ObjectProvider<EmbedderRegistry> embedders, PgAdminChanges changes, PgAudit audit) {
        return new SearchModels(ds, s, embedders.getIfAvailable(), changes, audit);
    }
}
