// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * The door table over MockMvc (the server tests): a request as a person with the fixture's bearer token, its status, headers and body as a
 * {@link V11Doors.Reply}. The path carries its query already encoded ({@link V11Doors#enc}), so it is handed to MockMvc as a URI and not
 * encoded again.
 */
final class V11Mvc implements V11Doors.Door {

    private final MockMvc mvc;
    private final V8Fixture fixture;

    V11Mvc(MockMvc mvc, V8Fixture fixture) {
        this.mvc = mvc;
        this.fixture = fixture;
    }

    @Override
    public V11Doors.Reply send(String who, V11Doors.Request q) {
        MockHttpServletRequestBuilder r = MockMvcRequestBuilders.request(HttpMethod.valueOf(q.method()), URI.create(q.path()))
                .header("Authorization", fixture.bearer(who));
        if (q.body() != null) {
            r.contentType(q.contentType()).content(q.body().getBytes(StandardCharsets.UTF_8));
        }
        q.headers().forEach((k, v) -> r.header(k, v));
        try {
            MockHttpServletResponse res = mvc.perform(r).andReturn().getResponse();
            Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (String name : res.getHeaderNames()) {
                headers.put(name, new ArrayList<>(res.getHeaders(name)));
            }
            if (res.getContentType() != null && !headers.containsKey("Content-Type")) {
                headers.put("Content-Type", List.of(res.getContentType()));
            }
            return V11Doors.Reply.of(res.getStatus(), headers, res.getContentAsString(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(q + " could not be asked: " + e, e);
        }
    }
}
