// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.api.Bodies;
import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /api/v1/search}: the passages that best match a query, among those the caller may read: {@code {"query", "under", "validAt",
 * "knownAt", "limit", "perEdition"}} ({@link LibrarySearch}). A POST, so a query is in no access log.
 */
@RestController
public class SearchController {

    static final int MAX_BODY = 16 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final LibrarySearch search;
    private final Entitlements entitlements;

    public SearchController(LibrarySearch search, Entitlements entitlements) {
        this.search = search;
        this.entitlements = entitlements;
    }

    @PostMapping("/api/v1/search")
    public Map<String, Object> search(HttpServletRequest http, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        JsonNode body;
        try {
            body = JSON.readTree(Bodies.read(http, MAX_BODY, "A search"));
        } catch (IOException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "A search is a JSON object.");
        }
        return search.search(who, body, "API");
    }
}
