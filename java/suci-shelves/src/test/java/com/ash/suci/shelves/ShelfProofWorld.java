// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import static com.ash.suci.shelves.ShelfWorld.BANK;
import static com.ash.suci.shelves.ShelfWorld.CREDIT;
import static com.ash.suci.shelves.ShelfWorld.OPS;
import static com.ash.suci.shelves.ShelfWorld.PAY;
import static com.ash.suci.shelves.ShelfWorld.RISK;
import static com.ash.suci.shelves.ShelfWorld.SECRET;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgCluster;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgStacks;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * The world of the Shelves proof (S13 §8, {@link ShelfProofTest}): the {@link ShelfWorld} Library grown to three Wings, six Stacks and 24
 * Volumes, six readers with different scopes, and one curator who makes every Shelf. Every operation is done on PostgreSQL through the
 * product's own classes ({@link PgShelves}, {@link PgStacks#move}, {@link ShelfMatcher}, {@link ShelfBackfill}) and mirrored into the
 * {@link ShelfProofModel}, so that the two can be compared at any point.
 *
 * <p>Also holds the proof's small helpers: cards written in bulk, environment knobs, and the figures file (recorded only, never gating).
 */
final class ShelfProofWorld {

    static final CallNumber AUDIT = CallNumber.parse("ou=Audit,o=Bank"), MARKET = CallNumber.parse("ou=Market,ou=Risk,o=Bank"),
            DESK = CallNumber.parse("ou=Desk,ou=Ops,o=Bank"), FILES = CallNumber.parse("ou=Files,ou=Audit,o=Bank");
    static final List<String> TS = List.of("policy", "memo", "rule");
    static final List<String> CLASSES = List.of("INTERNAL", "CONFIDENTIAL");
    static final Duration TTL = Duration.ofSeconds(30);

    /** A reader: who asks, and the scope every member answer is cut to. Never the Shelves' owner, so only the home decides visibility. */
    record Reader(String name, NodeScope read) {
        Viewer viewer() {
            return Viewer.person("rita", read, NodeScope.NONE, false, ShelfWorld.all());
        }
    }

    final ShelfWorld w;
    final ShelfProofModel model = new ShelfProofModel();
    final PgShelves shelves;
    final PgStacks stacks;
    final ShelfMatcher matcher;
    final Random rnd;
    final List<Reader> readers;
    /** The Stacks and Wings, by id: what moves and what rules name. */
    final List<UUID> stackIds = new ArrayList<>(), wingIds = new ArrayList<>();
    final UUID bankId;
    private int names;

    ShelfProofWorld(ShelfTestDatabase db, long seed) throws SQLException {
        w = new ShelfWorld(db.ds);
        rnd = new Random(seed);
        PgDirectory dir = new PgDirectory(db.ds);
        dir.add(AUDIT, NodeType.WING, "Audit");
        dir.add(MARKET, NodeType.STACK, "Market");
        dir.add(DESK, NodeType.STACK, "Desk");
        dir.add(FILES, NodeType.STACK, "Files");
        // four Volumes a Stack (ShelfWorld gave Credit three, Secret and Pay one each)
        List<CallNumber> vols = new ArrayList<>(List.of(ShelfWorld.A, ShelfWorld.B, ShelfWorld.C, ShelfWorld.S1, ShelfWorld.P1));
        for (CallNumber stack : List.of(CREDIT, SECRET, MARKET, PAY, DESK, FILES)) {
            long have = vols.stream().filter(stack::contains).count();
            for (long k = have; k < 4; k++) {
                CallNumber v = stack.child("cn", "V" + k);
                dir.add(v, NodeType.VOLUME, "Doc " + k);
                vols.add(v);
            }
            stackIds.add(w.nodeId(stack));
        }
        bankId = w.nodeId(BANK);
        model.node(bankId, BANK, false);
        for (CallNumber wing : List.of(RISK, OPS, AUDIT)) {
            UUID id = w.nodeId(wing);
            wingIds.add(id);
            model.node(id, wing, false);
        }
        for (CallNumber stack : List.of(CREDIT, SECRET, MARKET, PAY, DESK, FILES)) {
            model.node(w.nodeId(stack), stack, false);
        }
        for (CallNumber v : vols) {
            model.node(w.nodeId(v), v, true);
        }
        readers = List.of(
                new Reader("all", NodeScope.of(List.of(BANK), List.of())),
                new Reader("risk-not-secret", NodeScope.of(List.of(RISK), List.of(SECRET))),
                new Reader("ops", NodeScope.of(List.of(OPS), List.of())),
                new Reader("credit", NodeScope.of(List.of(CREDIT), List.of())),
                new Reader("bank-not-risk", NodeScope.of(List.of(BANK), List.of(RISK))),
                new Reader("market-and-pay", NodeScope.of(List.of(MARKET, PAY), List.of())));
        shelves = new PgShelves(db.ds, "test", TypeExpander.NONE);
        stacks = new PgStacks(db.ds);
        PgCluster cluster = new PgCluster(db.ds);
        cluster.join("proof", "a", "t");
        matcher = new ShelfMatcher(db.ds, cluster, TypeExpander.NONE, "proof", TTL);
    }

