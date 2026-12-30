// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.hosted;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ProxySelector;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * The one place in the server that opens a connection off the host (S15 §5): every request of the hosted embedder and of the hosted language-model
 * adapters goes through here, so one class is reviewed and tested for the rules below. The JDK's {@code java.net.http.HttpClient}, no native
 * code, no dependency, the same on Linux and Windows.
 *
 * <ul>
 * <li>{@code https} with TLS 1.2 or later; the JDK's trust store plus {@link HostedSettings#caFile()}; the client certificate when one is set.</li>
 * <li>Plain {@code http} only when every address the host resolves to {@code isLoopbackAddress()} (a name such as {@code localhost} is not taken on
 * its word, review L10); anything else is {@link HostedException.Kind#CONFIG} at {@link #open}.</li>
 * <li>Redirects are never followed: a 3xx is {@link HostedException.Kind#REFUSED} and nothing is sent to the address it names.</li>
 * <li>No proxy unless {@link HostedSettings#proxy()} names one (never the system's default selector, never {@code http.proxyHost}).</li>
 * <li>The key goes in {@link HostedSettings#authHeader()} and nowhere else; a protocol's own headers can never replace it, and no user, session or
 * principal identifier is ever sent.</li>
 * <li>A body is read only from a 2xx answer, and at most {@link #MAX_BODY} bytes of it. Any other answer's body is discarded unread and never
 * stored or shown: the exception carries the status, the provider's {@code Retry-After} and Sūci's one sentence ({@link HostedException#kindOf}).
 * No exception's message carries the endpoint's path, a header or a transport's own text (that stays the cause, for a debug log).</li>
 * </ul>
 *
 * <p>Thread-safe once open: one instance serves every caller of its endpoint. Every field is final and set in {@link #open}; the JDK client is safe
 * to share. No shared mutable state.
 */
public final class HostedHttp implements AutoCloseable {

    /** A 2xx answer: its status and its body, as UTF-8 text. */
    public record Response(int status, String body) {
    }

    /** The largest answer read: far above an embedding batch of 256 vectors of 2,000 numbers, far below what would hurt the heap. */
    public static final int MAX_BODY = 64 * 1024 * 1024;

    /** Headers a protocol may not set through {@link #post}: the JDK's, HTTP's, the two this class sets, and any that names a person or a route. */
    private static final Set<String> OWNED = Set.of("host", "connection", "content-length", "content-type", "expect", "upgrade", "accept",
            "transfer-encoding", "te", "trailer", "via", "proxy-authorization", "authorization", "cookie", "user-agent", "forwarded", "x-forwarded-for");

    private final HostedSettings settings;
    private final HttpClient client;
    private final String authValue;

    private HostedHttp(HostedSettings settings, HttpClient client) {
        this.settings = settings;
        this.client = client;
        this.authValue = settings.authValue();
    }

    /**
     * Opens the client for one endpoint: reads the CA and client certificate files and builds the TLS context, so that a file that cannot be used
     * stops the caller at start ({@link HostedException.Kind#CONFIG}, one sentence naming the setting) instead of at the first request. Plain
     * {@code http} is checked here against the addresses its host resolves to. Nothing is sent.
     *
     * @param connectTimeout how long a connection may take to open (the query path's is short: design §4)
     */
    public static HostedHttp open(HostedSettings settings, Duration connectTimeout) throws HostedException {
        Objects.requireNonNull(settings, "settings");
        Objects.requireNonNull(connectTimeout, "connectTimeout");
        boolean plain = "http".equalsIgnoreCase(settings.endpoint().getScheme());
        if (plain) {
            requireLoopback(settings.endpoint().getHost());
        }
        HttpClient.Builder b = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(connectTimeout)
                .version(plain ? HttpClient.Version.HTTP_1_1 : HttpClient.Version.HTTP_2)
                .proxy(settings.proxy() == null ? HttpClient.Builder.NO_PROXY : ProxySelector.of(settings.proxy()));
        if (!plain) {
            SSLParameters p = new SSLParameters();
            p.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
            b.sslContext(tls(settings)).sslParameters(p);
        }
        return new HostedHttp(settings, b.build());
    }

    /**
     * POSTs one JSON body to {@link HostedSettings#endpoint()}, with {@code Content-Type} and {@code Accept} {@code application/json}, the key's
     * header, and {@code headers} (a protocol's own, such as a pinned API version; never the key, never an identifier of a person).
     *
     * @param timeout the whole request's deadline, the answer's body included
     * @return the 2xx answer
     * @throws HostedException for anything else; never carrying the answer's body
     * @throws IllegalArgumentException for a header a protocol may not set (a programming error)
     */
    public Response post(String json, Map<String, String> headers, Duration timeout) throws HostedException {
        Objects.requireNonNull(json, "json");
        Objects.requireNonNull(timeout, "timeout");
        HttpRequest.Builder r = HttpRequest.newBuilder(settings.endpoint())
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
        for (Map.Entry<String, String> h : headers.entrySet()) {
            String name = h.getKey(), value = h.getValue();
            if (name == null || !name.matches("[A-Za-z0-9][A-Za-z0-9-]{0,63}") || OWNED.contains(name.toLowerCase(Locale.ROOT))
                    || name.equalsIgnoreCase(settings.authHeader()) || value == null || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
                throw new IllegalArgumentException("A protocol may not set the header " + name + ".");
            }
            r.header(name, value);
        }
        if (authValue != null) {
            r.header(settings.authHeader(), authValue);
        }
        CompletableFuture<HttpResponse<byte[]>> sent = client.sendAsync(r.build(), HostedHttp::onlySuccess);
        HttpResponse<byte[]> answer;
        try {
            answer = sent.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            sent.cancel(true);
            throw new HostedException(HostedException.Kind.TIMEOUT, 0, null, "The hosted endpoint at " + host() + " gave no answer in time.");
        } catch (InterruptedException e) {
            sent.cancel(true);
            Thread.currentThread().interrupt();
            throw new HostedException(HostedException.Kind.UNAVAILABLE, 0, null, "The request to the hosted endpoint at " + host() + " was interrupted.");
        } catch (ExecutionException e) {
            throw transport(e.getCause() == null ? e : e.getCause());
        } catch (CancellationException e) {
            throw transport(e);
        }
        int status = answer.statusCode();
        if (status / 100 == 2) {
            return new Response(status, new String(answer.body(), StandardCharsets.UTF_8));
        }
        Duration retry = HostedException.retryAfter(answer.headers().firstValue("Retry-After").orElse(null), Instant.now());
        HostedException.Kind kind = HostedException.kindOf(status);
        String at = "The hosted endpoint at " + host();
        String sentence = switch (kind) {
            case UNAUTHORIZED -> at + " refused the key (HTTP " + status + ").";
            case UNAVAILABLE -> at + " is busy or failing (HTTP " + status + ").";
            case TIMEOUT -> at + " timed out (HTTP " + status + ").";
            default -> status / 100 == 3 ? at + " answered with a redirect (HTTP " + status + "), which is never followed."
                    : at + " refused the request (HTTP " + status + ").";
        };
        throw new HostedException(kind, status, retry, sentence);
    }

    public HostedSettings settings() {
        return settings;
    }

    /** The endpoint's host, for audit records and status. */
    public String host() {
        return settings.host();
    }

    @Override
    public void close() {
        client.close();
    }

    /** Reads a 2xx body (up to {@link #MAX_BODY}); any other body is discarded as it arrives and never kept. */
    private static HttpResponse.BodySubscriber<byte[]> onlySuccess(HttpResponse.ResponseInfo info) {
        return info.statusCode() / 100 == 2 ? new Bounded(MAX_BODY) : HttpResponse.BodySubscribers.replacing(new byte[0]);
    }

    /** A transport failure as one sentence: the JDK's own text (which can name addresses and paths) is kept only as the cause. */
    private HostedException transport(Throwable e) {
        String at = "The hosted endpoint at " + host();
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof HttpConnectTimeoutException) {
                return new HostedException(HostedException.Kind.UNAVAILABLE, 0, null, at + " could not be reached in time.", e);
            }
            if (t instanceof HttpTimeoutException) {
                return new HostedException(HostedException.Kind.TIMEOUT, 0, null, at + " gave no answer in time.", e);
            }
            if (t instanceof Bounded.TooLarge) {
                return new HostedException(HostedException.Kind.REFUSED, 0, null, at + " answered with more than Sūci reads.", e);
            }
            if (t instanceof SSLException) {
                return new HostedException(HostedException.Kind.UNAVAILABLE, 0, null, "The TLS handshake with the hosted endpoint at " + host() + " failed.", e);
            }
        }
        return new HostedException(HostedException.Kind.UNAVAILABLE, 0, null, at + " could not be reached.", e);
    }

    /** Plain http goes only to this host: every address the name resolves to is a loopback address. */
    static void requireLoopback(String host) throws HostedException {
        String h = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        InetAddress[] all;
        try {
            all = InetAddress.getAllByName(h);
        } catch (UnknownHostException e) {
            throw new HostedException(HostedException.Kind.CONFIG, 0, null, "The hosted endpoint's host " + h + " does not resolve.");
        }
        for (InetAddress a : all) {
            if (!a.isLoopbackAddress()) {
                throw new HostedException(HostedException.Kind.CONFIG, 0, null, "The hosted endpoint uses plain http to " + h
                        + ", which resolves to an address that is not this host; only https may leave it.");
            }
        }
    }

    /** The JDK's trust anchors plus the CA file's certificates, and the client certificate when one is set. */
    private static SSLContext tls(HostedSettings s) throws HostedException {
        try {
            TrustManager[] trust = null;                                           // null: the JDK's own trust store
            if (s.caFile() != null) {
                KeyStore anchors = KeyStore.getInstance("PKCS12");
                anchors.load(null, null);
                int n = 0;
                for (X509Certificate c : jdkAnchors()) {
                    anchors.setCertificateEntry("jdk-" + n++, c);
                }
                for (X509Certificate c : certificates(s.caFile(), HostedSettings.CA_FILE)) {
                    anchors.setCertificateEntry("ca-" + n++, c);
                }
                TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                tmf.init(anchors);
                trust = tmf.getTrustManagers();
            }
            KeyManager[] keys = null;
            if (s.clientCertFile() != null) {
                List<X509Certificate> chain = certificates(s.clientCertFile(), HostedSettings.CLIENT_CERT_FILE);
                PrivateKey key = privateKey(s.clientKeyFile());
                char[] none = new char[0];
                KeyStore ks = KeyStore.getInstance("PKCS12");
                ks.load(null, null);
                ks.setKeyEntry("client", key, none, chain.toArray(new Certificate[0]));
                KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                kmf.init(ks, none);
                keys = kmf.getKeyManagers();
            }
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(keys, trust, null);
            return ctx;
        } catch (GeneralSecurityException | IOException e) {
            throw new HostedException(HostedException.Kind.CONFIG, 0, null, "The TLS settings of the hosted endpoint at " + s.host()
                    + " cannot be used (ca-file, client-cert-file and client-key-file are PEM files, the key PKCS#8).", e);
        }
    }

    private static List<X509Certificate> jdkAnchors() throws GeneralSecurityException {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init((KeyStore) null);
        List<X509Certificate> out = new ArrayList<>();
        for (TrustManager t : tmf.getTrustManagers()) {
            if (t instanceof X509TrustManager x) {
                out.addAll(List.of(x.getAcceptedIssuers()));
            }
        }
        return out;
    }

    private static List<X509Certificate> certificates(Path file, String setting) throws HostedException, GeneralSecurityException {
        List<X509Certificate> out = new ArrayList<>();
        try (InputStream in = Files.newInputStream(file)) {
            for (Certificate c : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                out.add((X509Certificate) c);
            }
        } catch (IOException e) {
            throw new HostedException(HostedException.Kind.CONFIG, 0, null, "The hosted endpoint's " + setting + " cannot be read.", e);
        }
        if (out.isEmpty()) {
            throw new HostedException(HostedException.Kind.CONFIG, 0, null, "The hosted endpoint's " + setting + " holds no certificate.");
        }
        return out;
    }

    /** A PKCS#8 PEM key ({@code BEGIN PRIVATE KEY}) of any algorithm the JDK knows for TLS. */
    private static PrivateKey privateKey(Path file) throws HostedException {
        String text;
        try {
            text = Files.readString(file, StandardCharsets.US_ASCII);
        } catch (IOException e) {
            throw new HostedException(HostedException.Kind.CONFIG, 0, null, "The hosted endpoint's client-key-file cannot be read.", e);
        }
        String begin = "-----BEGIN PRIVATE KEY-----", end = "-----END PRIVATE KEY-----";
        int from = text.indexOf(begin), to = text.indexOf(end);
        if (from < 0 || to < from) {
            throw new HostedException(HostedException.Kind.CONFIG, 0, null, "The hosted endpoint's client-key-file is not a PKCS#8 PEM key (BEGIN PRIVATE KEY).");
        }
        byte[] der;
        try {
            der = Base64.getMimeDecoder().decode(text.substring(from + begin.length(), to));
        } catch (IllegalArgumentException e) {
            throw new HostedException(HostedException.Kind.CONFIG, 0, null, "The hosted endpoint's client-key-file is not valid base64.");
        }
        for (String alg : List.of("RSA", "EC", "EdDSA", "RSASSA-PSS")) {
            try {
                return KeyFactory.getInstance(alg).generatePrivate(new PKCS8EncodedKeySpec(der));
            } catch (GeneralSecurityException e) {
                // the next algorithm
            }
        }
        throw new HostedException(HostedException.Kind.CONFIG, 0, null, "The hosted endpoint's client-key-file holds a key of no algorithm TLS can use.");
    }

    /** A body read whole into memory, refused past a limit (the subscription is cancelled; nothing more is read). */
    static final class Bounded implements HttpResponse.BodySubscriber<byte[]> {

        /** The answer was longer than the limit. */
        static final class TooLarge extends IOException {
            private static final long serialVersionUID = 1L;

            TooLarge() {
                super("the answer is longer than the limit");
            }
        }

        private final int limit;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> done = new CompletableFuture<>();
        // Flow's rule: onSubscribe and every onNext are signalled one after another, each happening-before the next, so no lock is needed
        private Flow.Subscription subscription;
        private boolean over;

        Bounded(int limit) {
            this.limit = limit;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return done;
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            s.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (over) {
                return;
            }
            for (ByteBuffer b : items) {
                if ((long) bytes.size() + b.remaining() > limit) {
                    over = true;
                    subscription.cancel();
                    done.completeExceptionally(new TooLarge());
                    return;
                }
                byte[] a = new byte[b.remaining()];
                b.get(a);
                bytes.writeBytes(a);
            }
        }

        @Override
        public void onError(Throwable t) {
            done.completeExceptionally(t);
        }

        @Override
        public void onComplete() {
            done.complete(bytes.toByteArray());
        }
    }
}
