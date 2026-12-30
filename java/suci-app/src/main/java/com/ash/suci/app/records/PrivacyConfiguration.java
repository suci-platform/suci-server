// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.records;

import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.query.lexical.Analyzer;
import com.ash.suci.records.RecordsSettings;
import com.ash.suci.records.certificates.PgCertificates;
import com.ash.suci.records.privacy.DsarChanges;
import com.ash.suci.records.privacy.DsarSearch;
import com.ash.suci.records.privacy.ErasureChanges;
import com.ash.suci.records.privacy.PgDsarCases;
import com.ash.suci.records.privacy.PgDsarSearch;
import com.ash.suci.records.privacy.PgErasures;
import com.ash.suci.records.store.RecordsStore;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires DSAR cases, the DSAR search and erasures (S17 §6): the stores, the two maker-checker kinds this lane owns (dsar.open, erasure.approve;
 * the change store collects every {@link ChangeHandler} bean), and the search's terms, which are Sprint 11's analyzer so a name gives exactly
 * the terms its passages were indexed with. Readability is the server's one scope ({@link AccessControl}), walls included.
 */
@Configuration
public class PrivacyConfiguration {

    @Bean
    PgDsarCases dsarCases(RecordsStore recordsStore, PgAdminChanges adminChanges, AccessControl accessControl) {
        return new PgDsarCases(recordsStore, adminChanges, accessControl);
    }

    @Bean
    PgDsarSearch dsarSearch(RecordsStore recordsStore, AccessControl accessControl) {
        return new PgDsarSearch(recordsStore, accessControl, analyzerTerms());
    }

    @Bean
    PgErasures erasures(RecordsStore recordsStore, PgAdminChanges adminChanges, PgEditionKeys editionKeys, PgCertificates destructionCertificates) {
        return new PgErasures(recordsStore, adminChanges, editionKeys, destructionCertificates);
    }

    @Bean
    ChangeHandler dsarOpenChange(RecordsStore recordsStore, RecordsSettings recordsSettings) {
        return new DsarChanges(recordsStore, recordsSettings);
    }

    @Bean
    ChangeHandler erasureApproveChange(RecordsStore recordsStore) {
        return new ErasureChanges(recordsStore);
    }

    /** The passages' analyzer as the search's terms: English, French and German stemmed, every other language folded only. */
    static DsarSearch.Terms analyzerTerms() {
        return new DsarSearch.Terms() {
            @Override
            public List<String> stemmed() {
                return Analyzer.LANGUAGES;
            }

            @Override
            public String other() {
                return Analyzer.OTHER;
            }

            @Override
            public List<String> terms(String group, String text) {
                return Analyzer.of(group).terms(text);
            }
        };
    }
}
