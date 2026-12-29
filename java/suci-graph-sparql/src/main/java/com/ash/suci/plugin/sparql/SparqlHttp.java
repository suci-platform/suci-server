// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import com.ash.suci.graph.spi.GraphException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * The SPARQL 1.1 protocol over the JDK's HTTP client: a query or an update is one POST ({@code application/sparql-query},
 * {@code application/sparql-update}), so its size is never limited by a URL. The time limit is enforced here, on the whole exchange, as well
 * as told to the store ({@code timeout-hint}); the answer is read only up to {@code max-response-bytes}.
 *
 * <p>What the store says when it fails is never passed on: its text may quote the query, and with it data. The caller gets one fixed
 * sentence, and the server log gets the status and an id, never the text. Credentials go only in the {@code Authorization} header and are
 * never logged. Thread-safe: the client is shared and immutable.
 */
final class SparqlHttp implements AutoCloseable {

    /** The exchange ran past its time limit. */
    static final class OutOfTime extends RuntimeException {
        OutOfTime() {
            super("The graph query took longer than its time limit.", null, false, false);
        }
    }

    private static final System.Logger LOG = System.getLogger(SparqlHttp.class.getName());
    /** How much longer than the limit the client waits for a store that was told the limit, so the store's own cut is seen first. */
    private static final Duration GRACE = Duration.ofMillis(250);

    private final SparqlSettings settings;
    private final HttpClient client;
    private final String authorization;

    SparqlHttp(SparqlSettings settings) {
        this.settings = settings;
        HttpClient.Builder b = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(settings.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER);
        if (settings.truststore() != null) {
            b.sslContext(trust(settings));
        }
        this.client = b.build();
        if (settings.bearerToken() != null) {
            authorization = "Bearer " + settings.bearerToken();
        } else if (settings.username() != null) {
            authorization = "Basic " + Base64.getEncoder().encodeToString((settings.username() + ":" + settings.password()).getBytes(StandardCharsets.UTF_8));
        } else {
            authorization = null;
        }
    }

    /** Runs a query; the answer's bytes. */
    byte[] query(String text, Duration limit) {
        URI uri = settings.queryEndpoint();
        if ("fuseki".equals(settings.timeoutHint())) {
            String hint = "timeout=" + String.format(Locale.ROOT, "%.3f", limit.toMillis() / 1000.0);
            uri = URI.create(uri + (uri.getRawQuery() == null ? "?" : "&") + hint);
        }
        return exchange(uri, "application/sparql-query", "application/sparql-results+json", text, limit, true);
    }

    /** Runs an update (all of it in the store's one transaction). */
    void update(String text, Duration limit) {
        exchange(settings.updateEndpoint(), "application/sparql-update", "*/*", text, limit, false);
    }