    /** The curator who makes and changes every Shelf: curates the whole Library. */
    static Viewer curator() {
        NodeScope all = NodeScope.of(List.of(BANK), List.of());
        return Viewer.person("cara", all, all, false, ShelfWorld.all());
    }

    // ---- operations, on PostgreSQL and in the model --------------------------------------------------------------------------------

    UUID randomVolume() {
        List<UUID> v = new ArrayList<>(model.volumes);
        return v.get(rnd.nextInt(v.size()));
    }

    /** A card in one of the given states, or null when there is none. */
    ShelfProofModel.Card randomCard(ShelfProofModel.State... states) {
        List<ShelfProofModel.Card> pick = model.cards.values().stream().filter(c -> List.of(states).contains(c.state)).toList();
        return pick.isEmpty() ? null : pick.get(rnd.nextInt(pick.size()));
    }

    /** A new Edition of the Volume, published, or only committed (held) when {@code held}. */
    void publish(UUID volume, boolean held) throws SQLException {
        int version = model.nextVersion(volume);
        String t = TS.get(rnd.nextInt(TS.size())), cls = CLASSES.get(rnd.nextInt(CLASSES.size()));
        UUID card = w.card(model.where(volume), version, "{\"t\":\"" + t + "\"}", cls, false);
        if (!held) {
            w.event(card, "PUBLISHED");
        }
        model.card(card, volume, version, t, cls, held ? ShelfProofModel.State.COMMITTED : ShelfProofModel.State.READABLE);
    }

    /** Released from the Hold Shelf, or after a quarantine. */
    void release(ShelfProofModel.Card c) throws SQLException {
        w.event(c.id, "RELEASED");
        c.state = ShelfProofModel.State.READABLE;
    }

    void quarantine(ShelfProofModel.Card c) throws SQLException {
        w.event(c.id, "QUARANTINED");
        c.state = ShelfProofModel.State.QUARANTINED;
    }

    void shred(ShelfProofModel.Card c) throws SQLException {
        w.event(c.id, "SHREDDED");
        c.state = ShelfProofModel.State.SHREDDED;
    }

    /** A Volume to another Stack, under a name never used. */
    void moveVolume(UUID volume, UUID stack) {
        move(volume, model.where(stack).child("cn", "M" + (++names)));
    }

    /** A Stack, with its Volumes, to a Wing, under a name never used. */
    void moveStack(UUID stack, UUID wing) {
        move(stack, model.where(wing).child("ou", "K" + (++names)));
    }

    private void move(UUID node, CallNumber to) {
        CallNumber from = model.where(node);
        stacks.move(from, to, "cara");
        model.move(from, to);
    }

    /** A dynamic Shelf homed at the Library or a Wing; its rule waits for its backfill. */
    UUID createShelf(CallNumber home, ShelfProofModel.Rule rule) {
        String name = "Proof " + (++names);
        UUID id = shelves.create(curator(), new PgShelves.Draft("SHELF", home, name, null, "DYNAMIC", model.json(rule), null)).id();
        model.shelves.put(id, new ShelfProofModel.Shelf(id, name, home, rule));
        return id;
    }

    /** A new rule: a new PENDING version; readers keep the old one until its backfill switches. */
    void changeRule(UUID shelf, ShelfProofModel.Rule rule) {
        shelves.changeRule(curator(), shelf, "DYNAMIC", model.json(rule), null);
        model.shelves.get(shelf).pending = rule;
    }

