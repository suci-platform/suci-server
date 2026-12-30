// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import com.ash.suci.app.SuciApplication;
import com.ash.suci.app.search.FakeEmbeddingsServer;
import com.ash.suci.app.search.LibrarySearch;
import com.fasterxml.jackson.databind.JsonNode;
import com.ash.suci.app.search.EmbedderRegistry;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgChunks;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgVectors;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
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
    static final ObjectMapper JSON = new ObjectMapper();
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

    /** Checks the hosted model in use against its canary, so a first search finds it checked (leakage v9 review B1). */
    void check(PgVectors.Model model) {
        app.getBean(EmbedderRegistry.class).check(model);
    }

    /**
     * The whole answer but what differs between two worlds for no reason of the reader's: the instants it was asked at, the statistics' version
     * number (a counter of each database's own; the statistics themselves are compared through the ranks), and each hit's Edition id, card id and
     * publication instant. The worlds share their Call Numbers, so everything else, Volumes and passages and ranks and the model, must match.
     */
    static String comparable(Map<String, Object> answer) {
        JsonNode n = JSON.valueToTree(answer);
        if (n instanceof ObjectNode o) {
            o.remove(List.of("validAt", "knownAt", "statsVersion"));
            for (JsonNode h : o.path("hits")) {
                if (h instanceof ObjectNode hit) {
                    hit.remove(List.of("edition", "cardId", "publishedAt"));
                }
            }
        }
        return n.toString();
    }

    /** Whether an answer was searched by words alone (meaning skipped). */
    static boolean fellBack(Map<String, Object> answer) {
        return answer.get("embedModel") == null;
    }

    /**
     * One timed search as {@code who}; after the clock stops its answer is compared with {@code expected} (at most five differences kept) and a
     * fall back to words is counted instead.
     */
    V7Timing.Call timed(String who, Supplier<JsonNode> body, String expected, Queue<String> differ, AtomicInteger fallbacks) {
        return () -> {
            JsonNode b = body.get();
            long t = System.nanoTime();
            Map<String, Object> answer = search(who, b);
            long d = System.nanoTime() - t;
            if (fellBack(answer)) {
                fallbacks.incrementAndGet();
            } else {
                String seen = comparable(answer);
                if (!seen.equals(expected) && differ.size() < 5) {
                    differ.add(seen);
                }
            }
            return d;
        };
    }

    /** What the server sent its embedder for a query holding {@code query}: the last such input. */
    String sentFor(String query) {
        return fake.requests().reversed().stream().flatMap(r -> r.inputs().stream()).filter(i -> i.contains(query)).findFirst()
                .orElseThrow(() -> new AssertionError("the query was not sent to the embedder"));
    }

    /** A vector as PostgreSQL reads it. */
    static String pg(float[] v) {
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < v.length; i++) {
            b.append(i == 0 ? "" : ",").append(String.format(Locale.ROOT, "%.5f", v[i]));
        }
        return b.append(']').toString();
    }

    /**
     * A published Edition of a new Volume {@code name} under {@code stack}, written directly (as the Dock would have committed it, signed by the
     * test key), one passage a text, with vectors of {@code model} when given; search's copy is refreshed for it.
     */
    static void volume(DataSource ds, Connection c, CallNumber stack, String name, List<String> texts, String model, List<String> vectors) throws Exception {
        CallNumber cn = stack.child("cn", name);
        UUID vol = new PgDirectory(ds).add(cn, NodeType.VOLUME, name).id();
        UUID card;
        try (Statement st = c.createStatement(); var rs = st.executeQuery("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, "
                + "signature, signing_key_id, signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri, classification) VALUES ('" + vol
                + "', 1, 'v=1," + cn + "', repeat('a', 64), '\\x00', 'sk-test', '{}', 'NONE', 'delta', 's', 'urn:dn:" + cn + "@1', 'INTERNAL') RETURNING card_id::text")) {
            rs.next();
            card = UUID.fromString(rs.getString(1));
        }
        try (Statement st = c.createStatement()) {
            st.execute("INSERT INTO edition_events (card_id, kind, actor, at) VALUES ('" + card + "', 'PUBLISHED', 'test', clock_timestamp())");
        }
        List<PgChunks.Row> rows = new ArrayList<>();
        for (int i = 0; i < texts.size(); i++) {
            List<String> terms = List.of(texts.get(i).toLowerCase(Locale.ROOT).split(" "));
            rows.add(new PgChunks.Row(i, "TEXT", "en", "", "char=" + i + "," + (i + 1), terms.size(), "a".repeat(64), "1", texts.get(i), null, terms));
        }
        if (!PgChunks.write(c, card, rows, "1")) {
            throw new IllegalStateException("the passages of " + cn + " were not written");
        }
        if (vectors != null) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO chunk_vectors (chunk_id, model_id, embedding) SELECT chunk_id, ?, ?::halfvec "
                    + "FROM catalog_chunks WHERE card_id = ? AND ordinal = ?")) {
                for (int i = 0; i < vectors.size(); i++) {
                    ps.setString(1, model);
                    ps.setString(2, vectors.get(i));
                    ps.setObject(3, card);
                    ps.setInt(4, i);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }
        try (Statement st = c.createStatement()) {
            st.execute("SELECT chunk_index_refresh('" + vol + "')");
        }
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
