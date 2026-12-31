// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

import com.ash.suci.app.security.Principal;
import com.ash.suci.persistence.PgIdempotency;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

/**
 * Safe retries and read-your-writes for the API (cluster thread, Sprint 5).
 * <ul>
 * <li>A write ({@code POST}, {@code PUT}, {@code PATCH}, {@code DELETE}) with an {@code Idempotency-Key} header takes effect once, on
 * whichever node: a retry with the same key and the same request gets the first answer (with {@code Idempotent-Replayed: true}); the
 * same key with another request is refused (422); a retry while the first is still running is told to wait (409). Keys are kept a
 * day. A failure on the server's side (5xx) frees the key.</li>
 * <li>Every successful write answers with {@code Suci-Catalog-Position}; a read sent with {@code Suci-Min-Position} waits (up to two
 * seconds) until the node's database has reached it, so a person always sees their own writes, even from a read replica.</li>
 * </ul>
 */
@Component
@Order(20)
public class WritesFilter extends OncePerRequestFilter {

    public static final String KEY = "Idempotency-Key";
    public static final String REPLAYED = "Idempotent-Replayed";
    public static final String POSITION = "Suci-Catalog-Position";
    public static final String MIN_POSITION = "Suci-Min-Position";
    private static final Set<String> WRITES = Set.of("POST", "PUT", "PATCH", "DELETE");
    private static final ObjectMapper JSON = new ObjectMapper();
    /** Writes whose Idempotency-Key is matched on the path alone, never the body ({@link #hash}). */
    static final Set<String> PATH_ONLY = Set.of("POST /api/v1/dsar/cases");

    private final PgIdempotency store;
    private final long editionMaxBytes;

    public WritesFilter(PgIdempotency store, com.ash.suci.app.editions.EditionSettings editions) {
        this.store = store;
        this.editionMaxBytes = editions.maxBytes();
    }

    /**
     * The most a write's body may hold, so its buffering (to hash it) is bounded by what the endpoint itself accepts: an Edition upload
     * its configured size, any other write (JSON, an ontology bundle) 8 MiB.
     */
    long maxBody(HttpServletRequest req) {
        String path = req.getRequestURI();
        return path.equals("/api/v1/editions") || path.equals("/api/v1/acquisitions") ? editionMaxBytes
                : com.ash.suci.ontology.OntologyBundle.MAX_BYTES;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) {
        String path = req.getRequestURI();
        return !path.startsWith("/api/v1/") || path.startsWith("/api/v1/mcp") || path.startsWith("/api/v1/auth/") || path.startsWith("/api/v1/health");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        if (!WRITES.contains(req.getMethod())) {
            String min = req.getHeader(MIN_POSITION);
            if (min != null && !awaitPosition(min.strip(), res)) {
                return;
            }
            chain.doFilter(req, res);
            return;
        }
        String key = req.getHeader(KEY);
        Object p = req.getAttribute(Principal.ATTRIBUTE);
        String principal = p instanceof Principal pr ? pr.user() : null;
        ContentCachingResponseWrapper out = new ContentCachingResponseWrapper(res);
        if (key == null || principal == null) {
            chain.doFilter(req, out);
            finish(out);
            return;
        }
        if (key.isBlank() || key.length() > 200 || !key.chars().allMatch(ch -> ch > 32 && ch < 127)) {
            problem(res, 400, ErrorCode.BAD_REQUEST, "an Idempotency-Key is 1 to 200 visible characters");
            return;
        }
        long max = maxBody(req);
        Buffered body = Buffered.of(req, max);
        if (body == null) {
            problem(res, 413, ErrorCode.TOO_LARGE, "this request may hold up to " + max + " bytes");
            return;
        }
        PgIdempotency.Claim claim = store.claim(principal, key, hash(body));
        switch (claim.state()) {
            case OTHER_REQUEST -> {
                problem(res, 422, ErrorCode.BAD_REQUEST, "this Idempotency-Key was used for another request");
                return;
            }
            case IN_FLIGHT -> {
                res.setHeader("Retry-After", "1");
                problem(res, 409, ErrorCode.CONFLICT, "the request with this Idempotency-Key is still being processed; retry shortly");
                return;
            }
            case REPLAY -> {
                replay(claim, res);
                return;
            }
            case FIRST -> {
                // carry on below
            }
        }
        try {
            chain.doFilter(body, out);
        } catch (IOException | ServletException | RuntimeException e) {
            store.release(principal, key);
            throw e;
        }
        int status = out.getStatus();
        if (status >= 500) {
            store.release(principal, key);
        } else {
            ObjectNode kept = JSON.createObjectNode();
            kept.put("type", out.getContentType());
            kept.put("location", out.getHeader("Location"));
            kept.put("body", new String(out.getContentAsByteArray(), StandardCharsets.UTF_8));
            store.complete(principal, key, status, JSON.writeValueAsString(kept));
        }
        finish(out);
    }

