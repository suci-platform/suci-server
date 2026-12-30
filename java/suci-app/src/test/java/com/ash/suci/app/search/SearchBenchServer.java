// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.SuciApplication;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.keys.EditionKey;
import com.ash.suci.embed.Embedder;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.persistence.PgVectors;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;

/**
 * The real server inside the bench (S12 contract §4a item 3): {@link SuciApplication} started on the bench's database, so a timed search is
 * {@link LibrarySearch#search} itself, with the Card lookup, the query embedding by the in-server model, the concept lane and the audit line in
 * the timed path. Started without the Dock (no workers), with the re-index sweep a day away (the bench writes its passages by SQL, under a
 * chunker version of its own, which the sweep would queue for indexing again) and with no as-of cap (the bench measures where it should be).
 * The test sources' own beans are kept out of its component scan.
 */
final class SearchBenchServer implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final ConfigurableApplicationContext app;
    final LibrarySearch search;
    final QueryConcepts concepts;
    final DataSource ds;

    /** Test classes (target/test-classes) are not scanned: their test configurations would replace the server's own beans. */
    static final class NoTestBeans extends TypeExcludeFilter {
        @Override
        public boolean match(MetadataReader reader, MetadataReaderFactory factory) throws IOException {
            String where = reader.getResource().getURI().toString();
            return where.contains("/test-classes/");
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof NoTestBeans;
        }

        @Override
        public int hashCode() {
            return NoTestBeans.class.hashCode();
        }
    }

    /**
     * @param efSearch {@code suci.search.ef-search}, or 0 for the server's default
     * @param ginFirst {@code suci.search.words-gin-first}
     */
    SearchBenchServer(String url, String user, String password, Path home, Path models, int poolSize, int passageThreads, int efSearch, boolean ginFirst) {
        Map<String, Object> p = new java.util.LinkedHashMap<>();
        p.put("server.port", "0");
        p.put("suci.home", home.toString());
        p.put("suci.lake.root", home.resolve("lake").toString());
        p.put("suci.node.id", "bench-1");
        p.put("suci.node.address", "http://127.0.0.1:1");
        p.put("suci.database.url", url);
        p.put("suci.database.user", user);
        p.put("suci.database.password", password);
        p.put("suci.database.pool-size", String.valueOf(poolSize));
        p.put("suci.auth.token-secret", "search-bench-token-secret-0123456789abcdef");
        p.put("suci.dock.workers", "0");
        p.put("suci.search.reindex-sweep-seconds", "86400");
        p.put("suci.search.as-of-most-documents", "100000");
        p.put("suci.search.words-gin-first", String.valueOf(ginFirst));
        if (efSearch > 0) {
            p.put("suci.search.ef-search", String.valueOf(efSearch));
        }
        p.put("suci.search.embed.models-dir", models.toString());
        p.put("suci.search.embed.passage-threads", String.valueOf(passageThreads));
        p.put("suci.search.embed.query-threads", "8");
        // as command-line arguments: they come before application.yaml (default properties would come after it)
        String[] args = p.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
        SpringApplicationBuilder b = new SpringApplicationBuilder(SuciApplication.class)
                .initializers(ctx -> ctx.getBeanFactory().registerSingleton("searchBenchNoTestBeans", new NoTestBeans()));
        app = b.run(args);
        search = app.getBean(LibrarySearch.class);
        concepts = app.getBean(QueryConcepts.class);
        ds = app.getBean(DataSource.class);
    }

    /** The in-server model, once it is loaded (it loads on a thread of its own); fails after {@code seconds}. */
    Embedder embedder(int seconds) throws InterruptedException {
        QueryVectors q = app.getBean(QueryVectors.class);
        for (int i = 0; i < seconds * 10 && !q.on(); i++) {
            Thread.sleep(100);
        }
        Embedder e = app.getBean(Embedder.class);
        PgVectors.Model m = com.ash.suci.llm.store.Jdbc.tx(ds, PgVectors::model);
        for (int i = 0; i < seconds * 10; i++) {
            try {
                e.embed(List.of(new Embedder.Text("probe", "probe")), Embedder.Kind.QUERY, new Embedder.Pin(m.id(), m.sha256(), m.dimensions()));
                return e;
            } catch (Embedder.Unavailable u) {
                Thread.sleep(100);
            }
        }
        throw new IllegalStateException("the in-server embedding model did not load in " + seconds + " s");
    }

    /** A new Edition key from the server's own key ring (made on its first start), to seal the bench's sealed passages with. */
    EditionKey editionKey(CallNumber at) {
        return app.getBean(PgEditionKeys.class).newEditionKey(at);
    }

    /** A reader whose Library Card allows these nodes and denies those, from a minute ago. */
    void reader(String id, List<CallNumber> allowed, List<CallNumber> denied) {
        PgAccessControl ac = new PgAccessControl(ds);
        Instant from = Instant.now().minusSeconds(60);
        ac.addPrincipal(id, PrincipalKind.USER, id);
        for (CallNumber n : allowed) {
            ac.grant(AclEntry.of(n, id, Permission.READ, Effect.ALLOW, from, "bench", "search bench"));
        }
        for (CallNumber n : denied) {
            ac.grant(AclEntry.of(n, id, Permission.READ, Effect.DENY, from, "bench", "search bench"));
        }
    }

    /** What one search gave: its hits, the lanes named late, whether words were skipped; or the refusal's sentence. */
    record Answer(int hits, List<String> late, boolean wordsSkipped, String refused) {
    }

    /**
     * One search as the API asks it ({@link LibrarySearch#search}, via {@code API}).
     *
     * @param modes {@code lexical}, {@code vector}, {@code graph}; empty for all
     * @param at as of this instant, or null for now
     */
    Answer search(String who, String query, List<String> modes, Instant at) {
        ObjectNode body = JSON.createObjectNode().put("query", query).put("limit", 10);
        if (!modes.isEmpty()) {
            modes.forEach(body.putArray("modes")::add);
        }
        if (at != null) {
            body.put("validAt", at.toString()).put("knownAt", at.toString());
        }
        try {
            Map<String, Object> out = search.search(who, body, "API");
            @SuppressWarnings("unchecked")
            List<String> late = out.containsKey("late") ? new ArrayList<>((List<String>) out.get("late")) : List.of();
            return new Answer(((List<?>) out.get("hits")).size(), late, out.containsKey("wordsSkipped"), null);
        } catch (SuciException e) {
            return new Answer(0, List.of(), false, e.getMessage());
        }
    }

    @Override
    public void close() {
        SpringApplication.exit(app);
    }
}
