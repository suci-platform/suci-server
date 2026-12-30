// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.shelves;

import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.asof.AsOfScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.mcp.McpCatalog;
import com.ash.suci.mcp.McpShelves;
import com.ash.suci.mcp.SuciMcp;
import com.ash.suci.shelves.PgShelves;
import com.ash.suci.shelves.ShelfException;
import com.ash.suci.shelves.Viewer;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/** MCP's Shelf tools (S13 §5): the same doors as {@code /api/v1/shelves}, with its refusals in the same sentences. */
@Component
public class ShelfMcp implements McpShelves {

    private final PgShelves shelves;
    private final ShelfViewers viewers;
    private final AsOfScope asOf;

    public ShelfMcp(PgShelves shelves, ShelfViewers viewers, SuciMcp mcp, AsOfScope asOf) {
        this.asOf = asOf;
        this.shelves = shelves;
        this.viewers = viewers;
        mcp.addShelves(this);
    }

    @Override
    public Map<String, Object> list(String principal, String kind, String under, String cursor, int limit) {
        return call(() -> {
            PgShelves.ShelfPage page = shelves.list(viewers.viewer(principal), kind, under == null || under.isBlank() ? null : node(under), cursor, limit);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("shelves", page.shelves().stream().map(ShelfMcp::view).toList());
            out.put("cursor", page.cursor());
            return out;
        });
    }

    @Override
    public Map<String, Object> get(String principal, String shelf, String cursor, int limit, String validAt) {
        return call(() -> {
            Viewer v = viewers.viewer(principal);
            UUID id = id(shelf);
            Instant at = validAt == null || validAt.isBlank() ? null : Instant.parse(validAt.strip());
            if (at != null && at.isAfter(Instant.now())) {
                // S14 §5 (S11's rule): a reader sees the Editions already in effect
                throw new McpCatalog.Refused("validAt may not be later than now.");
            }
            // as of a valid time (known now), as the REST door: one of the reader's as-of places, and the members cut by the same helper
            Instant now = Instant.now();
            AsOfScope.Pair pair = AsOfScope.Pair.of(at, null, now);
            AsOfScope.Permit place;
            try {
                place = asOf.permit(principal, pair);
            } catch (SuciException e) {
                throw new McpCatalog.Refused(e.getMessage());
            }
            try (AsOfScope.Permit held = place) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("shelf", view(shelves.get(v, id)));
                PgShelves.MemberPage page = shelves.members(v, viewers.memberScope(v, pair), id, at, null, cursor, limit);
                out.put("members", page.members());
                out.put("cursor", page.cursor());
                return out;
            }
        });
    }

    @Override
    public Map<String, Object> studyTableAdd(String principal, String shelf, String name, List<String> members) {
        return call(() -> {
            Viewer v = viewers.viewer(principal);
            List<PgShelves.MemberSpec> specs = new ArrayList<>();
            members.forEach(m -> specs.add(new PgShelves.MemberSpec(node(m), "INCLUDE", null)));
            PgShelves.ShelfView table;
            if (shelf == null || shelf.isBlank()) {
                table = shelves.create(v, new PgShelves.Draft("STUDY_TABLE", null, name == null || name.isBlank() ? "Study Table" : name, null, "STATIC",
                        null, null));
            } else {
                table = shelves.get(v, id(shelf));
                // only Study Tables are filled by this tool, and only by their owner
                if (!table.kind().equals("STUDY_TABLE") || !table.owner().equals(principal)) {
                    throw new McpCatalog.Refused("study_table_add fills only your own Study Table.");
                }
            }
            try {
                shelves.addMembers(v, table.id(), specs);
            } catch (ShelfException e) {
                if (shelf == null || shelf.isBlank()) {
                    shelves.retire(v, table.id());         // nothing was added: leave no empty table behind
                }
                throw e;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("shelfId", table.id().toString());
            out.put("name", table.name());
            return out;
        });
    }

    private static Map<String, Object> view(PgShelves.ShelfView s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("shelfId", s.id().toString());
        m.put("kind", s.kind());
        m.put("name", s.name());
        m.put("description", s.description());
        m.put("mode", s.mode());
        m.put("state", s.state());
        m.put("home", s.home());
        m.put("expiresAt", s.expiresAt() == null ? null : s.expiresAt().toString());
        return m;
    }

    private static UUID id(String shelf) {
        try {
            return UUID.fromString(shelf.strip());
        } catch (IllegalArgumentException e) {
            throw new McpCatalog.Refused("There is no shelf " + shelf + ".");
        }
    }

    private static CallNumber node(String text) {
        try {
            return CallNumber.parse(text);
        } catch (IllegalArgumentException e) {
            throw new McpCatalog.Refused("That is not a Call Number: " + text);
        }
    }

    private static <T> T call(Supplier<T> work) {
        try {
            return work.get();
        } catch (ShelfException e) {
            throw new McpCatalog.Refused(e.getMessage());
        } catch (DateTimeParseException e) {
            throw new McpCatalog.Refused("validAt is an ISO-8601 time such as 2026-06-30T00:00:00Z.");
        }
    }
}
