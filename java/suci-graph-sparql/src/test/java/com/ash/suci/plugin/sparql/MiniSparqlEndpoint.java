// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.jena.query.Query;
import org.apache.jena.query.QueryCancelledException;
import org.apache.jena.query.QueryFactory;
import org.apache.jena.query.QueryParseException;
import org.apache.jena.query.ResultSet;
import org.apache.jena.riot.ResultSetMgr;
import org.apache.jena.riot.resultset.ResultSetLang;
import org.apache.jena.sparql.core.DatasetDescription;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.apache.jena.sparql.core.DynamicDatasets;
import org.apache.jena.sparql.exec.QueryExec;
import org.apache.jena.sparql.exec.QueryExecBuilder;
import org.apache.jena.sparql.exec.UpdateExec;
import org.apache.jena.system.Txn;

/**
 * A SPARQL 1.1 protocol endpoint in this process, on loopback, for the plugin's tests where Fuseki is not on the class path: the JDK's
 * HTTP server over Jena ARQ on an in-memory transactional dataset. It answers as Fuseki does where the plugin depends on it: a query's
 * {@code FROM} and {@code FROM NAMED} make the dataset (and are then taken off the query, as Fuseki does), {@code timeout} (seconds) stops
 * a query with 503, an update runs in one write transaction, a request it cannot parse is 400 with the request quoted (so a test can show
 * the plugin never passes the store's words on).
 *
 * <p>Knobs for the leakage tests: credentials it requires, a delay before answering, and counts of the requests it got.
 */
final class MiniSparqlEndpoint implements Endpoint {

    final DatasetGraph dataset = DatasetGraphFactory.createTxnMem();
    final AtomicInteger queries = new AtomicInteger();
    final AtomicInteger updates = new AtomicInteger();
    final AtomicLong largestRequest = new AtomicLong();
    /** The Authorization header required, or null. */
    volatile String requiredAuthorization;
    /** Milliseconds to wait before answering a query, ignoring the timeout it is given (a store that does not honour the hint). */
    volatile long delayMs;
    /** Milliseconds to wait before applying an update (a slow store). */
    volatile long updateDelayMs;
    /** The planted leak: a store that drops a query's FROM and FROM NAMED and answers from every graph it holds. */
    volatile boolean ignoresFrom;
    /** The last query text received. */
    volatile String lastQuery;

    private final HttpServer server;
    private final ExecutorService pool = Executors.newFixedThreadPool(4);

    MiniSparqlEndpoint() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/ds/query", this::query);
        server.createContext("/ds/update", this::update);
        server.setExecutor(pool);
        server.start();
    }

    @Override
    public URI query() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/ds/query");
    }

    @Override
    public URI update() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/ds/update");
    }

    @Override
    public int requests() {
        return queries.get() + updates.get();
    }

    private void query(HttpExchange x) throws IOException {
        try (x) {
            String text = body(x);
            queries.incrementAndGet();
            lastQuery = text;
            if (!authorised(x)) {
                return;
            }
            long delay = delayMs;
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            Query q;
            try {
                q = QueryFactory.create(text);
            } catch (QueryParseException e) {
                send(x, 400, "text/plain", ("Parse error: " + e.getMessage() + "\n" + text).getBytes(StandardCharsets.UTF_8));
                return;
            }
            DatasetGraph dsg = dataset;
            if (q.hasDatasetDescription()) {
                DatasetDescription d = DatasetDescription.create(q);
                dsg = ignoresFrom ? dataset : DynamicDatasets.dynamicDataset(d, dataset, false);
                q = q.cloneQuery();
                q.getGraphURIs().clear();
                q.getNamedGraphURIs().clear();
            }
            Double timeout = timeout(x);
            Query run = q;
            DatasetGraph on = dsg;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try {
                Txn.executeRead(dataset, () -> {
                    QueryExecBuilder b = QueryExec.dataset(on).query(run);
                    if (timeout != null) {
                        b.timeout((long) (timeout * 1000), TimeUnit.MILLISECONDS);
                    }
                    try (QueryExec qe = b.build()) {
                        if (run.isAskType()) {
                            ResultSetMgr.write(out, qe.ask(), ResultSetLang.RS_JSON);
                        } else {
                            ResultSetMgr.write(out, ResultSet.adapt(qe.select()), ResultSetLang.RS_JSON);
                        }
                    }
                });
            } catch (QueryCancelledException e) {
                send(x, 503, "text/plain", "Query timed out".getBytes(StandardCharsets.UTF_8));
                return;
            }
            send(x, 200, "application/sparql-results+json", out.toByteArray());
        } catch (RuntimeException e) {
            send(x, 500, "text/plain", ("Server error: " + e).getBytes(StandardCharsets.UTF_8));
        }
    }

    private void update(HttpExchange x) throws IOException {
        try (x) {
            String text = body(x);
            updates.incrementAndGet();
            if (!authorised(x)) {
                return;
            }
            if (updateDelayMs > 0) {
                try {
                    Thread.sleep(updateDelayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            try {
                Txn.executeWrite(dataset, () -> UpdateExec.dataset(dataset).update(text).execute());
            } catch (QueryParseException e) {
                send(x, 400, "text/plain", ("Parse error: " + e.getMessage() + "\n" + text).getBytes(StandardCharsets.UTF_8));
                return;
            }
            send(x, 204, null, null);
        } catch (RuntimeException e) {
            send(x, 500, "text/plain", ("Server error: " + e).getBytes(StandardCharsets.UTF_8));
        }
    }

    private boolean authorised(HttpExchange x) throws IOException {
        String need = requiredAuthorization;
        if (need != null && !need.equals(x.getRequestHeaders().getFirst("Authorization"))) {
            send(x, 401, "text/plain", "Unauthorized".getBytes(StandardCharsets.UTF_8));
            return false;
        }
        return true;
    }

    private String body(HttpExchange x) throws IOException {
        byte[] b = x.getRequestBody().readAllBytes();
        largestRequest.accumulateAndGet(b.length, Math::max);
        if ("GET".equals(x.getRequestMethod())) {
            String q = x.getRequestURI().getRawQuery();
            for (String kv : q == null ? new String[0] : q.split("&")) {
                if (kv.startsWith("query=")) {
                    return URLDecoder.decode(kv.substring(6), StandardCharsets.UTF_8);
                }
            }
        }
        return new String(b, StandardCharsets.UTF_8);
    }

    private static Double timeout(HttpExchange x) {
        String q = x.getRequestURI().getRawQuery();
        for (String kv : q == null ? new String[0] : q.split("&")) {
            if (kv.startsWith("timeout=")) {
                return Double.parseDouble(kv.substring(8));
            }
        }
        return null;
    }

    private static void send(HttpExchange x, int status, String type, byte[] body) throws IOException {
        if (type != null) {
            x.getResponseHeaders().set("Content-Type", type);
        }
        x.sendResponseHeaders(status, body == null ? -1 : body.length);
        if (body != null) {
            try (OutputStream o = x.getResponseBody()) {
                o.write(body);
            }
        }
    }

    @Override
    public void close() {
        server.stop(0);
        pool.shutdownNow();
    }
}
