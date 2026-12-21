// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.mcp;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.editions.EditionService;
import com.ash.suci.app.security.Authority;
import com.ash.suci.core.CallNumber;
import com.ash.suci.mcp.McpCatalog;
import com.ash.suci.app.search.LibrarySearch;
import com.ash.suci.dock.extract.DocumentText;
import com.ash.suci.dock.extract.PdfText;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgCatalogSearch;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.persistence.PgEditions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The Library as the MCP tools see it: the same rules as the REST API (content.read at the Volume; only the Edition in effect, unless the
 * card may curate there; every Edition checked before it is served), and every call audited under the card's principal.
 */
public final class LibraryCatalog implements McpCatalog {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final LibrarySearch search;
    private final PgCatalogSearch names;
    private final EditionService editions;
    private final PgDock dock;
    private final Authority authority;
    private final PgAudit audit;
    private final DocumentText texts;

    public LibraryCatalog(LibrarySearch search, PgCatalogSearch names, EditionService editions, PgDock dock, Authority authority, PgAudit audit,
            DocumentText texts) {
        this.search = search;
        this.names = names;
        this.editions = editions;
        this.dock = dock;
        this.authority = authority;
        this.audit = audit;
        this.texts = texts;
    }

    @Override
    public List<Hit> search(String who, String query, String under, int limit, String validAt, List<String> modes) {
        if (query == null || query.codePoints().filter(Character::isLetterOrDigit).count() < 2) {
            throw new Refused("search with words of two letters or more");
        }
        ObjectNode body = JSON.createObjectNode().put("query", query).put("limit", LibrarySearch.MAX_LIMIT).put("perEdition", 3);
        if (under != null && !under.isBlank()) {
            body.put("under", under);
        }
        if (validAt != null && !validAt.isBlank()) {
            body.put("validAt", validAt);
        }
        if (modes != null && !modes.isEmpty()) {
            modes.forEach(body.putArray("modes")::add);
        }
        Map<String, Object> answer;
        try {
            answer = search.search(who, body, "MCP search_catalog");
        } catch (SuciException e) {
            throw new Refused(e.getMessage());
        }
        Map<String, Hit> out = new LinkedHashMap<>();                 // by Edition, in the order of its best passage
        for (JsonNode h : JSON.valueToTree(answer.get("hits"))) {
            String card = h.get("cardId").asText();
            if (!out.containsKey(card) && out.size() == limit) {
                continue;
            }
            JsonNode chunk = h.get("chunk");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", "PASSAGE");
            m.put("label", chunk.get("heading").asText());
            m.put("value", chunk.get("snippet").asText());
            m.put("span", chunk.get("span").asText());
            out.computeIfAbsent(card, k -> new Hit(h.get("edition").asText(), card, h.get("volume").asText(), h.get("volumeName").asText(),
                    h.get("version").asInt(), h.get("title").textValue(), h.get("publishedAt").asText(), h.get("classification").asText(),
                    new ArrayList<>())).matches().add(m);
        }
        return new ArrayList<>(out.values());
    }

    @Override
    public Document get(String who, String ref, int maxChars) {
        PgEditions.Card card = resolve(ref).orElseThrow(() -> new Refused("there is no such Edition: " + ref));
        if (!authority.holds(who, "content.read", card.volume())
                || (!editions.readerSees(card.cardId()) && !authority.holds(who, "content.curate", card.volume()))) {
            audit.record(who, "content.read", card.editionDn() + " via MCP", "DENIED", false);
            throw new Refused("there is no such Edition: " + ref);
        }
        EditionService.Opened opened;
        try {
            opened = editions.open(card);
        } catch (SuciException e) {
            audit.record(who, "content.read", card.editionDn() + " via MCP", "FAILED", false);
            if (e.errorCode() == ErrorCode.GONE) {
                throw new Refused(card.editionDn() + " was crypto-shredded: it can no longer be read by anyone");
            }
            if (e.errorCode() == ErrorCode.INTEGRITY) {
                throw new Refused(card.editionDn() + " failed its integrity checks and is not served; the bank has been told");
            }
            throw new Refused(e.getMessage());
        }
        boolean privileged = authority.rolesAt(who, card.volume()).contains("system-admin");
        audit.record(who, "content.read", card.editionDn() + " via MCP", "ALLOWED", privileged);
        String text = text(opened.content(), opened.contentType());
        boolean truncated = text != null && text.length() > maxChars;
        List<Map<String, Object>> extracts = new ArrayList<>();
        String title = null;
        for (PgDock.Extraction e : dock.extractions(card.cardId())) {
            Object v = value(e.valueJson());
            if ("FRONTMATTER".equals(e.kind()) && "title".equals(e.label()) && v instanceof String s) {
                title = s;
            }
            if (extracts.size() < 100) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("kind", e.kind());
                m.put("label", e.label());
                m.put("value", v);
                m.put("span", e.spanRef());
                extracts.add(m);
            }
        }
        return new Document(card.editionDn(), card.cardId().toString(), card.volume().toString(), card.version(), title, opened.contentType(),
                opened.fileName(), opened.content().length, card.committedAt().toString(), card.classification(), card.sha256(), card.signingKeyId(),
                "VERIFIED", truncated ? text.substring(0, maxChars) : text, truncated, extracts);
    }

    private Optional<PgEditions.Card> resolve(String ref) {
        try {
            return editions.card(UUID.fromString(ref));
        } catch (IllegalArgumentException notAnId) {
            // a name
        }
        if (ref.contains("@")) {
            return names.cardNamed(ref).flatMap(editions::card);
        }
        CallNumber volume;
        try {
            volume = CallNumber.parse(ref);
        } catch (IllegalArgumentException e) {
            throw new Refused("name an Edition as <Volume>@<n>, or a Volume by its Call Number: " + ref);
        }
        Optional<PgEditions.Volume> v = editions.store().volume(volume);
        if (v.isEmpty()) {
            return Optional.empty();
        }
        return editions.cards(v.get().nodeId()).stream().filter(c -> editions.readerSees(c.cardId())).findFirst();
    }

    /** The document's text, as every tier reads it; XML and a document with no type are shown too when they are UTF-8. */
    private String text(byte[] content, String contentType) {
        String t = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (!DocumentText.reads(contentType) && (t.isEmpty() || t.contains("json") || t.contains("yaml") || t.contains("xml") || t.contains("csv")
                || t.contains("markdown"))) {
            return DocumentText.utf8(content).orElse(null);
        }
        try {
            return texts.read(content, contentType).text();
        } catch (PdfText.Busy e) {
            throw new Refused(e.getMessage());
        }
    }

    private static Object value(String json) {
        try {
            return JSON.readValue(json, Object.class);
        } catch (java.io.IOException e) {
            return json;
        }
    }

    private static String clip(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }
}
