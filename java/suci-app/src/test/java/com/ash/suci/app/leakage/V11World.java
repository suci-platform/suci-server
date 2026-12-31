// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import com.ash.suci.app.SuciApplication;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.TreeMap;
import javax.sql.DataSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * One world of a leakage v11 two-world probe (design §2, §7): its own database (made by {@link V8Fixture}, dropped at shutdown) and the real
 * server ({@link SuciApplication}) started on it on a free port, with the test sources' own beans kept out of its component scan
 * ({@link V9World.NoTestBeans}), the Dock idle (the worlds' Editions are written straight into the catalogue), the diff and ripple workers on,
 * and the S17 schedules short: the retention sweep and the DSAR search start within seconds and run every few. Two worlds run in one JVM on one
 * machine, so the machine's load falls on both alike. Requests go over HTTP on the loopback address, as a client's would; {@link #door()} is the
 * same calls as a {@link V11Doors.Door}, so {@link V11Bank}'s helpers build walls, matters and cases in a world as they do in MockMvc.
 */
final class V11World implements AutoCloseable {

    final V8Fixture fixture;
    final ConfigurableApplicationContext app;
    final DataSource ds;
    final String base;
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();

    V11World(String secret, String prefix, String nodeId, V8Fixture.Seed seed) throws Exception {
        this(secret, prefix, nodeId, seed, Map.of());
    }

    /** @param extra further settings for the server, which win over the defaults here */
    V11World(String secret, String prefix, String nodeId, V8Fixture.Seed seed, Map<String, String> extra) throws Exception {
        fixture = new V8Fixture(secret);
        Map<String, String> p = new LinkedHashMap<>();
        fixture.database((k, v) -> p.put(k, String.valueOf(v.get())), prefix, nodeId, seed);
        p.put("server.port", "0");
        p.put("suci.dock.workers", "0");
        p.put("suci.search.embed.models-dir", fixture.home.resolve("no-models").toString());
        p.put("suci.diff.follow-millis", "200");
        p.put("suci.diff.compute-millis", "200");
        p.put("suci.ripple.match-millis", "200");
        p.put("suci.ripple.run-millis", "200");
        // the S17 schedules short (design §1): the sweep and the DSAR search start at once and run often
        p.put("suci.retention.sweep-first-seconds", "2");
        p.put("suci.retention.sweep-minutes", "1");
        p.put("suci.dsar.search-first-seconds", "2");
        p.put("suci.dsar.search-seconds", "2");
        p.putAll(extra);
        String[] args = p.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
        app = new SpringApplicationBuilder(SuciApplication.class)
                .initializers(ctx -> ctx.getBeanFactory().registerSingleton("leakageV11NoTestBeans", new V9World.NoTestBeans())).run(args);
        ds = app.getBean(DataSource.class);
        base = "http://127.0.0.1:" + app.getEnvironment().getProperty("local.server.port");
    }

    /** A request as {@code who}: method, path (with its query, already encoded), and a body of its content type, or none. */
    V11Doors.Reply send(String who, V11Doors.Request q) {
        HttpRequest.Builder r = HttpRequest.newBuilder(URI.create(base + q.path())).header("Authorization", fixture.bearer(who)).timeout(Duration.ofSeconds(120));
        if (q.body() == null) {
            r.method(q.method(), HttpRequest.BodyPublishers.noBody());
        } else {
            r.header("Content-Type", q.contentType()).method(q.method(), HttpRequest.BodyPublishers.ofString(q.body(), StandardCharsets.UTF_8));
        }
        q.headers().forEach(r::header);
        try {
            HttpResponse<String> res = http.send(r.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            headers.putAll(res.headers().map());
            return V11Doors.Reply.of(res.statusCode(), headers, res.body());
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    V11Doors.Reply get(String who, String path) {
        return send(who, V11Doors.Request.get(path));
    }

    V11Doors.Reply post(String who, String path, String json) {
        return send(who, V11Doors.Request.post(path, json));
    }

    /** This world's calls as a door for {@link V11Bank}. */
    V11Doors.Door door() {
        return this::send;
    }

    /**
     * One timed GET as {@code who}; after the clock stops its status must be {@code status} and its body, normalised
     * ({@link V10Bank#normalised}), {@code expected}: a difference is kept (at most five), never thrown, so the probe reports it whole.
     */
    V7Timing.Call timed(String who, String path, int status, String expected, Queue<String> differ) {
        return timedSend(who, "GET", path, null, status, expected, differ);
    }

    /** {@link #timed} for a POST with a JSON body (a search). */
    V7Timing.Call timedPost(String who, String path, String json, int status, String expected, Queue<String> differ) {
        return timedSend(who, "POST", path, json, status, expected, differ);
    }

    private V7Timing.Call timedSend(String who, String method, String path, String json, int status, String expected, Queue<String> differ) {
        return () -> {
            HttpRequest.Builder r = HttpRequest.newBuilder(URI.create(base + path)).header("Authorization", fixture.bearer(who)).timeout(Duration.ofSeconds(60));
            if (json == null) {
                r.method(method, HttpRequest.BodyPublishers.noBody());
            } else {
                r.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
            }
            HttpRequest req = r.build();
            long t = System.nanoTime();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long d = System.nanoTime() - t;
            if (res.statusCode() != status) {
                throw new IllegalStateException("a timed call answered " + res.statusCode() + ", not " + status);
            }
            String seen = V10Bank.normalised(res.body());
            if (!seen.equals(expected) && differ.size() < 5) {
                differ.add(seen);
            }
            return d;
        };
    }

    long count(String sql) throws Exception {
        return V10Bank.count(ds, sql);
    }

    @Override
    public void close() throws Exception {
        try {
            SpringApplication.exit(app);
        } finally {
            fixture.cleanUp();
        }
    }
}
