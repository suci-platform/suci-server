// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.shelves;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.shelves.PgShelves;
import com.ash.suci.shelves.ShelfVocabulary;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code shelf.rehome} and {@code shelf.publish}: a homed Shelf moves, or a Study Table becomes a homed Shelf. Approved by a second person
 * holding shelf.share over the new home. Payload {@code {"shelf", "scope"}}: scope is the new home.
 */
public final class ShelfMoveChange implements ChangeHandler {

    private final PgShelves shelves;
    private final boolean publish;

    ShelfMoveChange(PgShelves shelves, boolean publish) {
        this.shelves = shelves;
        this.publish = publish;
    }

    static String payload(UUID shelf, CallNumber home) {
        return ShelfShareChange.json(Map.of("shelf", shelf.toString(), "scope", home.toString()));
    }

    @Override
    public String kind() {
        return publish ? ShelfVocabulary.PUBLISH_CHANGE : ShelfVocabulary.REHOME_CHANGE;
    }

    @Override
    public String approvePermission() {
        return ShelfVocabulary.SHARE;
    }

    @Override
    public CallNumber scope(String payloadJson) {
        return CallNumber.parse(ShelfShareChange.read(payloadJson).path("scope").asText());
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        return Optional.empty();
    }

    @Override
    public Description describe(Connection c, String payloadJson) throws SQLException {
        JsonNode p = ShelfShareChange.read(payloadJson);
        PgShelves.Facts f = facts(c, p);
        CallNumber home = scope(payloadJson);
        Map<String, Object> before = new LinkedHashMap<>(), after = new LinkedHashMap<>();
        before.put("shelf", f.name());
        before.put("kind", f.kind());
        before.put("home", f.home() == null ? "" : f.home().toString());
        after.put("shelf", f.name());
        after.put("kind", "SHELF");
        after.put("home", home.toString());
        return new Description((publish ? "Publish the Study Table " + f.name() + " as a Shelf at " : "Re-home the Shelf " + f.name() + " to ") + home
                + "; its shares end.", ShelfShareChange.json(Map.of("before", before, "after", after)));
    }

    @Override
    public String basis(Connection c, String payloadJson) throws SQLException {
        return shelves.basis(c, UUID.fromString(ShelfShareChange.read(payloadJson).path("shelf").asText()));
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        JsonNode p = ShelfShareChange.read(payloadJson);
        PgShelves.Facts f = facts(c, p);
        if (f.kind().equals("STUDY_TABLE") != publish) {
            throw new IllegalStateException("This change does not fit the kind of shelf.");
        }
        shelves.applyMove(c, UUID.fromString(p.path("shelf").asText()), scope(payloadJson), ChangeHandler.applying(c).proposer(),
                ChangeHandler.applying(c).changeId());
    }

    private PgShelves.Facts facts(Connection c, JsonNode p) throws SQLException {
        PgShelves.Facts f = shelves.facts(c, UUID.fromString(p.path("shelf").asText()));
        if (f == null) {
            throw new IllegalArgumentException("there is no shelf " + p.path("shelf").asText() + ".");
        }
        return f;
    }
}
