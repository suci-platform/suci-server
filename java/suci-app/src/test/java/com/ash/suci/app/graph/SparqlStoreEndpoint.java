// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
 * A SPARQL 1.1 protocol store on loopback for the server tests that run the {@code sparql} plugin through the relay: the JDK's HTTP server
 * over Jena ARQ on an in-memory transactional dataset, answering as Fuseki does where the plugin depends on it (a query's {@code FROM} and
 * {@code FROM NAMED} make its dataset, {@code timeout} in seconds, one transaction per update request). Fuseki itself is certified in the
 * plugin's module; here it would bring a Jetty that Spring Boot's managed version overrides. {@link #ignoresFrom} plants the leak the plugin's
 * dataset probe must catch.
 */
final class SparqlStoreEndpoint implements AutoCloseable {

    final DatasetGraph dataset = DatasetGraphFactory.createTxnMem();
    /** The planted leak: the query's FROM and FROM NAMED are dropped and every graph the store holds answers. */
    volatile boolean ignoresFrom;
    /** Every query text the store was sent, in order, while {@link #recording} is on (leakage v7 reads what reached the store). */
    final java.util.Queue<String> received = new java.util.concurrent.ConcurrentLinkedQueue<>();
    volatile boolean recording;

    private final HttpServer server;
    private final ExecutorService pool = Executors.newFixedThreadPool(8);

    SparqlStoreEndpoint() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/ds/query", this::query);
        server.createContext("/ds/update", this::update);
        server.setExecutor(pool);
        server.start();
    }

    URI query() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/ds/query");
    }

    URI update() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/ds/update");
    }

    private void query(HttpExchange x) throws IOException {
        try (x) {
            String text = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (recording) {
                received.add(text);
            }
            Query q;
            try {
                q = QueryFactory.create(text);
            } catch (QueryParseException e) {
                send(x, 400, "text/plain", ("Parse error: " + e.getMessage()).getBytes(StandardCharsets.UTF_8));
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
            Long timeoutMs = timeoutMs(x);
            Query run = q;
            DatasetGraph on = dsg;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try {
                Txn.executeRead(dataset, () -> {
                    QueryExecBuilder b = QueryExec.dataset(on).query(run);
                    if (timeoutMs != null) {
                        b.timeout(timeoutMs, TimeUnit.MILLISECONDS);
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
            send(x, 500, "text/plain", "Server error".getBytes(StandardCharsets.UTF_8));
        }
    }

    private void update(HttpExchange x) throws IOException {
        try (x) {
            String text = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            try {
                Txn.executeWrite(dataset, () -> UpdateExec.dataset(dataset).update(text).execute());
            } catch (QueryParseException e) {
                send(x, 400, "text/plain", ("Parse error: " + e.getMessage()).getBytes(StandardCharsets.UTF_8));
                return;
            }
            send(x, 204, null, null);
        } catch (RuntimeException e) {
            send(x, 500, "text/plain", "Server error".getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Statements in {@code graph}, as the store holds them. */
    long count(String graph) {
        org.apache.jena.graph.Node any = org.apache.jena.graph.Node.ANY;
        return Txn.calculateRead(dataset, () -> org.apache.jena.atlas.iterator.Iter.count(
                dataset.find(org.apache.jena.graph.NodeFactory.createURI(graph), any, any, any)));
    }

    /** Statements anywhere in the store whose object is the literal {@code text}, or contains it. */
    long containing(String text) {
        org.apache.jena.graph.Node any = org.apache.jena.graph.Node.ANY;
        return Txn.calculateRead(dataset, () -> org.apache.jena.atlas.iterator.Iter.count(
                org.apache.jena.atlas.iterator.Iter.filter(dataset.find(any, any, any, any),
                        quad -> quad.getObject().isLiteral() && quad.getObject().getLiteralLexicalForm().contains(text))));
    }

    private static Long timeoutMs(HttpExchange x) {
        String q = x.getRequestURI().getRawQuery();
        for (String kv : q == null ? new String[0] : q.split("&")) {
            if (kv.startsWith("timeout=")) {
                return (long) (Double.parseDouble(kv.substring(8)) * 1000);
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
