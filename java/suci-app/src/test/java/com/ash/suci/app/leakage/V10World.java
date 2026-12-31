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
import java.util.Map;
import java.util.Queue;
import javax.sql.DataSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * One world of a leakage v10 two-world timing probe: its own database (made by {@link V8Fixture}, dropped at shutdown) and the real server
 * ({@link SuciApplication}) started on it on a free port, with the test sources' own beans kept out of its component scan
 * ({@link V9World.NoTestBeans}), the Dock idle (the worlds' Editions are written straight into the catalogue) and the diff and ripple workers
 * on. Two worlds run in one JVM on one machine, so the machine's load falls on both alike, and a difference the gate finds is the server's.
 * Requests go over HTTP on the loopback address, as a client's would.
 */
final class V10World implements AutoCloseable {

    /** An HTTP answer: status and body. */
    record Answer(int status, String body) {
    }

    final V8Fixture fixture;
    final ConfigurableApplicationContext app;
    final DataSource ds;
    final String base;
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();

    V10World(String secret, String prefix, String nodeId, V8Fixture.Seed seed) throws Exception {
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
        p.put("suci.identity.seed-admin", "false");               // no development system-admin: it would read every hidden dependent
        String[] args = p.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
        app = new SpringApplicationBuilder(SuciApplication.class)
                .initializers(ctx -> ctx.getBeanFactory().registerSingleton("leakageV10NoTestBeans", new V9World.NoTestBeans())).run(args);
        ds = app.getBean(DataSource.class);
        base = "http://127.0.0.1:" + app.getEnvironment().getProperty("local.server.port");
    }

    /** A GET as {@code who}. */
    Answer get(String who, String path) {
        HttpRequest r = HttpRequest.newBuilder(URI.create(base + path)).header("Authorization", fixture.bearer(who)).timeout(Duration.ofSeconds(60)).GET().build();
        try {
            HttpResponse<String> res = http.send(r, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Answer(res.statusCode(), res.body());
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    /**
     * One timed GET as {@code who}; after the clock stops its status must be {@code status} and its body, normalised
     * ({@link V10Bank#normalised}), {@code expected}: a difference is kept (at most five), never thrown, so the probe reports it whole.
     */
    V7Timing.Call timed(String who, String path, int status, String expected, Queue<String> differ) {
        return () -> {
            HttpRequest r = HttpRequest.newBuilder(URI.create(base + path)).header("Authorization", fixture.bearer(who)).timeout(Duration.ofSeconds(60)).GET().build();
            long t = System.nanoTime();
            HttpResponse<String> res = http.send(r, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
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