    /** A random rule: a top-level under (the Library, a Wing or a Stack) and one or two more atoms. */
    ShelfProofModel.Rule randomRule() {
        List<UUID> roots = new ArrayList<>();
        roots.add(rootPick());
        if (rnd.nextInt(4) == 0) {
            UUID more = rootPick();
            if (!roots.contains(more)) {
                roots.add(more);
            }
        }
        List<ShelfProofModel.Rule> parts = new ArrayList<>();
        parts.add(new ShelfProofModel.Under(roots));
        for (int k = 1 + rnd.nextInt(2); k > 0; k--) {
            parts.add(atom());
        }
        return new ShelfProofModel.And(parts);
    }

    private UUID rootPick() {
        int d = rnd.nextInt(10);
        if (d < 2) {
            return bankId;
        }
        if (d < 7) {
            return wingIds.get(rnd.nextInt(wingIds.size()));
        }
        return stackIds.get(rnd.nextInt(stackIds.size()));
    }

    private ShelfProofModel.Rule atom() {
        String t = TS.get(rnd.nextInt(TS.size()));
        UUID stack = stackIds.get(rnd.nextInt(stackIds.size()));
        return switch (rnd.nextInt(6)) {
            case 0 -> new ShelfProofModel.Meta(List.of(t));
            case 1 -> new ShelfProofModel.Meta(List.of(t, TS.get((TS.indexOf(t) + 1) % TS.size())));
            case 2 -> new ShelfProofModel.Classification(CLASSES.get(rnd.nextInt(CLASSES.size())));
            case 3 -> new ShelfProofModel.Not(new ShelfProofModel.Under(List.of(stack)));
            case 4 -> new ShelfProofModel.Or(List.of(new ShelfProofModel.Under(List.of(stack)), new ShelfProofModel.Meta(List.of(t))));
            default -> new ShelfProofModel.Not(new ShelfProofModel.Meta(List.of(t)));
        };
    }

    // ---- settling and reading -------------------------------------------------------------------------------------------------------

