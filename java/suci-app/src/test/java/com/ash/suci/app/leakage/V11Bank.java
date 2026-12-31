// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgPeople;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * The bank of leakage v11 (design §2), its people and canaries, and the helpers that build walls, crossings, grants and matters <b>through the
 * server's own doors</b> (so through {@code PgWalls}, {@code PgCrossings}, {@code PgBreakGlass}, {@code PgMatters} and {@code PgAdminChanges}),
 * never by a bare INSERT that a trigger would also have accepted from a PROPOSED change (foundation B2). The directory, people, roles and the
 * Editions are seeded before the server starts, straight into the catalogue as v10 does (the Dock is not under test there); the classes that
 * destroy or review publish through the real Dock instead ({@link V8Fixture#publish}).
 *
 * <pre>
 * o=Bank                         LIBRARY
 *   ou=Markets                   WING
 *     ou=MR                      STACK
 *       cn=Limits                VOLUME  inside wall W1 (the wall is on the Volume)   @1 @2 published
 *       cn=Open                  VOLUME  not walled                                    @1 published
 *       cn=Nope                  never created: the missing thing on the same parent
 *     ou=Deals                   STACK   inside wall W2 (the wall is on the Stack)
 *       cn=Falcon                VOLUME                                                @1 published
 *     ou=Gone                    never created: the missing Stack on the same parent
 *   ou=Credit / ou=Pol / cn=Procedure     quotes Limits@1's figure; owner owen
 * </pre>
 */
final class V11Bank {

    static final String BANK = "o=Bank", MARKETS = "ou=Markets,o=Bank", MR = "ou=MR," + MARKETS, LIMITS = "cn=Limits," + MR, OPEN = "cn=Open," + MR,
            NOPE = "cn=Nope," + MR, DEALS = "ou=Deals," + MARKETS, FALCON = "cn=Falcon," + DEALS, GONE = "ou=Gone," + MARKETS,
            FALCON_GONE = "cn=Falcon," + GONE, NOPE_DEALS = "cn=Nope," + DEALS, CREDIT = "ou=Credit,o=Bank", POL = "ou=Pol," + CREDIT,
            PROCEDURE = "cn=Procedure," + POL;

    /** The wall family's canaries (design §2): found nowhere but in the walled Editions. */
    static final String WORD = "KESTRELWALL", DEAL_WORD = "KESTRELDEAL", TITLE = "Kestrel Limits Memorandum", DEAL_TITLE = "Kestrel Falcon Term Sheet",
            FIGURE = "12,345,678", FIGURE_STORED = "12345678", SUBJECT = "urn:desk:v11-wall", CONCEPT = "urn:concept:v11-wall",
            DEAL_SUBJECT = "urn:desk:v11-deal", REASON = "REASONKESTREL";
    /** The passages of the walled Volume: the second Edition adds a sentence. */
    static final String LIMITS_1 = WORD + " The Kestrel desk limit is EUR " + FIGURE + " at 99% over one day.",
            LIMITS_2 = WORD + " From March the Kestrel desk limit is EUR " + FIGURE + " and the stop is EUR 2,000,000.",
            FALCON_1 = DEAL_WORD + " The Falcon acquisition closes in June at a premium of 31 percent.",
            OPEN_1 = "The open desk limit is EUR 5,000,000 at 99% over one day.",
            PROCEDURE_1 = "The credit procedure follows the market risk limit of the desk.";

    /** Every person of §2 who is a USER. */
    static final List<String> USERS = List.of("rita", "cora", "adam", "sys", "nora", "ines", "ivan", "xavi", "walt", "coco", "coco2", "aud", "greg", "hana",
            "rex", "rex2", "kim", "piper", "piper2", "owen", "otto", "leaky", "wade");
    /** The agents: {@code bot} behind rita and ines (outside by intersection), {@code bot2} behind ines (inside), {@code gbot} behind greg. */
    static final List<String> AGENTS = List.of("bot", "bot2", "gbot");
    /** The group whose member is inside W1 and W2. */
    static final String GROUP = "rates-desk";

    /** What the seed made: the cards and the node ids. */
    record Seeded(UUID limits1, UUID limits2, UUID open1, UUID falcon1, UUID procedure1, Map<String, UUID> nodes) {

        UUID node(String call) {
            UUID id = nodes.get(call);
            if (id == null) {
                throw new IllegalStateException("no node " + call + " in the bank");
            }
            return id;
        }
    }

    private V11Bank() {
    }

    // ------------------------------------------------------------------------------------------------------------------------ the seed

    /**
     * Builds the bank on a fresh database: directory, signing key and key ring, people, roles, groups, agents, owners and the Editions of
     * §2. Run inside {@link V8Fixture#database}'s seed, before the server starts. {@code node} is the server's node id (the signing key's).
     */
    static Seeded bank(DataSource ds, String node) throws Exception {
        PgDirectory dir = new PgDirectory(ds);
        Map<String, UUID> nodes = new LinkedHashMap<>();
        nodes.put(BANK, dir.add(CallNumber.parse(BANK), NodeType.LIBRARY, "Bank").id());
        nodes.put(MARKETS, dir.add(CallNumber.parse(MARKETS), NodeType.WING, "Markets").id());
        nodes.put(MR, dir.add(CallNumber.parse(MR), NodeType.STACK, "MR").id());
        nodes.put(LIMITS, dir.add(CallNumber.parse(LIMITS), NodeType.VOLUME, "Limits").id());
        nodes.put(OPEN, dir.add(CallNumber.parse(OPEN), NodeType.VOLUME, "Open").id());
        nodes.put(DEALS, dir.add(CallNumber.parse(DEALS), NodeType.STACK, "Deals").id());
        nodes.put(FALCON, dir.add(CallNumber.parse(FALCON), NodeType.VOLUME, "Falcon").id());
        nodes.put(CREDIT, dir.add(CallNumber.parse(CREDIT), NodeType.WING, "Credit").id());
        nodes.put(POL, dir.add(CallNumber.parse(POL), NodeType.STACK, "Pol").id());
        nodes.put(PROCEDURE, dir.add(CallNumber.parse(PROCEDURE), NodeType.VOLUME, "Procedure").id());
        people(ds);
        UUID l1, l2, o1, f1, p1;
        try (Connection c = ds.getConnection()) {
            V10Bank.signingKey(c, node);
            V10Bank.exec(c, "INSERT INTO key_rings (ring_id, provider, master_ref, scope_path, created_by) VALUES ('r', 'LOCAL', 'k', 'Bank', 'test') "
                    + "ON CONFLICT DO NOTHING");
            l1 = edition(c, LIMITS, 1, TITLE, LIMITS_1, SUBJECT, CONCEPT, FIGURE_STORED, true);
            l2 = edition(c, LIMITS, 2, TITLE, LIMITS_2, SUBJECT, CONCEPT, FIGURE_STORED, true);
            o1 = edition(c, OPEN, 1, "Open Desk Limits", OPEN_1, "urn:desk:v11-open", V10Bank.VAR, "5000000", true);
            f1 = edition(c, FALCON, 1, DEAL_TITLE, FALCON_1, DEAL_SUBJECT, "urn:concept:v11-deal", "31", true);
            // Procedure quotes Limits@1's figure as a fact with no subject (a quoting document), and not in its text: the figure as written
            // stays a canary of the walled Volume; as stored it is shared with Procedure by design, so a probe never searches for it bare
            p1 = edition(c, PROCEDURE, 1, "Credit Procedure", PROCEDURE_1, null, CONCEPT, FIGURE_STORED, true);
            owner(c, nodes.get(PROCEDURE), "owen");
            owner(c, nodes.get(LIMITS), "otto");
            V10Bank.grantsRecordedWhenValid(c);
        }
        return new Seeded(l1, l2, o1, f1, p1, nodes);
    }

    /**
     * The people of §2. Roles at the installation (the empty path) for the records roles, which approve and review anywhere; node roles at
     * their node. {@code nora} holds a role the seed makes with every permission that is not {@code CONTENT} (and not {@code scim.provision},
     * which stands alone by the schema), at the installation and at the Bank.
     */
    static void people(DataSource ds) throws Exception {
        PgAccessControl ac = new PgAccessControl(ds);
        for (String p : USERS) {
            ac.addPrincipal(p, PrincipalKind.USER, p);
        }
        ac.addPrincipal(GROUP, PrincipalKind.GROUP, "Rates desk");
        Instant past = Instant.now().minusSeconds(3600);
        ac.addMember(GROUP, "ivan", past);
        PgPeople people = new PgPeople(ds);
        people.add("bot", "AGENT", "bot", null, "rita");
        people.add("bot2", "AGENT", "bot2", null, "ines");
        people.add("gbot", "AGENT", "gbot", null, "greg");
        try (Connection c = ds.getConnection()) {
            // bot has a second person behind it: ines issued it a key (people_behind), so it is inside only when rita is too
            V10Bank.exec(c, "INSERT INTO access_keys (key_id, principal_id, secret_sha256, label, created_by, expires_at) VALUES ('ak_0000000000000b11', 'bot', '"
                    + "b".repeat(64) + "', 'v11', 'ines', now() + interval '30 days')");
            V10Bank.exec(c, "INSERT INTO roles (role_id, display_name, level, built_in, description) VALUES "
                    + "('v11-nora', 'Everything but content', 'PLATFORM', FALSE, 'leakage v11: every administrative permission, no content'), "
                    + "('v11-wall', 'Walls only', 'NODE', FALSE, 'leakage v11: wall.manage alone'), "
                    + "('v11-glass', 'Break-glass request only', 'NODE', FALSE, 'leakage v11: breakglass.request alone'), "
                    + "('v11-hold', 'Holds only', 'PLATFORM', FALSE, 'leakage v11: hold.manage alone'), "
                    + "('v11-retention', 'Retention only', 'PLATFORM', FALSE, 'leakage v11: retention.manage alone'), "
                    + "('v11-approve', 'Approvals only', 'PLATFORM', FALSE, 'leakage v11: change.approve alone')");
            V10Bank.exec(c, "INSERT INTO role_permissions SELECT 'v11-nora', permission FROM permissions WHERE area <> 'CONTENT' AND permission <> 'scim.provision'");
            V10Bank.exec(c, "INSERT INTO role_permissions VALUES ('v11-wall', 'wall.manage'), ('v11-glass', 'breakglass.request'), ('v11-hold', 'hold.manage'), "
                    + "('v11-retention', 'retention.manage'), ('v11-approve', 'change.approve')");
            for (String p : List.of("rita", "ines", "ivan", "xavi", "otto", "leaky")) {
                role(c, p, "reader", BANK);
            }
            role(c, "cora", "curator", MR);
            role(c, "adam", "admin", MARKETS);
            role(c, "sys", "system-admin", BANK);
            role(c, "nora", "v11-nora", "");
            role(c, "nora", "v11-nora", BANK);
            role(c, "walt", "v11-wall", BANK);
            // wade holds wall.manage only at ou=Credit: an administrator of walls elsewhere, outside W1 and W2 (v11 ruling 7, w6)
            role(c, "wade", "v11-wall", CREDIT);
            role(c, "greg", "v11-glass", BANK);
            role(c, "owen", "reader", CREDIT);
            for (String p : List.of("coco", "coco2")) {
                role(c, p, "compliance-officer", "");
            }
            role(c, "aud", "auditor", "");
            role(c, "hana", "v11-hold", "");
            role(c, "rex", "v11-retention", "");
            role(c, "rex2", "v11-retention", "");
            role(c, "kim", "key-custodian", "");
            role(c, "piper", "privacy-officer", "");
            role(c, "piper2", "privacy-officer", "");
            role(c, "piper2", "v11-approve", "");
            for (String a : AGENTS) {
                role(c, a, "agent", BANK);
            }
        }
    }

    /** A role for {@code who} at {@code at} (a Call Number, or the empty string for the installation), valid an hour ago, granted by the seed. */
    static void role(Connection c, String who, String role, String at) throws SQLException {
        if (at.isEmpty()) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) "
                    + "VALUES (?, ?, '', now() - interval '1 hour', 'setup')")) {
                ps.setString(1, who);
                ps.setString(2, role);
                ps.executeUpdate();
            }
            return;
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) "
                + "SELECT ?, ?, ltree_path, now() - interval '1 hour', 'setup' FROM library_nodes WHERE call_number = ?")) {
            ps.setString(1, who);
            ps.setString(2, role);
            ps.setString(3, at);
            if (ps.executeUpdate() != 1) {
                throw new IllegalStateException("no node " + at + " for " + who + "'s role");
            }
        }
    }

    /** {@code who} owns the Volume (S16 {@code volume_owners}; no maker-checker there, so the seed writes the row as the door would). */
    static void owner(Connection c, UUID volume, String who) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO volume_owners (node_id, principal_id, set_by, change_id, valid_from) VALUES (?, ?, 'sys', ?, "
                + "now() - interval '1 hour')")) {
            ps.setObject(1, volume);
            ps.setString(2, who);
            ps.setObject(3, UUID.randomUUID());
            ps.executeUpdate();
        }
    }

    /** An Edition with its title and one sentence as passages and one Tier 1 fact of {@code value} for {@code subject} and {@code concept}. */
    static UUID edition(Connection c, String volume, int version, String title, String sentence, String subject, String concept, String value,
            boolean publish) throws SQLException {
        UUID card = V10Bank.card(c, volume, version, null);
        V10Bank.passages(c, card, title, sentence);
        V10Bank.fact(c, card, 1, 0, subject, concept, value, "EUR", "t1");
        if (publish) {
            V10Bank.event(c, card, "PUBLISHED");
        }
        return card;
    }

    /**
     * {@code volumes} Volumes {@code <prefix><i>} under {@code stack}, each with a published Edition @1 of {@code passages} passages of
     * {@code sentence} (numbered, so each passage's hash differs), written straight into the catalogue in one transaction (the big worlds of
     * §7: Dock idle). Returns the cards.
     */
    static List<UUID> many(DataSource ds, CallNumber stack, String prefix, int volumes, int passages, String sentence) throws SQLException {
        PgDirectory dir = new PgDirectory(ds);
        List<UUID> nodes = new ArrayList<>(volumes);
        for (int i = 0; i < volumes; i++) {
            nodes.add(dir.add(stack.child("cn", prefix + i), NodeType.VOLUME, prefix + i).id());
        }
        List<UUID> cards = new ArrayList<>(volumes);
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, "
                    + "signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri) SELECT node_id, 1, 'v=1,' || call_number, repeat('a', 64), "
                    + "'\\x00', ?, '{}', 'NONE', 'delta', 's', 'urn:dn:' || call_number || '@1' FROM library_nodes WHERE node_id = ? RETURNING card_id")) {
                for (UUID node : nodes) {
                    ps.setString(1, V10Bank.KEY);
                    ps.setObject(2, node);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        cards.add(rs.getObject(1, UUID.class));
                    }
                }
            }
            try (PreparedStatement ch = c.prepareStatement("INSERT INTO catalog_chunks (card_id, card_no, ordinal, kind, lang, heading, span_ref, words, "
                    + "chunk_sha256, chunker_version, content) SELECT card_id, card_no, ?, 'TEXT', 'en', '', ?, ?, ?, 'c1', ? FROM catalog_cards WHERE card_id = ?");
                    PreparedStatement st = c.prepareStatement("INSERT INTO chunk_state (card_id, version, passages) VALUES (?, 'c1', ?)");
                    PreparedStatement ev = c.prepareStatement("INSERT INTO edition_events (card_id, kind, actor) VALUES (?, 'PUBLISHED', 'setup')")) {
                int k = 0;
                for (UUID card : cards) {
                    int at = 0;
                    for (int i = 0; i < passages; i++) {
                        String text = sentence + " Passage " + i + ".";
                        ch.setInt(1, i);
                        ch.setString(2, "char=" + at + "," + (at + text.length()));
                        ch.setInt(3, text.split("\\s+").length);
                        ch.setString(4, V10Bank.sha(text + card));
                        ch.setString(5, text);
                        ch.setObject(6, card);
                        ch.addBatch();
                        at += text.length() + 1;
                        if (++k % 1000 == 0) {
                            ch.executeBatch();
                        }
                    }
                    ch.executeBatch();
                    st.setObject(1, card);
                    st.setInt(2, passages);
                    st.addBatch();
                    ev.setObject(1, card);
                    ev.addBatch();
                }
                st.executeBatch();
                ev.executeBatch();
            }
            c.commit();
        }
        return cards;
    }

    // ------------------------------------------------------------------------------------------------------------------------ the doors

    /** An answer that must have succeeded, or the class stops with the door's own words. */
    static V11Doors.Reply ok(V11Doors.Reply r, String what) {
        if (r.status() / 100 != 2) {
            throw new IllegalStateException(what + " answered " + r);
        }
        return r;
    }

    /** Opens a wall through {@code POST /api/v1/walls} as {@code by} (it opens at once: ruling 8). Returns its id. */
    static UUID wall(V11Doors.Door d, String by, String code, List<String> nodes, String reason) throws Exception {
        StringBuilder list = new StringBuilder();
        for (String n : nodes) {
            list.append(list.isEmpty() ? "" : ",").append(V11Doors.q(n));
        }
        V11Doors.Reply r = ok(d.post(by, "/api/v1/walls", "{\"code\":" + V11Doors.q(code) + ",\"nodes\":[" + list + "],\"reason\":" + V11Doors.q(reason) + "}"),
                "opening wall " + code);
        return UUID.fromString(r.body().path("wallId").asText());
    }

    /** Proposes the first insiders of a wall ({@code /insiders/first}) as {@code by}: the change id, to be approved by a second person. */
    static String insiders(V11Doors.Door d, String by, UUID wall, List<String> persons, List<String> groups, String reason) throws Exception {
        String body = "{\"persons\":" + V11Doors.JSON.writeValueAsString(persons) + ",\"groups\":" + V11Doors.JSON.writeValueAsString(groups) + ",\"reason\":"
                + V11Doors.q(reason) + "}";
        return ok(d.post(by, "/api/v1/walls/" + wall + "/insiders/first", body), "naming the insiders of " + wall).body().path("changeId").asText();
    }

    /** Approves a change through {@code POST /api/v1/admin/changes/{id}/approve} as {@code by}; it must succeed. */
    static JsonNode approve(V11Doors.Door d, String by, String change) {
        return ok(d.post(by, "/api/v1/admin/changes/" + change + "/approve", "{}"), by + " approving " + change).body();
    }

    /** Proposes a change by its door and has a second person approve it: the approval's answer. */
    static JsonNode approvedChange(V11Doors.Door d, V11Doors.Request propose, String proposer, String approver) {
        V11Doors.Reply r = ok(d.send(proposer, propose), proposer + " proposing " + propose);
        String change = r.body().path("changeId").asText("");
        if (change.isEmpty()) {
            throw new IllegalStateException(propose + " made no change: " + r);
        }
        return approve(d, approver, change);
    }

    /** A wall with its insiders approved by a second person: the wall's id. */
    static UUID wallWithInsiders(V11Doors.Door d, String by, String approver, String code, List<String> nodes, List<String> persons, List<String> groups,
            String reason) throws Exception {
        UUID w = wall(d, by, code, nodes, reason);
        approve(d, approver, insiders(d, by, w, persons, groups, reason));
        return w;
    }

    /** Proposes a crossing of {@code wall} for {@code person}, {@code hours} long, as {@code by}: the change id. */
    static String crossing(V11Doors.Door d, String by, UUID wall, String person, int hours, String reason) {
        return ok(d.post(by, "/api/v1/walls/" + wall + "/crossings", "{\"person\":" + V11Doors.q(person) + ",\"hours\":" + hours + ",\"reason\":"
                + V11Doors.q(reason) + "}"), "proposing a crossing for " + person).body().path("changeId").asText();
    }

    /** The id of {@code who}'s newest crossing ({@code /walls/crossings/mine}), or null when none. */
    static UUID crossingOf(V11Doors.Door d, String who) {
        JsonNode items = ok(d.get(who, "/api/v1/walls/crossings/mine"), who + "'s crossings").body().path("items");
        return items.isEmpty() ? null : UUID.fromString(items.get(items.size() - 1).path("crossingId").asText());
    }

    /** Requests break-glass READ at {@code node} as {@code who}: the change id, to be approved by a {@code breakglass.approve} holder. */
    static String grant(V11Doors.Door d, String who, String node, String reason) {
        return ok(d.post(who, "/api/v1/break-glass", "{\"node\":" + V11Doors.q(node) + ",\"reason\":" + V11Doors.q(reason) + "}"),
                who + " asking for break-glass at " + node).body().path("changeId").asText();
    }

    /** The id of {@code who}'s newest grant ({@code /break-glass/mine}), or null when none. */
    static UUID grantOf(V11Doors.Door d, String who) {
        JsonNode items = ok(d.get(who, "/api/v1/break-glass/mine"), who + "'s grants").body().path("items");
        return items.isEmpty() ? null : UUID.fromString(items.get(items.size() - 1).path("grantId").asText());
    }

    /** A scope of a matter: kind NODE, VOLUME, CARD or CUSTODIAN, and the node, card or person it names. */
    record Scope(String kind, String node, String card, String person) {

        static Scope node(String node) {
            return new Scope("NODE", node, null, null);
        }

        static Scope volume(String volume) {
            return new Scope("VOLUME", volume, null, null);
        }

        static Scope card(UUID card) {
            return new Scope("CARD", null, card.toString(), null);
        }

        static Scope custodian(String person) {
            return new Scope("CUSTODIAN", null, null, person);
        }

        String json() {
            StringBuilder b = new StringBuilder("{\"kind\":" + V11Doors.q(kind));
            if (node != null) {
                b.append(",\"node\":").append(V11Doors.q(node));
            }
            if (card != null) {
                b.append(",\"card\":").append(V11Doors.q(card));
            }
            if (person != null) {
                b.append(",\"person\":").append(V11Doors.q(person));
            }
            return b.append('}').toString();
        }
    }

    /** Opens a legal matter through {@code POST /api/v1/holds} as {@code by} (a {@code hold.manage} holder; it opens at once). Returns its id. */
    static UUID matter(V11Doors.Door d, String by, String code, String title, List<Scope> scopes, List<String> custodians) throws Exception {
        StringBuilder s = new StringBuilder();
        for (Scope x : scopes) {
            s.append(s.isEmpty() ? "" : ",").append(x.json());
        }
        V11Doors.Reply r = ok(d.post(by, "/api/v1/holds", "{\"code\":" + V11Doors.q(code) + ",\"title\":" + V11Doors.q(title) + ",\"scopes\":[" + s
                + "],\"custodians\":" + V11Doors.JSON.writeValueAsString(custodians) + "}"), "opening matter " + code);
        return UUID.fromString(r.body().path("matterId").asText());
    }

    /** Releases a matter: proposed by {@code by}, approved by {@code approver}. */
    static void release(V11Doors.Door d, String by, String approver, UUID matter, String reason) {
        approvedChange(d, V11Doors.Request.post("/api/v1/holds/" + matter + "/release", "{\"reason\":" + V11Doors.q(reason) + "}"), by, approver);
    }

    /** The {@link V11Doors.Target} of a Volume of the bank: its Call Number, parent, newest card, and node id (no hold of it by default). */
    static V11Doors.Target target(Seeded s, String volume, UUID card) {
        String parent = volume.substring(volume.indexOf(',') + 1);
        return new V11Doors.Target(volume, parent, card == null ? null : card.toString(), null, s.nodes().containsKey(volume) ? s.node(volume).toString() : null);
    }
}
