// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.mcp;

import java.util.List;
import java.util.Map;

/**
 * What the MCP tools ask of the Library, always as one principal (the Library Card the agent presented): the server answers exactly what
 * that card may see, as the REST API does. An Edition the card may not see is "not found", never "forbidden".
 */
public interface McpCatalog {

    /** One Edition found. */
    record Hit(String edition, String cardId, String volume, String volumeName, int version, String title, String publishedAt,
            String classification, List<Map<String, Object>> matches) {
    }

    /** An Edition, opened after every check (signature, manifest, lake, hashes). {@code text}: null when the document is not text. */
    record Document(String edition, String cardId, String volume, int version, String title, String contentType, String fileName, long size,
            String publishedAt, String classification, String sha256, String signingKey, String verdict, String text, boolean truncated,
            List<Map<String, Object>> extracts) {
    }

    /** The agent sees a plain reason (a missing Edition, a bad argument), never a stack trace. */
    final class Refused extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public Refused(String message) {
            super(message);
        }
    }

    /**
     * @param validAt null for now, else what the caller, with today's card, could have found then (ISO-8601)
     * @param modes   null for all: any of lexical, vector, graph
     */
    List<Hit> search(String principal, String query, String under, int limit, String validAt, List<String> modes);

    /** {@code edition}: its name ({@code <Volume>@<n>}), a Volume (the Edition its reader sees now), or a card id. */
    Document get(String principal, String edition, int maxChars);
}
