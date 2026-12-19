// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.mcp;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.editions.EditionService;
import com.ash.suci.app.security.Authority;
import com.ash.suci.core.CallNumber;
import com.ash.suci.mcp.McpCatalog;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgCatalogSearch;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.persistence.PgEditions;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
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
    private final PgCatalogSearch search;
    private final EditionService editions;
    private final PgDock dock;
    private final Authority authority;
    private final PgAudit audit;

    public LibraryCatalog(PgCatalogSearch search, EditionService editions, PgDock dock, Authority authority, PgAudit audit) {
        this.search = search;
        this.editions = editions;
        this.dock = dock;
        this.authority = authority;
        this.audit = audit;
    }

    @Override
    public List<Hit> search(String who, String query, String under, int limit) {
        CallNumber scope = null;
        if (under != null && !under.isBlank()) {
            try {
                scope = CallNumber.parse(under.strip());
            } catch (IllegalArgumentException e) {
                throw new Refused("under is a Call Number, such as ou=Risk,o=Bank: " + under);
            }
        }
        if (PgCatalogSearch.words(query).isEmpty()) {
            throw new Refused("search with words of two letters or more");
        }
        List<Hit> out = new ArrayList<>();
        for (PgCatalogSearch.Hit h : search.search(query, scope, Math.min(500, limit * 10))) {
            if (out.size() == limit) {
                break;
            }
            if (!authority.holds(who, "content.read", h.volume())) {
                continue;                                         // never said to exist
            }
            List<Map<String, Object>> matches = new ArrayList<>();
            for (PgCatalogSearch.Match m : h.matches()) {
                Map<String, Object> mm = new LinkedHashMap<>();
                mm.put("kind", m.kind());
                mm.put("label", m.label());
                mm.put("value", value(m.valueJson()));
                mm.put("span", m.spanRef());
                matches.add(mm);
            }
            out.add(new Hit(h.editionDn(), h.cardId().toString(), h.volume().toString(), h.volumeName(), h.version(), h.title(),
                    h.committedAt().toString(), h.classification(), matches));
        }
        audit.record(who, "catalog.search", "MCP search_catalog \"" + clip(query, 200) + "\"" + (scope == null ? "" : " under " + scope) + ": "
                + out.size() + " found", "ALLOWED", false);
        return out;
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
            return search.cardNamed(ref).flatMap(editions::card);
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

    /** The document as text, when it is text (UTF-8, read strictly). */
    static String text(byte[] content, String contentType) {
        String t = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        boolean texty = t.isEmpty() || t.startsWith("text/") || t.contains("json") || t.contains("yaml") || t.contains("xml") || t.contains("csv")
                || t.contains("markdown");
        if (!texty) {
            return null;
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException e) {
            return null;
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
