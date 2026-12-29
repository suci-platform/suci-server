// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.feed;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.identity.Tokens;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgPeople;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The world the feed's tests share: a Bank with an open and a sealed Stack, readers, a curator, an auditor, an agent, and helpers that publish as
 * the Dock does (a card and its PUBLISHED event in one transaction, so the log row is the change's own).
 */
abstract class FeedTestBase {

    static final String SECRET = "test-token-secret-0123456789abcdef-feed";
    static final String BANK = "o=Bank", RISK = "ou=Risk,o=Bank", OPEN = "ou=Open," + RISK, SEALED = "ou=Sealed," + RISK, HR = "ou=HR,o=Bank";
    static String name;
    static Path home;

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    AccessControl access;
    @Autowired
    PgDirectory directory;
    @Autowired
    FeedCrypto crypto;
    @Autowired
    FeedSubscriptions subscriptions;
    final ObjectMapper json = new ObjectMapper();

    static void world(DynamicPropertyRegistry registry, String prefix) throws Exception {
        String admin = System.getenv("SUCI_TEST_DB_URL");
        String user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        String pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        String db = prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        name = db;
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + db);
        }
        String url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + db + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
            try (Statement st = c.createStatement()) {
                st.execute("SET search_path = suci");
                // the oldest rows of the log, past any retention: a cursor from before them has lost what they said
                st.execute("INSERT INTO publication_log (kind, subject, at) VALUES ('ONTOLOGY_PUBLISHED', 'old-1', now() - interval '40 days'), "
                        + "('ONTOLOGY_PUBLISHED', 'old-2', now() - interval '40 days')");
                st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
            }
        }
        try (HikariDataSource seed = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            PgDirectory dir = new PgDirectory(seed);
            dir.add(CallNumber.parse(BANK), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse(RISK), NodeType.WING, "Risk");
            dir.add(CallNumber.parse(OPEN), NodeType.STACK, "Open");
            dir.add(CallNumber.parse(SEALED), NodeType.STACK, "Sealed");
            dir.add(CallNumber.parse(HR), NodeType.WING, "HR");
            PgAccessControl ac = new PgAccessControl(seed);
            Instant past = Instant.now().minusSeconds(3600);
            for (String[] p : List.of(new String[] {"rita", "reader", RISK}, new String[] {"cleo", "curator", RISK}, new String[] {"aud", "auditor", null},
                    new String[] {"hana", "reader", HR}, new String[] {"rev", "reader", RISK}, new String[] {"late", null, null},
                    new String[] {"ivy", "reader", RISK}, new String[] {"vic", "model-validator", null}, new String[] {"sam", "auditor", null},
                    new String[] {"rev2", "reader", OPEN}, new String[] {"cap", "reader", RISK})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                if (p[1] != null) {
                    ac.assignRole(p[0], p[1], p[2] == null ? null : CallNumber.parse(p[2]), past, "setup");
                }
            }
            ac.assignRole("aud", "reader", CallNumber.parse(BANK), past, "setup");
            ac.assignRole("sam", "reader", CallNumber.parse(OPEN), past, "setup");
            for (String p : List.of("rita", "rev", "ivy")) {
                ac.grant(new AclEntry(null, CallNumber.parse(SEALED), p, Permission.READ, Effect.DENY, past, null, "setup", "test"));
            }
            new PgPeople(seed).add("bot", "AGENT", "Rita's assistant", null, "rita");
            ac.assignRole("bot", "agent", CallNumber.parse(BANK), past, "setup");
        }
        registry.add("suci.node.id", () -> "feed-1");
        registry.add("suci.node.address", () -> "http://localhost:19496");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "24");
        Path h = Files.createTempDirectory("suci-feed-home");
        home = h;
        registry.add("suci.home", h::toString);
        registry.add("suci.lake.root", () -> h.resolve("lake").toString());
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.feed.sweep-seconds", () -> "3600");
        registry.add("suci.feed.window", () -> "100");
        registry.add("suci.feed.poll-millis", () -> "50");
        registry.add("suci.feed.stream-beat-seconds", () -> "1");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + db + " WITH (FORCE)");
            } catch (Exception ignored) {
                // a throwaway database on a test server
            }
        }));
    }

    @AfterAll
    static void removeHome() throws java.io.IOException {
        if (home != null && Files.exists(home)) {
            try (var all = Files.walk(home)) {
                for (var f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    f.toFile().setWritable(true);
                    Files.deleteIfExists(f);
                }
            }
        }
    }

    record Answer(int status, String text, JsonNode body, long nanos) {
    }

    static String bearer(String who) {
        return "Bearer " + Tokens.mint(who, List.of(), Instant.now().plusSeconds(600), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    Answer ask(String who, String path, String... params) throws Exception {
        var r = get(path).header("Authorization", bearer(who));
        for (int i = 0; i < params.length; i += 2) {
            if (params[i + 1] != null) {
                r.param(params[i], params[i + 1]);
            }
        }
        long t = System.nanoTime();
        var response = mvc.perform(r).andReturn().getResponse();
        long spent = System.nanoTime() - t;
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        return new Answer(response.getStatus(), text, text.isBlank() ? null : json.readTree(text), spent);
    }

    int close(String who, String cursor) throws Exception {
        return mvc.perform(delete("/api/v1/feed").param("cursor", cursor).header("Authorization", bearer(who))).andReturn().getResponse().getStatus();
    }

    /** A new feed of {@code who}: its first cursor. */
    String start(String who, String... params) throws Exception {
        Answer a = ask(who, "/api/v1/feed", params);
        if (a.status() != 200) {
            throw new AssertionError(a.text());
        }
        return a.body().path("cursor").asText();
    }

    /** What a feed holds from a cursor on, read until a page is empty: the events and the last cursor. */
    record Drained(List<JsonNode> events, String cursor, int pages) {
    }

    Drained drain(String who, String cursor) throws Exception {
        List<JsonNode> out = new ArrayList<>();
        int pages = 0;
        String at = cursor;
        while (true) {
            Answer a = ask(who, "/api/v1/feed", "cursor", at, "limit", "500");
            if (a.status() != 200) {
                throw new AssertionError(a.text());
            }
            pages++;
            a.body().path("events").forEach(out::add);
            String next = a.body().path("cursor").asText();
            if (a.body().path("events").isEmpty() && position(next) == position(at)) {
                return new Drained(out, next, pages);
            }
            if (a.body().path("events").isEmpty() && pages > 2_000) {
                throw new AssertionError("the feed never caught up");
            }
            at = next;
        }
    }

    /** Drains until {@code until} holds of what came, or 20 seconds pass (another transaction may hold the horizon a moment). */
    Drained drainUntil(String who, String cursor, Predicate<List<JsonNode>> until) throws Exception {
        List<JsonNode> all = new ArrayList<>();
        String at = cursor;
        long end = System.nanoTime() + 20_000_000_000L;
        int pages = 0;
        while (true) {
            Drained d = drain(who, at);
            all.addAll(d.events());
            pages += d.pages();
            at = d.cursor();
            if (until.test(all) || System.nanoTime() > end) {
                return new Drained(all, at, pages);
            }
            Thread.sleep(100);
        }
    }

    /** Where a cursor stands (white box: a client cannot tell, as a cursor is sealed). */
    long position(String cursor) throws Exception {
        UUID id = FeedCrypto.subscriptionOf(cursor);
        try (Connection c = ds.getConnection()) {
            FeedSubscriptions.Subscription s = subscriptions.find(c, id).orElseThrow();
            return FeedCrypto.open(crypto.open(s.sealedKey()), cursor).position();
        }
    }

    UUID volume(String cn) {
        return directory.add(CallNumber.parse(cn), NodeType.VOLUME, cn).id();
    }

    /** A card for {@code version} of a document, published at once (as the Dock does) unless {@code publish} is false; its card id. */
    UUID edition(String cn, int version, boolean publish, String effective, String expires) throws Exception {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            UUID card;
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, effective_at, expires_at, "
                    + "sha256, signature, signing_key_id, signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri) "
                    + "SELECT node_id, ?, ?, ?::timestamptz, ?::timestamptz, repeat('a', 64), '\\x00', 'sk-test', '{}', 'NONE', 'delta', 's', 'urn:g' "
                    + "FROM library_nodes WHERE call_number = ? RETURNING card_id")) {
                ps.setInt(1, version);
                ps.setString(2, "v=" + version + "," + cn);
                ps.setString(3, effective);
                ps.setString(4, expires);
                ps.setString(5, cn);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    card = (UUID) rs.getObject(1);
                }
            }
            if (publish) {
                event(c, card, "PUBLISHED");
            }
            c.commit();
            return card;
        }
    }

    UUID publish(String cn, int version) throws Exception {
        return edition(cn, version, true, null, null);
    }

    void event(UUID card, String kind) throws Exception {
        try (Connection c = ds.getConnection()) {
            event(c, card, kind);
        }
    }

    static void event(Connection c, UUID card, String kind) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO edition_events (card_id, kind, actor) VALUES (?, ?, 'test')")) {
            ps.setObject(1, card);
            ps.setString(2, kind);
            ps.executeUpdate();
        }
    }

    void exec(String sql) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    static List<JsonNode> about(List<JsonNode> events, String callNumber) {
        return events.stream().filter(e -> callNumber.equals(e.path("callNumber").asText(null))).toList();
    }

    static List<String> kinds(List<JsonNode> events) {
        return events.stream().map(e -> e.path("kind").asText()).toList();
    }
}
