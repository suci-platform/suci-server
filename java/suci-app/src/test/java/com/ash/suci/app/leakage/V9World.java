// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import com.ash.suci.app.SuciApplication;
import com.ash.suci.app.search.FakeEmbeddingsServer;
import com.ash.suci.app.search.LibrarySearch;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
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
 * One world of a two-world timing probe: its own database (made by {@link V8Fixture}, dropped at shutdown), its own
 * {@link FakeEmbeddingsServer} on the loopback address, and the real server ({@link SuciApplication}) started on them on a free port, with the
 * Dock's workers on and the test sources' own beans kept out of its component scan (as {@code SearchBenchServer} does). Two worlds run in one
 * JVM on one machine, so the machine's load falls on both alike, and a difference the gate finds is the server's.
 */
final class V9World implements AutoCloseable {

    /** Test classes (target/test-classes) are not scanned: their test configurations would replace the server's own beans. */
    static final class NoTestBeans extends TypeExcludeFilter {
        @Override
        public boolean match(MetadataReader reader, MetadataReaderFactory factory) throws IOException {
            return reader.getResource().getURI().toString().contains("/test-classes/");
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

    final V8Fixture fixture;
    final FakeEmbeddingsServer fake;
    final ConfigurableApplicationContext app;
    final LibrarySearch search;
    final DataSource ds;
    final String base;
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();

    /**
     * @param extra further settings for the server (the hosted embedder's among them), {@code null} values left out
     */
    V9World(String secret, String prefix, String nodeId, int dims, V8Fixture.Seed seed, Map<String, String> extra) throws Exception {
        fixture = new V8Fixture(secret);
        fake = new FakeEmbeddingsServer(dims, 32);
        Map<String, String> p = new LinkedHashMap<>();
        fixture.database((k, v) -> p.put(k, String.valueOf(v.get())), prefix, nodeId, seed);
        p.put("server.port", "0");
        p.put("suci.search.embed.hosted.base-url", fake.baseUrl());
        p.putAll(extra);
        String[] args = p.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
        app = new SpringApplicationBuilder(SuciApplication.class)
                .initializers(ctx -> ctx.getBeanFactory().registerSingleton("leakageV9NoTestBeans", new NoTestBeans())).run(args);
        search = app.getBean(LibrarySearch.class);
        ds = app.getBean(DataSource.class);
        base = "http://127.0.0.1:" + app.getEnvironment().getProperty("local.server.port");
    }

    /** Uploads a Markdown Edition through the HTTP API as {@code who} and returns its acquisition id (the Dock works on it after). */
    String upload(String who, String volume, String text) throws Exception {
        HttpRequest r = HttpRequest.newBuilder(URI.create(base + "/api/v1/acquisitions?volume=" + java.net.URLEncoder.encode(volume, StandardCharsets.UTF_8)
                + "&encrypt=false")).header("Authorization", fixture.bearer(who)).header("Content-Type", "text/markdown")
                .timeout(Duration.ofSeconds(60)).POST(HttpRequest.BodyPublishers.ofString(text, StandardCharsets.UTF_8)).build();
        HttpResponse<String> res = http.send(r, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (res.statusCode() != 201) {
            throw new IllegalStateException("an upload answered " + res.statusCode() + ": " + res.body());
        }
        JsonNode up = fixture.json.readTree(res.body());
        return up.path("acquisition").path("acquisitionId").asText();
    }

    /** How many rows a count gives. */
    long count(String sql) throws Exception {
        return Long.parseLong(V8Fixture.one(ds, sql));
    }

    /** The search as the API asks it, in the server's own process (LibrarySearch itself, the audit line and the query embedding included). */
    Map<String, Object> search(String who, JsonNode body) {
        return search.search(who, body, "API");
    }

    /** The answer without what differs between two worlds (ids, Call Numbers, instants): Volume names, passages, ranks, the model. */
    @SuppressWarnings("unchecked")
    static String comparable(Map<String, Object> answer) {
        StringBuilder b = new StringBuilder("model=" + answer.get("embedModel") + " partial=" + answer.get("meaningPartial") + "\n");
        for (Map<String, Object> h : (List<Map<String, Object>>) answer.get("hits")) {
            Map<String, Object> chunk = (Map<String, Object>) h.get("chunk");
            b.append(h.get("volumeName")).append(' ').append(chunk.get("ordinal")).append(' ').append(chunk.get("snippet")).append(' ').append(h.get("ranks"))
                    .append('\n');
        }
        return b.toString();
    }

    @Override
    public void close() throws Exception {
        try {
            SpringApplication.exit(app);
        } finally {
            fake.close();
            fixture.cleanUp();
        }
    }
}