    private byte[] exchange(URI uri, String type, String accept, String text, Duration limit, boolean query) {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        HttpRequest.Builder rb = HttpRequest.newBuilder(uri).timeout(limit.plus(GRACE)).header("Content-Type", type + "; charset=UTF-8")
                .header("Accept", accept).header("User-Agent", "suci-graph-sparql").POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (authorization != null) {
            rb.header("Authorization", authorization);
        }
        long start = System.nanoTime();
        CompletableFuture<HttpResponse<byte[]>> f = client.sendAsync(rb.build(), info -> new Capped(settings.maxResponseBytes()));
        HttpResponse<byte[]> r;
        try {
            r = f.get(limit.plus(GRACE).toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            throw new OutOfTime();
        } catch (InterruptedException e) {
            f.cancel(true);
            Thread.currentThread().interrupt();
            throw new GraphException(GraphException.Kind.UNAVAILABLE, "The graph query was interrupted.");
        } catch (ExecutionException e) {
            throw failed(e.getCause(), query);
        }
        int status = r.statusCode();
        if (status / 100 == 2) {
            return r.body();
        }
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        // a store told the limit answers 503 (Fuseki) or 500 when it stops a query at it: near the limit, that is the time running out
        if ((status == 503 || status == 500 || status == 504) && tookMs >= limit.toMillis() * 9 / 10) {
            throw new OutOfTime();
        }
        String id = UUID.randomUUID().toString();
        LOG.log(System.Logger.Level.WARNING, "graph store " + (query ? "query" : "update") + " " + id + " answered HTTP " + status + " after " + tookMs
                + " ms (" + body.length + " bytes sent)");
        throw switch (status) {
            case 401, 403 -> new GraphException(GraphException.Kind.UNAVAILABLE, "The graph store refused Sūci's credentials; its id in the server log is "
                    + id + ".");
            case 413, 414, 431 -> new GraphException(GraphException.Kind.UNSUPPORTED, SparqlReader.TOO_MANY);
            case 400 -> new GraphException(GraphException.Kind.UNSUPPORTED, "The graph store could not run this " + (query ? "query" : "change")
                    + "; its id in the server log is " + id + ".");
            default -> new GraphException(GraphException.Kind.UNAVAILABLE, "The graph store failed; its id in the server log is " + id + ".");
        };
    }

    private static RuntimeException failed(Throwable failure, boolean query) {
        Throwable cause = failure;
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof HttpTimeoutException || t instanceof TooLarge) {
                cause = t;
                break;
            }
        }
        if (cause instanceof HttpTimeoutException) {
            return new OutOfTime();
        }
        if (cause instanceof TooLarge) {
            return new GraphException(GraphException.Kind.UNSUPPORTED, "The graph store's answer is larger than this server reads; ask for fewer rows.");
        }
        if (cause instanceof ConnectException || cause instanceof java.nio.channels.UnresolvedAddressException) {
            return new GraphException(GraphException.Kind.UNAVAILABLE, "The graph store cannot be reached.");
        }
        String id = UUID.randomUUID().toString();
        // the exception's class only: a message from the network layer can carry the address or, from TLS, certificate names
        LOG.log(System.Logger.Level.WARNING, "graph store " + (query ? "query" : "update") + " " + id + " failed: "
                + (cause == null ? "unknown" : cause.getClass().getName()));
        return new GraphException(GraphException.Kind.UNAVAILABLE, "The graph store failed; its id in the server log is " + id + ".");
    }

    private static SSLContext trust(SparqlSettings s) {
        try (InputStream in = Files.newInputStream(Path.of(s.truststore()))) {
            KeyStore ks = KeyStore.getInstance("PKCS12");
            ks.load(in, s.truststorePassword() == null ? null : s.truststorePassword().toCharArray());
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, tmf.getTrustManagers(), null);
            return ctx;
        } catch (IOException | GeneralSecurityException e) {
            throw new GraphException(GraphException.Kind.INVALID, "The sparql graph provider's truststore cannot be read.");
        }
    }

    /** Stops at once: a query still waiting on the store is abandoned, as its caller has been answered or is being shut down. */
    @Override
    public void close() {
        client.shutdownNow();
    }

    /** The answer is larger than {@code max-response-bytes}. */
    static final class TooLarge extends IOException {
        TooLarge() {
            super("the answer is too large", null);
        }
    }

    /** Collects the body, refusing it (and cancelling the exchange) past {@code max} bytes. */
    private static final class Capped implements HttpResponse.BodySubscriber<byte[]> {
        private final long max;
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        // touched only by the HTTP client's delivery, one signal at a time (Reactive Streams rule 1.3)
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        Capped(long max) {
            this.max = max;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            s.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            for (ByteBuffer b : items) {
                if (out.size() + (long) b.remaining() > max) {
                    subscription.cancel();
                    result.completeExceptionally(new TooLarge());
                    return;
                }
                byte[] chunk = new byte[b.remaining()];
                b.get(chunk);
                out.writeBytes(chunk);
            }
        }

        @Override
        public void onError(Throwable t) {
            result.completeExceptionally(t);
        }

        @Override
        public void onComplete() {
            result.complete(out.toByteArray());
        }
    }
}
