// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.records;

import com.ash.suci.app.editions.EditionSettings;
import com.ash.suci.app.editions.LocalMasterKeys;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.records.RecordsSettings;
import com.ash.suci.records.certificates.PgCertificates;
import com.ash.suci.records.disposition.DispositionChanges;
import com.ash.suci.records.disposition.PgDisposition;
import com.ash.suci.records.holds.MatterChanges;
import com.ash.suci.records.holds.PgHolds;
import com.ash.suci.records.holds.PgMatters;
import com.ash.suci.records.retention.PgRetention;
import com.ash.suci.records.retention.PgRetentionSweep;
import com.ash.suci.records.retention.RetentionChanges;
import com.ash.suci.records.store.RecordsStore;
import com.ash.suci.trust.sign.SigningKey;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires legal holds, retention, the retention sweep, disposition and certificates (S17 §3 to §5): the stores, and the four maker-checker
 * kinds this lane owns (the change store collects every {@link ChangeHandler} bean). A hold is judged where a destruction happens
 * ({@code PgEditionKeys}), not here.
 */
@Configuration
public class RecordsConfiguration {

    @Bean
    RecordsStore recordsStore(DataSource ds, SuciConfig config, EditionSettings settings) {
        return new RecordsStore(ds, config.node().id(), new LocalMasterKeys(settings.keysDir(), PgEditionKeys.checks(ds)));
    }

    @Bean
    PgHolds legalHolds() {
        return new PgHolds();
    }

    @Bean
    PgMatters legalMatters(RecordsStore recordsStore, PgAdminChanges adminChanges) {
        return new PgMatters(recordsStore, adminChanges);
    }

    @Bean
    PgRetention retentionStore(RecordsStore recordsStore, PgAdminChanges adminChanges, RecordsSettings recordsSettings) {
        return new PgRetention(recordsStore, adminChanges, recordsSettings);
    }

    @Bean
    PgRetentionSweep retentionSweep(RecordsStore recordsStore, RecordsSettings recordsSettings) {
        return new PgRetentionSweep(recordsStore, recordsSettings);
    }

    @Bean
    PgCertificates destructionCertificates(RecordsStore recordsStore, SigningKey signingKey) {
        return new PgCertificates(recordsStore, signingKey);
    }

    @Bean
    PgDisposition dispositionStore(RecordsStore recordsStore, PgAdminChanges adminChanges, PgEditionKeys editionKeys, PgCertificates destructionCertificates,
            RecordsSettings recordsSettings) {
        return new PgDisposition(recordsStore, adminChanges, editionKeys, destructionCertificates, recordsSettings);
    }

    @Bean
    ChangeHandler matterReleaseChange(RecordsStore recordsStore) {
        return new MatterChanges(recordsStore);
    }

    @Bean
    ChangeHandler retentionScheduleSetChange(RecordsStore recordsStore) {
        return RetentionChanges.scheduleSet(recordsStore);
    }

    @Bean
    ChangeHandler retentionBindChange(RecordsStore recordsStore) {
        return RetentionChanges.bind(recordsStore);
    }

    @Bean
    ChangeHandler dispositionApproveChange(RecordsStore recordsStore) {
        return new DispositionChanges(recordsStore);
    }
}