    private void finish(ContentCachingResponseWrapper out) throws IOException {
        if (out.getStatus() < 400) {
            out.setHeader(POSITION, store.position());
        }
        out.copyBodyToResponse();
    }

    private void replay(PgIdempotency.Claim claim, HttpServletResponse res) throws IOException {
        JsonNode kept = JSON.readTree(claim.responseJson());
        res.setStatus(claim.status());
        res.setHeader(REPLAYED, "true");
        if (kept.hasNonNull("type")) {
            res.setContentType(kept.get("type").asText());
        }
        if (kept.hasNonNull("location")) {
            res.setHeader("Location", kept.get("location").asText());
        }
        res.setHeader(POSITION, store.position());
        res.getOutputStream().write(kept.path("body").asText("").getBytes(StandardCharsets.UTF_8));
    }

    private boolean awaitPosition(String position, HttpServletResponse res) throws IOException {
        if (!position.matches("[0-9A-Fa-f]{1,8}/[0-9A-Fa-f]{1,8}")) {
            problem(res, 400, ErrorCode.BAD_REQUEST, MIN_POSITION + " is a position as " + POSITION + " gave it, such as 0/16B3748");
            return false;
        }
        long until = System.nanoTime() + 2_000_000_000L;
        while (!store.reached(position)) {
            if (System.nanoTime() > until) {
                res.setHeader("Retry-After", "1");
                problem(res, 503, ErrorCode.UNAVAILABLE, "this node has not yet caught up with " + position + "; retry, or ask another node");
                return false;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    private static void problem(HttpServletResponse res, int status, ErrorCode code, String detail) throws IOException {
        res.setStatus(status);
        res.setContentType("application/problem+json");
        ObjectNode p = JSON.createObjectNode();
        p.put("status", status);
        p.put("code", code.code());
        p.put("detail", detail);
        res.getOutputStream().write(JSON.writeValueAsBytes(p));
    }

    /**
     * What a key is matched on: the method, path, query and content type, and the body, except for a write whose body names a person (a DSAR
     * case's names and identifiers, leakage v11 ruling 5), matched on the path alone so that no hash of the names is kept for a day.
     */
    static String hash(Buffered req) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            d.update((req.getMethod() + "\n" + req.getRequestURI() + "\n" + (req.getQueryString() == null ? "" : req.getQueryString()) + "\n"
                    + (req.getContentType() == null ? "" : req.getContentType()) + "\n").getBytes(StandardCharsets.UTF_8));
            if (!PATH_ONLY.contains(req.getMethod() + " " + req.getRequestURI())) {
                d.update(req.body);
            }
            return HexFormat.of().formatHex(d.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The request with its body read once, so it can be hashed and still be read by the handler. */
    static final class Buffered extends HttpServletRequestWrapper {
        final byte[] body;

        private Buffered(HttpServletRequest req, byte[] body) {
            super(req);
            this.body = body;
        }

        /** The request with its body read, or null when it holds more than {@code max} bytes (never more than that is read). */
        static Buffered of(HttpServletRequest req, long max) throws IOException {
            if (req.getContentLengthLong() > max) {
                return null;
            }
            byte[] body = req.getInputStream().readNBytes((int) Math.min(Integer.MAX_VALUE - 8, max + 1));
            return body.length > max ? null : new Buffered(req, body);
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public int read() {
                    return in.read();
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    return in.read(b, off, len);
                }

                @Override
                public boolean isFinished() {
                    return in.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException();
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }
}
