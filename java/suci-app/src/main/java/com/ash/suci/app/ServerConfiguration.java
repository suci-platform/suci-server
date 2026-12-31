// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app;

import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.identity.Identities;
import com.ash.suci.app.settings.SecretFiles;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgCatalog;
import com.ash.suci.persistence.PgConfigOverrides;
import com.ash.suci.persistence.PgOidc;
import com.ash.suci.app.oidc.OidcClient;
import com.ash.suci.app.oidc.OidcSettings;
import com.ash.suci.persistence.PgRoleViews;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgCluster;
import com.ash.suci.persistence.PgIdentities;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import com.ash.suci.app.dock.DockService;
import com.ash.suci.app.dock.DockWorkers;
import com.ash.suci.dock.extract.DocumentText;
import com.ash.suci.dock.extract.PdfText;
import com.ash.suci.dock.extract.Tier1;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.app.editions.EditionService;
import com.ash.suci.app.editions.EditionSettings;
import com.ash.suci.app.editions.LocalMasterKeys;
import com.ash.suci.app.profile.ProductionProfile;
import com.ash.suci.dock.lake.LakeEditions;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.persistence.PgEditions;
import com.ash.suci.trust.sign.SigningKey;
import com.ash.suci.trust.sign.SigningKeyFile;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The server's parts: its configuration (the {@code suci.*} properties), the database pool and the PostgreSQL stores. */
@Configuration
public class ServerConfiguration {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ServerConfiguration.class);

    /** The {@code suci.*} properties (application.yaml, the site file, the settings files, environment, command line), checked. */
    @Bean
    @ConditionalOnMissingBean
    SuciConfig suciConfig(Environment env) {
        Map<String, String> flat = Binder.get(env).bind(SuciConfig.PREFIX, Bindable.mapOf(String.class, String.class)).orElse(Map.of());
        return SuciConfig.fromProperties(SecretFiles.resolve(flat));
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(DataSource.class)
    DataSource dataSource(SuciConfig config) {
        return Database.open(config.database(), config.node().id());
    }

    @Bean
    @ConditionalOnMissingBean
    Identities identities(DataSource ds, org.springframework.core.env.Environment env) {
        // S18: demo passwords sign in only under the demo mark (DemoMark refuses the mark under production)
        return new PgIdentities(ds, com.ash.suci.app.profile.DemoMark.demoSignIns(env));
    }

    @Bean
    @ConditionalOnMissingBean
    AccessControl accessControl(DataSource ds) {
        return new PgAccessControl(ds);
    }

    @Bean
    PgAudit audit(DataSource ds, SuciConfig config) {
        return new PgAudit(ds, config.node().id());
    }

    @Bean
    EditionSettings editionSettings(Environment env) {
        return EditionSettings.from(env);
    }

    /**
     * The S17 settings (walls, break-glass, DSAR, retention), checked at start: a value out of range stops the start in one sentence. The
     * emergency mode of break-glass stays off unless {@code suci.break-glass.emergency} turns it on (owner decision 4).
     */
    @Bean
    com.ash.suci.records.RecordsSettings recordsSettings(Environment env) {
        com.ash.suci.records.RecordsSettings s = com.ash.suci.records.RecordsSettings.from(env::getProperty);
        if (s.emergency()) {
            LOG.warn("Break-glass emergency mode is on: a grant opens at once and every compliance officer is asked to review it");
        }
        return s;
    }

    @Bean
    PgEditionKeys editionKeys(DataSource ds, EditionSettings settings) {
        return new PgEditionKeys(ds, new LocalMasterKeys(settings.keysDir(), PgEditionKeys.checks(ds)));
    }

    @Bean
    PgEditions editions(DataSource ds) {
        return new PgEditions(ds);
    }

    /** This node's signing key (a key file until a KMS or HSM signs for the node), its public halves published in the catalogue. */
    @Bean
    SigningKey signingKey(EditionSettings settings, SuciConfig config, PgEditions editions) {
        SigningKey key = SigningKeyFile.loadOrCreate(settings.keysDir().resolve("signing-" + config.node().id() + ".key"));
        var pub = key.publicKeys();
        editions.publishSigningKey(pub.keyId(), config.node().id(), pub.mlDsa(), pub.ed25519(), "LOCAL");
        return key;
    }

    @Bean
    LakeEditions lakeEditions(SuciConfig config, EditionSettings settings, Environment env) {
        java.util.Map<String, String> options = new java.util.TreeMap<>();
        for (String k : java.util.List.of("endpoint", "region", "path-style")) {
            String v = env.getProperty("suci.lake.s3." + k, "").strip();
            if (!v.isEmpty()) {
                options.put("lake.s3." + k, v);
            }
        }
        // the store's keys, when given (a secrets file): otherwise the AWS default chain (environment, profile, the machine's role)
        String access = env.getProperty("suci.lake.s3.access-key", "").strip();
        String secret = env.getProperty("suci.lake.s3.secret-key", "").strip();
        if (!access.isEmpty() && !secret.isEmpty()) {
            System.setProperty("aws.accessKeyId", access);
            System.setProperty("aws.secretAccessKey", secret);
        }
        LakeEditions lake = new LakeEditions(config.lake().root(), config.lake().format(),
                settings.workDir().resolve("lake-handover").resolve(config.node().id()), options);
        var store = lake.files().storeLock();
        LOG.info("Lake {} ({}): {}", lake.root(), config.lake().format(), store.objectLock()
                ? "Object Lock is on" + (store.defaultMode() == null ? "" : ", default " + store.defaultMode() + " " + store.defaultDays() + " days")
                : store.detail());
        return lake;
    }

    @Bean
    EditionService editionService(PgEditions editions, PgEditionKeys keys, LakeEditions lake, SigningKey signer, SuciConfig config,
            EditionSettings settings, Environment env, DataSource ds) {
        if (ProductionProfile.production(env)) {
            if (keys.activeProviders().contains("LOCAL")) {
                LOG.warn("Production uses a LOCAL key ring: its master key is a file under {}. Use the bank's KMS or HSM for master keys",
                        settings.keysDir());
            }
            LOG.warn("Production signs Editions with a key file ({}): a KMS or HSM signer is planned", settings.keysDir());
        } else if (settings.seedRing() && keys.seedInstallationRing("dev-local", "LOCAL", "dev-local", "suci")) {
            LOG.info("Created the development key ring 'dev-local' over the whole installation (master key {}/dev-local.key)", settings.keysDir());
        }
        return new EditionService(editions, keys, lake, signer, config.node().id(), settings.maxBytes(), java.time.Clock.systemUTC(),
                new com.ash.suci.persistence.PgLakeProtection(ds));
    }

    @Bean
    com.ash.suci.app.lake.LakeAudit lakeAudit(PgEditions editions, LakeEditions lake, SigningKey signer, SuciConfig config) {
        return new com.ash.suci.app.lake.LakeAudit(editions, lake.files(), signer, config.node().id(), java.time.Clock.systemUTC());
    }

    @Bean
    com.ash.suci.persistence.PgCatalogSearch catalogSearch(DataSource ds) {
        return new com.ash.suci.persistence.PgCatalogSearch(ds);
    }

    /** The MCP server (F-MCP-01) at /api/v1/mcp: behind the same token filter as the API, so every call carries a Library Card. */
    @Bean
    com.ash.suci.mcp.SuciMcp suciMcp(com.ash.suci.app.search.LibrarySearch search, com.ash.suci.persistence.PgCatalogSearch names, EditionService editions, PgDock dock,
            com.ash.suci.app.security.Authority authority, com.ash.suci.persistence.PgAudit audit, DocumentText texts) {
        var catalog = new com.ash.suci.app.mcp.LibraryCatalog(search, names, editions, dock, authority, audit, texts);
        return new com.ash.suci.mcp.SuciMcp(catalog, new com.fasterxml.jackson.databind.ObjectMapper()
                .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule()), "/api/v1/mcp", "0.1.0", req -> {
                    Object p = req.getAttribute(com.ash.suci.app.security.Principal.ATTRIBUTE);
                    return p instanceof com.ash.suci.app.security.Principal pr && !(pr.isService() && !pr.roles().contains("*")) ? pr.user() : null;
                });
    }

    @Bean
    org.springframework.boot.web.servlet.ServletRegistrationBean<jakarta.servlet.http.HttpServlet> mcpServlet(com.ash.suci.mcp.SuciMcp mcp) {
        var bean = new org.springframework.boot.web.servlet.ServletRegistrationBean<>(mcp.servlet(), "/api/v1/mcp");
        bean.setName("suci-mcp");
        bean.setAsyncSupported(true);
        return bean;
    }

    @Bean
    com.ash.suci.persistence.PgStacks stacks(DataSource ds) {
        return new com.ash.suci.persistence.PgStacks(ds);
    }

    @Bean
    com.ash.suci.persistence.PgDirectory directory(DataSource ds) {
        return new com.ash.suci.persistence.PgDirectory(ds);
    }

    @Bean
    com.ash.suci.persistence.PgIdempotency idempotency(DataSource ds, SuciConfig config) {
        // a claim's node is gone when unheard for three heartbeats (as the cluster map judges it) or restarted since
        var store = new com.ash.suci.persistence.PgIdempotency(ds, config.node().id(), java.time.Duration.ofSeconds(3L * config.cluster().heartbeatSeconds()));
        // keys are kept a day; any node may sweep (a delete by age is the same from every node)
        Thread.ofVirtual().name("suci-idempotency-sweep").start(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(java.time.Duration.ofMinutes(30));
                    store.sweep(java.time.Duration.ofHours(24));
                } catch (InterruptedException e) {
                    return;
                } catch (RuntimeException e) {
                    LOG.debug("idempotency sweep: {}", e.getMessage());
                }
            }
        });
        return store;
    }

    @Bean
    com.ash.suci.persistence.PgPeople people(DataSource ds) {
        return new com.ash.suci.persistence.PgPeople(ds);
    }

    @Bean
    PgDock dockStore(DataSource ds, SuciConfig config) {
        return new PgDock(ds, java.time.Duration.ofSeconds(3L * config.cluster().heartbeatSeconds()));
    }

    @Bean
    Tier1 tier1(Environment env) {
        String extra = env.getProperty("suci.dock.terms-file", "");
        return Tier1.standard(env.getProperty("suci.dock.control-ids", ""), extra.isBlank() ? null : java.nio.file.Path.of(extra));
    }

    @Bean
    DocumentText documentText(Environment env) {
        PdfText.Settings d = PdfText.Settings.DEFAULT;
        return new DocumentText(new PdfText(new PdfText.Settings(
                env.getProperty("suci.dock.pdf.max-pages", Integer.class, d.maxPages()),
                env.getProperty("suci.dock.pdf.max-chars", Integer.class, d.maxChars()),
                env.getProperty("suci.dock.pdf.heap-mb", Integer.class, d.heapMb()),
                env.getProperty("suci.dock.pdf.seconds", Integer.class, d.seconds()),
                env.getProperty("suci.dock.pdf.at-once", Integer.class, d.atOnce()), java.util.List.of())));
    }

    @Bean
    DockService dockService(EditionService editions, PgDock dock, DocumentText texts, Tier1 tier1, SuciConfig config) {
        return new DockService(editions, dock, texts, tier1, config.node().id());
    }

    @Bean
    DockWorkers dockWorkers(DockService dock, Environment env) {
        int workers = Integer.parseInt(env.getProperty("suci.dock.workers", "4").strip());
        if (workers < 0 || workers > 64) {
            throw new IllegalStateException("suci.dock.workers must be between 0 and 64: " + workers);
        }
        int background = Integer.parseInt(env.getProperty("suci.dock.background-workers", "2").strip());
        if (background < 0 || background > 64) {
            throw new IllegalStateException("suci.dock.background-workers must be between 0 and 64: " + background);
        }
        return new DockWorkers(dock, workers, background, java.time.Duration.ofMillis(Long.parseLong(env.getProperty("suci.dock.poll-millis", "1000").strip())),
                java.time.Duration.ofSeconds(Long.parseLong(env.getProperty("suci.dock.claim-seconds", "120").strip())),
                Integer.parseInt(env.getProperty("suci.dock.max-attempts", "5").strip()));
    }

    @Bean
    OidcSettings oidcSettings(Environment env) {
        return OidcSettings.from(env);
    }

    @Bean
    OidcClient oidcClient(OidcSettings settings) {
        return new OidcClient(settings);
    }

    @Bean
    PgOidc oidc(DataSource ds) {
        return new PgOidc(ds);
    }

    @Bean
    com.ash.suci.persistence.PgOntologies ontologies(DataSource ds) {
        return new com.ash.suci.persistence.PgOntologies(ds);
    }

    @Bean
    com.ash.suci.app.ontology.OntologyService ontologyService(com.ash.suci.persistence.PgOntologies ontologies, PgEditions editions, SigningKey signer,
            SuciConfig config) {
        return new com.ash.suci.app.ontology.OntologyService(ontologies, editions, signer, config.node().id(), java.time.Clock.systemUTC());
    }

    @Bean
    PgRoleViews roleViews(DataSource ds) {
        return new PgRoleViews(ds);
    }

    @Bean
    PgCatalog catalog(DataSource ds) {
        return new PgCatalog(ds);
    }

    @Bean
    PgConfigOverrides configOverrides(DataSource ds) {
        return new PgConfigOverrides(ds);
    }

    @Bean
    @ConditionalOnMissingBean
    Cluster cluster(DataSource ds) {
        return new PgCluster(ds);
    }

    /** Tomcat's document root in this node's temp folder (Spring would otherwise make one in the system's /tmp). */
    @Bean
    org.springframework.boot.web.server.WebServerFactoryCustomizer<org.springframework.boot.web.servlet.server.ConfigurableServletWebServerFactory> docbase() {
        return f -> {
            if (SuciApplication.tempFolder != null) {
                f.setDocumentRoot(SuciApplication.tempFolder.resolve("docbase").toFile());
            }
        };
    }
}