    /**
     * The matcher has passed the log's last row and every move it was told of. Its horizon is the server's, so a transaction running in another
     * database on the same server can hold it back for a while: it is waited for (two minutes at most), never taken for "nothing left".
     */
    void catchUp() throws SQLException {
        long last = w.count("SELECT COALESCE(max(position), 0) FROM publication_log");
        long end = System.nanoTime() + Duration.ofMinutes(2).toNanos();
        while (true) {
            ShelfMatcher.Run r = matcher.runOnce();
            if (!r.holder()) {
                throw new AssertionError("the proof's only matcher lost its lease");
            }
            if (matcherPosition(w) >= last && w.count("SELECT count(*) FROM work_queue WHERE kind = '" + ShelfMatcher.REMATCH_KIND + "' AND state = 'READY'") == 0) {
                return;
            }
            if (System.nanoTime() > end) {
                throw new AssertionError("the matcher did not reach log position " + last + " in two minutes (it is at " + matcherPosition(w) + ")");
            }
            if (r.rows() == 0) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("interrupted while the matcher caught up", e);
                }
            }
        }
    }

    /** The log position the matcher has recorded as passed (0 before its first run). */
    static long matcherPosition(ShelfWorld w) throws SQLException {
        return w.count("SELECT COALESCE((SELECT (payload->>'position')::bigint FROM work_queue WHERE kind = '" + ShelfMatcher.STATE_KIND + "'), 0)");
    }

    /** Every backfill run to its end, here. */
    void drain() {
        ShelfBackfill b = new ShelfBackfill(w.ds, TypeExpander.NONE, "proof");
        for (Optional<ShelfBackfill.Claim> k = b.claim(TTL); k.isPresent(); k = b.claim(TTL)) {
            toEnd(b, k.get());
        }
    }

    static ShelfBackfill.Outcome toEnd(ShelfBackfill b, ShelfBackfill.Claim k) {
        RuleSql.Compiled rule = b.compile(k);
        ShelfBackfill.Outcome o;
        do {
            o = b.batch(k, rule, TTL);
        } while (o == ShelfBackfill.Outcome.MORE);
        return o;
    }

    /** Nothing left in flight: the matcher caught up, every backfill switched, and the matcher caught up again. */
    void settle() throws SQLException {
        catchUp();
        drain();
        catchUp();
        model.switched();
    }

    /** What PostgreSQL answers the reader for the Shelf now, as {@code callNumber@editionNo} in its order; {@link ShelfProofModel#NOT_FOUND} for the 404. */
    List<String> pgMembers(UUID shelf, Reader r) {
        try {
            return shelves.members(r.viewer(), shelf, null, null, null, PgShelves.MAX_PAGE).members().stream()
                    .map(m -> m.callNumber() + "@" + m.editionNo()).toList();
        } catch (ShelfException e) {
            if (e.kind() != ShelfException.Kind.NOT_FOUND) {
                throw e;
            }
            return ShelfProofModel.NOT_FOUND;
        }
    }

    /** Every Shelf for every reader, PostgreSQL against the model; the number of cases compared. */
    int compareAll(String when) {
        int cases = 0;
        for (ShelfProofModel.Shelf s : model.shelves.values()) {
            for (Reader r : readers) {
                List<String> want = model.members(s.id, r.read());
                assertEquals(want, pgMembers(s.id, r), () -> when + ": shelf " + s.name + " for reader " + r.name() + " (rule " + rule(s.active) + ")");
                cases++;
            }
        }
        return cases;
    }

    String rule(ShelfProofModel.Rule r) {
        return r == null ? "none yet" : model.json(r);
    }

    // ---- helpers shared by the proof's tests ------------------------------------------------------------------------------------------

    /**
     * Writes {@code perVolume} committed cards on each of the Volumes, versions {@code 1..perVolume}, in one statement: {@code collected.t}
     * cycles through policy, memo and rule. Nothing is published here.
     */
    static void bulkCards(DataSource ds, List<UUID> volumes, int perVolume) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, "
                + "signature, signing_key_id, signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri, collected_meta, extracted_meta, "
                + "classification) SELECT n.node_id, g, 'v=' || g || ',' || n.call_number, repeat('a', 64), '\\x00', 'sk-test', '{}', 'NONE', 'delta', 's', "
                + "'urn:dn:' || n.call_number || '@' || g, jsonb_build_object('t', (ARRAY['policy','memo','rule'])[1 + (g + length(n.call_number)) % 3]), '{}', "
                + "'INTERNAL' FROM library_nodes n CROSS JOIN generate_series(1, ?) g WHERE n.node_id = ANY (?::uuid[]) ORDER BY g, n.call_number")) {
            ps.setInt(1, perVolume);
            ps.setArray(2, c.createArrayOf("uuid", volumes.toArray()));
            ps.executeUpdate();
        }
    }

    /** The cards matched for a Shelf's version. */
    static List<UUID> matches(DataSource ds, UUID shelf, int version) throws SQLException {
        List<UUID> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT card_id FROM shelf_matches WHERE shelf_id = ? AND version = ? "
                + "ORDER BY card_id")) {
            ps.setObject(1, shelf);
            ps.setInt(2, version);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getObject(1, UUID.class));
                }
            }
        }
        return out;
    }

    static int intEnv(String name, int fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : Integer.parseInt(v.trim());
    }

    static long seed() {
        String v = System.getenv("SUCI_PROOF_SEED");
        return v == null || v.isBlank() ? System.nanoTime() : Long.parseLong(v.trim());
    }

    /**
     * Records a figure: printed, and appended to the figures file ({@code SUCI_PROOF_FIGURES}, default {@code target/s13-proof-figures.txt}
     * under the module). Figures are recorded only; no test fails on one (S13 ruling: performance targets move to the R3/R4 run).
     */
    static void figure(String line) {
        String text = "FIGURE " + line;
        System.out.println(text);
        String file = System.getenv("SUCI_PROOF_FIGURES");
        Path p = Path.of(file == null || file.isBlank() ? "target/s13-proof-figures.txt" : file);
        try {
            if (p.toAbsolutePath().getParent() != null) {
                Files.createDirectories(p.toAbsolutePath().getParent());
            }
            Files.writeString(p, text + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            System.out.println("FIGURE (not written to " + p + ": " + e.getMessage() + ")");
        }
    }
}
