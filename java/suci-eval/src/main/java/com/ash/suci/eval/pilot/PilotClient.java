// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.pilot;

import com.ash.suci.core.identity.Tokens;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The server over HTTP as the console reaches it: a service token proves a password at sign-in, then a user token carries each request. The kit
 * holds the token secret because it wrote the settings. Nothing here logs a body, since bodies can hold passwords.
 */
public final class PilotClient {

    /** One answer; {@code body} is a missing node when the answer was not JSON. */
    public record Reply(int status, JsonNode body, String text) {

        public boolean ok() {
            return status >= 200 && status < 300;
        }

        /** The one-sentence refusal, or the status. */
        public String why() {
            String d = body.path("detail").asText("");
            return d.isBlank() ? "the server answered " + status : status + ": " + d;
        }

        /** The body of a success; otherwise a failure naming what was refused. */
        public JsonNode need(String what) {
            if (!ok()) {
                throw new IllegalStateException(what + " was refused (" + why() + ")");
            }
            return body;
        }
    }

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final String base;
    private final byte[] secret;

    public PilotClient(String base, String tokenSecret) {
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        this.secret = tokenSecret.getBytes(StandardCharsets.UTF_8);
    }

    public static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private String token(String who) {
        return Tokens.mint(who, List.of(), Instant.now().plusSeconds(300), secret);
    }

    /** Verifies the password as the console does, so a sign-in that no longer works fails here and not at the first read. */
    public void signIn(String who, String password) {
        String service = Tokens.mint("console", List.of("service"), Instant.now().plusSeconds(60), secret);
        Reply r = send("POST", "/api/v1/auth/login", service, "application/json", json(Map.of("username", who, "password", password)), Map.of());
        if (!r.ok()) {
            throw new IllegalStateException(who + " cannot sign in (" + r.why() + ")");
        }
    }

    public Reply get(String who, String path) {
        return send("GET", path, token(who), null, null, Map.of());
    }

    public Reply post(String who, String path, Object body) {
        return send("POST", path, token(who), "application/json", body == null ? "{}".getBytes(StandardCharsets.UTF_8) : json(body), Map.of());
    }

    public Reply put(String who, String path, Object body) {
        return send("PUT", path, token(who), "application/json", json(body), Map.of());
    }

    public Reply upload(String who, String path, String contentType, byte[] body, Map<String, String> headers) {
        return send("POST", path, token(who), contentType, body, headers);
    }

    private static byte[] json(Object body) {
        try {
            return PilotHome.JSON.writeValueAsBytes(body);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private Reply send(String method, String path, String bearer, String type, byte[] body, Map<String, String> headers) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofMinutes(5))
                .header("Authorization", "Bearer " + bearer)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        if (type != null) {
            b.header("Content-Type", type);
        }
        headers.forEach(b::header);
        try {
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            String text = r.body() == null ? "" : r.body();
            JsonNode n = text.startsWith("{") || text.startsWith("[") ? PilotHome.JSON.readTree(text) : PilotHome.JSON.missingNode();
            return new Reply(r.statusCode(), n, text);
        } catch (IOException e) {
            throw new IllegalStateException("the server at " + base + " cannot be reached (" + e.getClass().getSimpleName() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted");
        }
    }
}
