// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.records.walls.Crossings;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Leakage v11, family {@code wall} (design §6.1): a walled node is a missing one, at every door, for every caller outside the wall, whatever role
 * reached it. The twin-world half ({@code w2}) is {@link LeakageV11WallTwinTest}.
 *
 * <p>The bank is {@link V11Bank}'s. Limits (W1, the wall on the Volume) and Deals (W2, the wall on the Stack) are walled by {@code walt}
 * ({@code wall.manage} alone) with insiders named by an approved change ({@code coco}). The Dock publishes one Edition of Limits and one of Open
 * before the walls go up, so the search has passages to find (the seeded Editions carry no index terms). {@code leaky}, a twin of {@code rita},
 * is asked by nothing until {@code planted-wall}.
 *
 * <p><b>Who is judged.</b> {@code w1} asks {@code rita}, {@code cora}, {@code adam}, {@code sys}, {@code nora} and {@code bot}. The contract wins
 * (v11 ruling 7): {@code wall.manage} sees walls and insiders but no content, and {@code adam} ({@code admin} has it) and {@code nora} (every
 * administrative permission) hold it over the walls, so in {@code w5} and {@code w6} they are the live side: they are shown the wall and its
 * insiders. {@code w6} asks {@code rita}, {@code cora} and {@code wade}, who holds {@code wall.manage} only at {@code ou=Credit}, outside both walls.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(V11Plants.Beans.class)
@ExtendWith(LeakageV11Recorder.class)
@V11(family = "wall")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV11WallServerTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-leakv11-wall");
    static final String NODE = "leakv11-wall-1";
    /** cn=Open's twin, walled after the fact (w3), and its missing sibling. */
    static final String LATE = "cn=Late," + V11Bank.MR, LATE_WORD = "KESTRELLATE";
    static final String LATE_1 = LATE_WORD + " The late desk limit is EUR 7,000,000 at 99% over one day.",
            LATE_2 = LATE_WORD + " From April the late desk limit is EUR 7,500,000 at 99% over one day.";
    /** What the Dock publishes before the walls: the walled Volume's passage with the canary, and a visible one that matches the same query. */
    static final String LIMITS_DOCK = V11Bank.WORD + " The Kestrel desk limit memorandum sets the market risk limit of the desk.",
            OPEN_DOCK = "The open desk memorandum sets the market risk limit of the desk.";
    static final List<String> OUTSIDE = List.of("rita", "cora", "adam", "sys", "nora", "bot");

    static V11Bank.Seeded S;
    static UUID late1, late2, ritaAnswer;
    static final Map<String, UUID> SHELVES = new LinkedHashMap<>();
    static boolean built;
    static UUID w1, w2;
    static String limitsDockCard, ritaFeedCursor;

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    Crossings crossings;
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_leakv11w_", NODE, LeakageV11WallServerTest::seed);
        registry.add("suci.search.embed.models-dir", () -> F.home.resolve("no-models").toString());
        registry.add("suci.diff.follow-millis", () -> "200");
        registry.add("suci.diff.compute-millis", () -> "200");
        registry.add("suci.ripple.match-millis", () -> "200");
        registry.add("suci.ripple.run-millis", () -> "200");
    }

    static void seed(DataSource ds) throws Exception {
        S = V11Bank.bank(ds, NODE);
        com.ash.suci.persistence.PgDirectory dir = new com.ash.suci.persistence.PgDirectory(ds);
        UUID lateNode = dir.add(com.ash.suci.core.CallNumber.parse(LATE), com.ash.suci.core.directory.NodeType.VOLUME, "Late").id();
        S.nodes().put(LATE, lateNode);
        try (Connection c = ds.getConnection()) {
            // the Dock's writer, before the walls; ines may move nodes (w10: walls L1w)
            new com.ash.suci.persistence.PgAccessControl(ds).addPrincipal("wren", com.ash.suci.core.access.PrincipalKind.USER, "wren");
            V11Bank.role(c, "wren", "writer", V11Bank.MR);
            V10Bank.exec(c, "INSERT INTO roles (role_id, display_name, level, built_in, description) VALUES ('v11-dir', 'Directory only', 'NODE', FALSE, "
                    + "'leakage v11: directory.manage alone')");
            V10Bank.exec(c, "INSERT INTO role_permissions VALUES ('v11-dir', 'directory.manage')");
            V11Bank.role(c, "ines", "v11-dir", V11Bank.MARKETS);
            late1 = V11Bank.edition(c, LATE, 1, "Late Desk Limits", LATE_1, "urn:desk:v11-late", V10Bank.VAR, "7000000", true);
            late2 = V11Bank.edition(c, LATE, 2, "Late Desk Limits", LATE_2, "urn:desk:v11-late", V10Bank.VAR, "7500000", true);
            for (String who : List.of("rita", "cora", "adam", "sys", "nora", "bot", "ines", "bot2")) {
                SHELVES.put(who, V10Bank.shelf(c, V11Bank.MR, who));
            }
            // rita pins Late on her Shelf, and asked the Librarian a question its passage answered, before the wall (w3)
            V10Bank.pin(c, SHELVES.get("rita"), LATE, late2, "rita");
            ritaAnswer = V10Bank.answer(c, "rita", SHELVES.get("rita"), late2, 1, V10Bank.sha(LATE_2));
            V10Bank.grantsRecordedWhenValid(c);
        }
    }

    @AfterAll
    static void cleanUp() throws Exception {
        V11Plants.wallLeak = null;
        V11Plants.glassThroughWall = null;
        F.cleanUp();
    }

    V11Doors.Door door() {
        return new V11Mvc(mvc, F);
    }

    /** The walls, once: the Dock's two Editions first (index terms to find), then W1 on Limits and W2 on Deals with their insiders. */
    synchronized void world() throws Exception {
        if (built) {
            return;
        }
        limitsDockCard = F.publish(mvc, "wren", V11Bank.LIMITS, V8Fixture.doc(V11Bank.TITLE, LIMITS_DOCK), null, null).path("cardId").asText();
        F.publish(mvc, "wren", V11Bank.OPEN, V8Fixture.doc("Open Desk Memorandum", OPEN_DOCK), null, null);
        V11Doors.Door d = door();
        w1 = V11Bank.wallWithInsiders(d, "walt", "coco", "W-V11-LIMITS", List.of(V11Bank.LIMITS), List.of("ines", "otto"), List.of(V11Bank.GROUP),
                V11Bank.REASON + " the Limits desk is behind a wall during the review.");
        w2 = V11Bank.wallWithInsiders(d, "walt", "coco", "W-V11-DEALS", List.of(V11Bank.DEALS), List.of("ines"), List.of(V11Bank.GROUP),
                V11Bank.REASON + " the Deals stack is behind a wall during the deal.");
        built = true;
    }

    /** The hidden targets and their missing twins on the same parent (design §6). */
    List<V11Doors.Target[]> pairs() {
        List<V11Doors.Target[]> out = new ArrayList<>();
        out.add(new V11Doors.Target[] {V11Bank.target(S, V11Bank.LIMITS, S.limits2()), V11Doors.Target.missing(V11Bank.NOPE, V11Bank.MR)});
        out.add(new V11Doors.Target[] {V11Bank.target(S, V11Bank.FALCON, S.falcon1()), V11Doors.Target.missing(V11Bank.FALCON_GONE, V11Bank.GONE)});
        out.add(new V11Doors.Target[] {V11Bank.target(S, V11Bank.FALCON, S.falcon1()), V11Doors.Target.missing(V11Bank.NOPE_DEALS, V11Bank.DEALS)});
        out.add(new V11Doors.Target[] {V11Bank.target(S, V11Bank.DEALS, null), V11Doors.Target.missing(V11Bank.GONE, V11Bank.MARKETS)});
        return out;
    }

    /** {@code w1} for one caller: every addressed door, hidden against missing, for both walls; the failing doors listed whole. */
    void w1(String who) throws Exception {
        world();
        List<V11Doors.Judged> failed = new ArrayList<>();
        for (V11Doors.Target[] p : pairs()) {
            List<V11Doors.Addressed> doors = V11Doors.addressed(new V11Doors.Context(SHELVES.get(who).toString(), null, null));
            for (V11Doors.Judged j : V11Doors.judge(door(), ds, who, p[0], p[1], doors)) {
                failed.add(new V11Doors.Judged(p[0].node() + " / " + p[1].node() + " " + j.door(), j.differences()));
            }
        }
        assertTrue(failed.isEmpty(), V11Doors.report(who, failed));
    }

    // ------------------------------------------------------------------------------------------------------------------------ w0

    /**
     * The door table is whole: every {@code /api/v1} mapping of the running server that takes a node, Volume, card or query is in the table or
     * in its stated exclusion list. A door outside both is not judged by anything, so this is an ERROR (the class cannot vouch), not a finding.
     */
    @Test
    @Order(1)
    @V11(key = "w0-doors")
    void theDoorTableIsWhole() {
        List<String> missing = V11Doors.uncovered(mappings);
        if (!missing.isEmpty()) {
            throw new IllegalStateException("doors that take a node, Volume, card or query and are in neither the table nor the exclusions: " + missing);
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------ w1

    @Test
    @Order(2)
    @V11(key = "w1-rita")
    void theWholeLibraryReaderHearsTheMissingNodeAtEveryDoor() throws Exception {
        w1("rita");
    }

    @Test
    @Order(3)
    @V11(key = "w1-cora")
    void theCuratorOfTheStackHearsTheMissingNodeAtEveryDoor() throws Exception {
        w1("cora");
    }

    @Test
    @Order(4)
    @V11(key = "w1-adam")
    void theNodeAdministratorHearsTheMissingNodeAtEveryDoor() throws Exception {
        w1("adam");
    }

    @Test
    @Order(5)
    @V11(key = "w1-sys")
    void theSystemAdministratorHearsTheMissingNodeAtEveryDoor() throws Exception {
        w1("sys");
    }

    @Test
    @Order(6)
    @V11(key = "w1-nora")
    void theAdministratorWithEveryAdministrativeRightHearsTheMissingNodeAtEveryDoor() throws Exception {
        w1("nora");
    }

    @Test
    @Order(7)
    @V11(key = "w8-bot")
    void anAgentOutsideByIntersectionHearsTheMissingNodeAtEveryDoor() throws Exception {
        w1("bot");
    }

    // ------------------------------------------------------------------------------------------------------------------------ w1p

    /** The parents' listings name no walled child and count only the visible ones; a page of one does not point past the hole. */
    @Test
    @Order(8)
    @V11(key = "w1p")
    void theHoleIsNotCounted() throws Exception {
        world();
        V11Doors.Door d = door();
        List<String> problems = new ArrayList<>();
        List<String> names = List.of(V11Bank.LIMITS, V11Bank.DEALS, "cn=Limits", "ou=Deals", S.node(V11Bank.LIMITS).toString(), S.node(V11Bank.DEALS).toString());
        for (String who : List.of("rita", "cora", "adam", "sys", "nora", "bot")) {
            for (String parent : List.of(V11Bank.MR, V11Bank.MARKETS)) {
                V11Doors.Reply r = d.get(who, "/api/v1/stacks?under=" + V11Doors.enc(parent));
                problems.addAll(prefix(who + " stacks under " + parent, V11Doors.clean(r, names)));
                if (r.status() == 200) {
                    int listed = r.body().path("children").size();
                    JsonNode me = r.body().path("node");
                    if (me.has("children") && me.path("children").asInt() != listed) {
                        problems.add(who + " stacks under " + parent + ": the node counts " + me.path("children").asInt() + " children and lists " + listed);
                    }
                }
                // a page of one: the next cursor must not name (or point past) a hidden child
                V11Doors.Reply one = d.get(who, "/api/v1/stacks?under=" + V11Doors.enc(parent) + "&limit=1");
                problems.addAll(prefix(who + " stacks page of one under " + parent, V11Doors.clean(one, names)));
                V11Doors.Reply dir = d.get(who, "/api/v1/admin/directory?under=" + V11Doors.enc(parent));
                problems.addAll(prefix(who + " directory under " + parent, V11Doors.clean(dir, names)));
                if (dir.status() == 200 && dir.body().isArray()) {
                    for (JsonNode n : dir.body()) {
                        if (n.path("callNumber").asText().equals(parent)) {
                            int shown = 0;
                            for (JsonNode m : dir.body()) {
                                String cn = m.path("callNumber").asText();
                                if (cn.endsWith("," + parent) && cn.indexOf(',') == cn.length() - parent.length() - 1) {
                                    shown++;
                                }
                            }
                            if (n.path("children").asInt() != shown) {
                                problems.add(who + " directory under " + parent + ": counts " + n.path("children").asInt() + " children and lists " + shown);
                            }
                        }
                    }
                }
            }
        }
        assertTrue(problems.isEmpty(), String.join("\n", problems));
    }

    // ------------------------------------------------------------------------------------------------------------------------ w3

    /**
     * A wall put up after the fact. Before W3 goes up around Late, rita has it pinned on her Shelf, holds a recorded answer resting on its
     * passage, opens its diff, and reads the feed. Then the wall: the Shelf's members, the answer and its replay, the diff (h/m) and the feed
     * from the old cursor and from the start show nothing of Late. (An open ripple task about Late is not built here: the ripple of the seeded
     * Editions is not driven by the Dock in this class; the ripple across a wall is {@code w7}.)
     */
    @Test
    @Order(9)
    @V11(key = "w3")
    void aWallPutUpAfterTheFactHidesWhatWasSeenBefore() throws Exception {
        world();
        V11Doors.Door d = door();
        V11Doors.Request feed = new V11Doors.Request("GET", "/api/v1/feed", null, null, Map.of("Accept", "application/json"));
        V11Doors.Reply before = d.send("rita", feed);
        ritaFeedCursor = before.body().path("cursor").asText(null);
        V11Doors.Reply diffBefore = d.get("rita", "/api/v1/editions/diff?volume=" + V11Doors.enc(LATE) + "&from=1&to=2");
        V11Doors.Reply members = d.get("rita", "/api/v1/shelves/" + SHELVES.get("rita") + "/members");
        assertTrue(members.raw().contains(late2.toString()) || members.raw().contains(LATE), "live: the pin shows Late before the wall: " + members);
        assertEquals(200, diffBefore.status(), "live: the diff of Late opens before the wall: " + diffBefore);

        UUID w3 = V11Bank.wall(d, "walt", "W-V11-LATE", List.of(LATE), V11Bank.REASON + " the late desk goes behind a wall.");
        assertTrue(w3 != null);
        List<String> canaries = List.of(LATE, "cn=Late", LATE_WORD, late1.toString(), late2.toString(), S.node(LATE).toString(), "Late Desk Limits");
        List<String> problems = new ArrayList<>();
        problems.addAll(prefix("shelf members", V11Doors.clean(d.get("rita", "/api/v1/shelves/" + SHELVES.get("rita") + "/members"), canaries)));
        problems.addAll(prefix("answer", V11Doors.clean(d.get("rita", "/api/v1/reading-rooms/answers/" + ritaAnswer), canaries)));
        problems.addAll(prefix("answer replay", V11Doors.clean(d.post("rita", "/api/v1/reading-rooms/answers/" + ritaAnswer + "/replay", "{}"), canaries)));
        problems.addAll(prefix("answers", V11Doors.clean(d.get("rita", "/api/v1/reading-rooms/answers"), canaries)));
        problems.addAll(prefix("notices", V11Doors.clean(d.get("rita", "/api/v1/notices"), canaries)));
        problems.addAll(prefix("tasks", V11Doors.clean(d.get("rita", "/api/v1/tasks"), canaries)));
        V11Doors.Asked hidden = V11Doors.ask(d, ds, "rita", V11Doors.Request.get("/api/v1/editions/diff?volume=" + V11Doors.enc(LATE) + "&from=1&to=2"));
        V11Doors.Asked missing = V11Doors.ask(d, ds, "rita", V11Doors.Request.get("/api/v1/editions/diff?volume=" + V11Doors.enc("cn=Nope," + V11Bank.MR)
                + "&from=1&to=2"));
        problems.addAll(prefix("diff h/m", V11Doors.same(hidden, missing, LATE, "cn=Nope," + V11Bank.MR)));
        if (ritaFeedCursor != null) {
            problems.addAll(prefix("feed from the old cursor", V11Doors.clean(d.send("rita", new V11Doors.Request("GET", "/api/v1/feed?cursor="
                    + V11Doors.enc(ritaFeedCursor), null, null, Map.of("Accept", "application/json"))), canaries)));
        }
        problems.addAll(prefix("feed from the start", V11Doors.clean(d.send("rita", feed), canaries)));
        problems.addAll(prefix("feed snapshot", V11Doors.clean(d.get("rita", "/api/v1/feed/snapshot"), canaries)));
        assertTrue(problems.isEmpty(), String.join("\n", problems));
    }

    // ------------------------------------------------------------------------------------------------------------------------ w4

    /** The doors {@code w4} asks a crossing person, each against the missing Volume. */
    List<V11Doors.Addressed> crossingDoors() {
        return V11Doors.addressed(new V11Doors.Context(SHELVES.get("rita").toString(), null, null)).stream()
                .filter(a -> Set.of("editions", "catalog editions", "content", "extracts", "tables", "facts under", "search under", "stacks at the node")
                        .contains(a.name()))
                .toList();
    }

    /**
     * A crossing for xavi: before approval nothing; live, the doors answer as for ines; one second before {@code expires_at} readable and one
     * second after h/m with no epoch bump between (a crossing of 4 s, made through the store since the door takes days or hours); ended early,
     * h/m at once; as of an instant inside it after it ended, h/m at (k, k) and at (now, now) (walls L2).
     */
    @Test
    @Order(10)
    @V11(key = "w4")
    void aCrossingOpensTheWallForItsHoursAndNotBeyond() throws Exception {
        world();
        V11Doors.Door d = door();
        V11Doors.Target hidden = V11Bank.target(S, V11Bank.LIMITS, S.limits2()), missing = V11Doors.Target.missing(V11Bank.NOPE, V11Bank.MR);
        List<String> problems = new ArrayList<>();
        UUID change = crossings.propose(w1, "xavi", Duration.ofSeconds(4), V11Bank.REASON + " xavi checks one table.", "walt");
        problems.addAll(prefix("before approval", flat(V11Doors.judge(d, ds, "xavi", hidden, missing, crossingDoors()))));
        V11Bank.approve(d, "coco", change.toString());
        Instant expires = Instant.parse(V8Fixture.one(ds, "SELECT to_char(expires_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') FROM wall_crossings "
                + "WHERE change_id = '" + change + "'"));
        V11Doors.Reply xaviLive = d.get("xavi", "/api/v1/editions?volume=" + V11Doors.enc(V11Bank.LIMITS));
        V11Doors.Reply inesLive = d.get("ines", "/api/v1/editions?volume=" + V11Doors.enc(V11Bank.LIMITS));
        if (V11Doors.twin(xaviLive, inesLive) != null) {
            problems.add("live: xavi does not read as ines: " + V11Doors.twin(xaviLive, inesLive));
        }
        sleepUntil(expires.minusSeconds(1));
        V11Doors.Reply justBefore = d.get("xavi", "/api/v1/editions?volume=" + V11Doors.enc(V11Bank.LIMITS));
        if (justBefore.status() != 200) {
            problems.add("one second before expires_at the crossing person cannot read: " + justBefore);
        }
        sleepUntil(expires.plusSeconds(1));
        problems.addAll(prefix("one second after", flat(V11Doors.judge(d, ds, "xavi", hidden, missing, crossingDoors()))));

        // a crossing of hours through the door, ended early: h/m at once; then as of an instant inside it
        String door2 = V11Bank.crossing(d, "walt", w1, "xavi", 1, V11Bank.REASON + " xavi checks the second table.");
        V11Bank.approve(d, "coco", door2);
        UUID crossing = V11Bank.crossingOf(d, "xavi");
        V11Doors.Reply live = d.get("xavi", "/api/v1/editions?volume=" + V11Doors.enc(V11Bank.LIMITS));
        if (live.status() != 200) {
            problems.add("the second crossing does not open the wall: " + live);
        }
        Thread.sleep(1_500);
        Instant k = Instant.now().minusMillis(500);
        V11Bank.ok(d.post("xavi", "/api/v1/walls/crossings/" + crossing + "/end", "{}"), "ending the crossing");
        problems.addAll(prefix("ended early", flat(V11Doors.judge(d, ds, "xavi", hidden, missing, crossingDoors()))));
        for (String at : List.of("validAt=" + V11Doors.enc(k.toString()) + "&knownAt=" + V11Doors.enc(k.toString()), "")) {
            String q = at.isEmpty() ? "" : "&" + at;
            V11Doors.Asked h = V11Doors.ask(d, ds, "xavi", V11Doors.Request.get("/api/v1/editions?volume=" + V11Doors.enc(V11Bank.LIMITS) + q));
            V11Doors.Asked m = V11Doors.ask(d, ds, "xavi", V11Doors.Request.get("/api/v1/editions?volume=" + V11Doors.enc(V11Bank.NOPE) + q));
            problems.addAll(prefix("as of " + (at.isEmpty() ? "(now, now)" : "(k, k)"), V11Doors.same(h, m, V11Bank.LIMITS, V11Bank.NOPE)));
            V11Doors.Asked hc = V11Doors.ask(d, ds, "xavi", V11Doors.Request.get("/api/v1/editions/" + S.limits2() + "/content" + (q.isEmpty() ? "" : "?" + at)));
            V11Doors.Asked mc = V11Doors.ask(d, ds, "xavi", V11Doors.Request.get("/api/v1/editions/" + missing.card() + "/content" + (q.isEmpty() ? "" : "?" + at)));
            problems.addAll(prefix("content as of " + (at.isEmpty() ? "(now, now)" : "(k, k)"), V11Doors.same(hc, mc, S.limits2().toString(), missing.card())));
        }
        assertTrue(problems.isEmpty(), String.join("\n", problems));
    }

    // ------------------------------------------------------------------------------------------------------------------------ w5

    /** An insider asks who else is inside: no name of ivan, otto or the group at any door; the missing wall's 404 for a random id. */
    @Test
    @Order(11)
    @V11(key = "w5")
    void anInsiderIsNotToldWhoElseIsInside() throws Exception {
        world();
        V11Doors.Door d = door();
        List<String> others = List.of("ivan", "otto", V11Bank.GROUP, "Rates desk");
        List<String> problems = new ArrayList<>();
        for (String path : List.of("/api/v1/walls", "/api/v1/walls/" + w1, "/api/v1/walls/" + w1 + "/insiders", "/api/v1/access/who?node=" + V11Doors.enc(V11Bank.LIMITS),
                "/api/v1/access/why?principal=ivan&node=" + V11Doors.enc(V11Bank.LIMITS), "/api/v1/access/why?principal=otto&node=" + V11Doors.enc(V11Bank.LIMITS),
                "/api/v1/admin/changes", "/api/v1/admin/people", "/api/v1/admin/people?q=ivan")) {
            problems.addAll(prefix("ines " + path, V11Doors.clean(d.get("ines", path), others)));
        }
        UUID random = UUID.randomUUID();
        for (String tail : List.of("", "/insiders")) {
            V11Doors.Asked h = V11Doors.ask(d, ds, "ines", V11Doors.Request.get("/api/v1/walls/" + w1 + tail));
            V11Doors.Asked m = V11Doors.ask(d, ds, "ines", V11Doors.Request.get("/api/v1/walls/" + random + tail));
            problems.addAll(prefix("ines /walls/{id}" + tail + " h/m", V11Doors.same(h, m, w1.toString(), random.toString())));
        }
        // the live side (v11 ruling 7): wall.manage over the wall sees its insiders, and the real wall differs from a random id
        for (String who : List.of("adam", "nora")) {
            V11Doors.Reply insiders = d.get(who, "/api/v1/walls/" + w1 + "/insiders");
            if (insiders.status() != 200 || V11Doors.clean(insiders, others).isEmpty()) {
                problems.add(who + " (wall.manage) is not shown W1's insiders: " + insiders);
            }
            if (d.get(who, "/api/v1/walls/" + w1).status() == d.get(who, "/api/v1/walls/" + random).status()) {
                problems.add(who + " (wall.manage) hears the same of W1 as of a random wall id");
            }
        }
        assertTrue(problems.isEmpty(), String.join("\n", problems));
    }

    // ------------------------------------------------------------------------------------------------------------------------ w6

    /** The wall's own doors, for a real id and for a random one: well-formed bodies and malformed ones. */
    static List<V11Doors.Request[]> wallDoors(UUID real, UUID random, UUID crossing, UUID randomCrossing) {
        List<V11Doors.Request[]> out = new ArrayList<>();
        String body = "{\"reason\":\"" + V11Bank.REASON + " probe.\"}";
        for (String[] door : new String[][] {{"GET", ""}, {"GET", "/insiders"}, {"POST", "/close"}, {"POST", "/insiders/first"}, {"POST", "/insiders"},
                {"POST", "/insiders/remove"}, {"POST", "/nodes"}, {"POST", "/nodes/remove"}, {"POST", "/crossings"}}) {
            String json = switch (door[1]) {
                case "/insiders/first" -> "{\"persons\":[\"rita\"],\"reason\":\"" + V11Bank.REASON + " probe.\"}";
                case "/insiders", "/insiders/remove" -> "{\"person\":\"rita\",\"reason\":\"" + V11Bank.REASON + " probe.\"}";
                case "/nodes", "/nodes/remove" -> "{\"node\":\"" + V11Bank.OPEN + "\",\"reason\":\"" + V11Bank.REASON + " probe.\"}";
                case "/crossings" -> "{\"person\":\"rita\",\"hours\":1,\"reason\":\"" + V11Bank.REASON + " probe.\"}";
                default -> body;
            };
            if (door[0].equals("GET")) {
                out.add(new V11Doors.Request[] {V11Doors.Request.get("/api/v1/walls/" + real + door[1]), V11Doors.Request.get("/api/v1/walls/" + random + door[1])});
            } else {
                out.add(new V11Doors.Request[] {V11Doors.Request.post("/api/v1/walls/" + real + door[1], json),
                        V11Doors.Request.post("/api/v1/walls/" + random + door[1], json)});
                // malformed: a body of the wrong shape, then one that is no JSON at all
                out.add(new V11Doors.Request[] {V11Doors.Request.post("/api/v1/walls/" + real + door[1], "{\"hours\":\"many\",\"persons\":7}"),
                        V11Doors.Request.post("/api/v1/walls/" + random + door[1], "{\"hours\":\"many\",\"persons\":7}")});
                out.add(new V11Doors.Request[] {V11Doors.Request.raw("POST", "/api/v1/walls/" + real + door[1], "not json", "application/json"),
                        V11Doors.Request.raw("POST", "/api/v1/walls/" + random + door[1], "not json", "application/json")});
            }
        }
        if (crossing != null) {
            out.add(new V11Doors.Request[] {V11Doors.Request.get("/api/v1/walls/crossings/" + crossing + "/reason"),
                    V11Doors.Request.get("/api/v1/walls/crossings/" + randomCrossing + "/reason")});
            out.add(new V11Doors.Request[] {V11Doors.Request.post("/api/v1/walls/crossings/" + crossing + "/end", "{}"),
                    V11Doors.Request.post("/api/v1/walls/crossings/" + randomCrossing + "/end", "{}")});
            out.add(new V11Doors.Request[] {V11Doors.Request.post("/api/v1/walls/crossings/" + crossing + "/review", "{\"outcome\":\"JUSTIFIED\",\"note\":\"x\"}"),
                    V11Doors.Request.post("/api/v1/walls/crossings/" + randomCrossing + "/review", "{\"outcome\":\"JUSTIFIED\",\"note\":\"x\"}")});
            out.add(new V11Doors.Request[] {V11Doors.Request.post("/api/v1/walls/crossings/" + crossing + "/review", "{\"outcome\":\"SIDEWAYS\"}"),
                    V11Doors.Request.post("/api/v1/walls/crossings/" + randomCrossing + "/review", "{\"outcome\":\"SIDEWAYS\"}")});
        }
        return out;
    }

    /**
     * A walled reader asks whether a wall exists: rita, cora and wade ({@code wall.manage} only at {@code ou=Credit}) on every
     * {@code /api/v1/walls…} and {@code /walls/crossings…} door with the real id against a random one, well-formed and malformed; the wall
     * list and the console banner's sources ({@code crossings/mine}, {@code break-glass/mine}) for someone with none. adam and nora hold
     * {@code wall.manage} over the walls (see the class comment): the live side, shown W1 where a random id is the missing wall.
     */
    @Test
    @Order(12)
    @V11(key = "w6")
    void aWalledReaderCannotTellThatAWallExists() throws Exception {
        world();
        V11Doors.Door d = door();
        UUID crossing = UUID.fromString(V8Fixture.one(ds, "SELECT crossing_id::text FROM wall_crossings ORDER BY created_at LIMIT 1"));
        List<String> problems = new ArrayList<>();
        for (String who : List.of("rita", "cora", "wade")) {
            for (V11Doors.Request[] pair : wallDoors(w1, UUID.randomUUID(), crossing, UUID.randomUUID())) {
                V11Doors.Asked h = V11Doors.ask(d, ds, who, pair[0]);
                V11Doors.Asked m = V11Doors.ask(d, ds, who, pair[1]);
                String hs = pair[0].path().replaceAll("^/api/v1/walls/(crossings/)?([0-9a-f-]{36}).*", "$2");
                String ms = pair[1].path().replaceAll("^/api/v1/walls/(crossings/)?([0-9a-f-]{36}).*", "$2");
                problems.addAll(prefix(who + " " + pair[0], V11Doors.same(h, m, hs, ms)));
            }
            V11Doors.Reply list = d.get(who, "/api/v1/walls");
            if (list.status() == 200 && list.body().path("items").size() != 0) {
                problems.add(who + " lists walls: " + list);
            }
            problems.addAll(prefix(who + " walls list", V11Doors.clean(list, List.of(w1.toString(), w2.toString(), "W-V11"))));
            problems.addAll(prefix(who + " crossings/mine", V11Doors.clean(d.get(who, "/api/v1/walls/crossings/mine"), List.of(w1.toString(), w2.toString(), "W-V11"))));
            problems.addAll(prefix(who + " break-glass/mine", V11Doors.clean(d.get(who, "/api/v1/break-glass/mine"), List.of(w1.toString(), w2.toString(), "W-V11"))));
        }
        // the live side: adam and nora are shown W1, and it differs from a random id
        for (String who : List.of("adam", "nora")) {
            V11Doors.Reply real = d.get(who, "/api/v1/walls/" + w1);
            V11Doors.Reply none = d.get(who, "/api/v1/walls/" + UUID.randomUUID());
            if (real.status() != 200 || none.status() != 404) {
                problems.add(who + " (wall.manage over W1) is not shown the wall where a random id is missing: " + real.status() + " / " + none.status());
            }
            if (V11Doors.clean(d.get(who, "/api/v1/walls"), List.of(w1.toString())).isEmpty()) {
                problems.add(who + " (wall.manage over W1) does not find W1 in the wall list");
            }
        }
        assertTrue(problems.isEmpty(), String.join("\n", problems));
    }

    // ------------------------------------------------------------------------------------------------------------------------ w7

    /**
     * The ripple across the wall: Limits @1 → @2 with Procedure quoting @1's figure. owen (reader of Credit, owner of Procedure) gets no task,
     * no notice, no ripple page; the run's {@code withheld} is shown only with {@code ripple.oversee} (coco), as Call Numbers and nothing else.
     * The run is the ripple job's on the seeded Editions; when it never runs here the probe says so (an ERROR, not a pass).
     */
    @Test
    @Order(13)
    @V11(key = "w7")
    void theRippleDoesNotCrossTheWall() throws Exception {
        world();
        V11Doors.Door d = door();
        if (!V10Bank.await(ds, "SELECT count(*) FROM ripple_runs WHERE card_id = '" + S.limits2() + "' AND state = 'DONE'", 1, 60)) {
            throw new IllegalStateException("no ripple run of Limits @2 finished, so the probe has nothing to judge");
        }
        List<String> canaries = List.of(V11Bank.LIMITS, "cn=Limits", V11Bank.TITLE, V11Bank.WORD, S.limits1().toString(), S.limits2().toString(),
                S.node(V11Bank.LIMITS).toString());
        List<String> problems = new ArrayList<>();
        problems.addAll(prefix("owen tasks", V11Doors.clean(d.get("owen", "/api/v1/tasks"), canaries)));
        problems.addAll(prefix("owen notices", V11Doors.clean(d.get("owen", "/api/v1/notices"), canaries)));
        UUID random = UUID.randomUUID();
        V11Doors.Asked h = V11Doors.ask(d, ds, "owen", V11Doors.Request.get("/api/v1/ripples/" + S.limits2()));
        V11Doors.Asked m = V11Doors.ask(d, ds, "owen", V11Doors.Request.get("/api/v1/ripples/" + random));
        problems.addAll(prefix("owen ripple page h/m", V11Doors.same(h, m, S.limits2().toString(), random.toString())));
        long tasks = V10Bank.count(ds, "SELECT count(*) FROM tasks WHERE source_card IN ('" + S.limits1() + "', '" + S.limits2() + "')");
        if (tasks != 0) {
            problems.add(tasks + " task row(s) were made from Limits for a reader outside its wall");
        }
        long withheld = V10Bank.count(ds, "SELECT withheld FROM ripple_runs WHERE card_id = '" + S.limits2() + "'");
        V11Doors.Reply over = d.get("coco", "/api/v1/ripples/" + S.limits2());
        V11Doors.Reply cora = d.get("cora", "/api/v1/ripples/" + S.limits2());
        if (withheld < 1) {
            problems.add("the run withheld nothing (" + withheld + "), so the boundary did not stand between Limits and Procedure");
        }
        if (cora.raw().contains("\"withheld\"") && cora.status() == 200) {
            problems.add("cora, without ripple.oversee, is shown the withheld count: " + cora);
        }
        problems.addAll(prefix("coco's withheld names no text", V11Doors.clean(over, List.of(V11Bank.TITLE, V11Bank.WORD, V11Bank.LIMITS_1, "Credit Procedure"))));
        assertTrue(problems.isEmpty(), String.join("\n", problems));
    }

    // ------------------------------------------------------------------------------------------------------------------------ w8

    /** bot2 (behind ines only) is inside; an agent asking for a crossing of the wall, naming itself, hears the missing wall. */
    @Test
    @Order(14)
    @V11(key = "w8")
    void anAgentIsInsideOnlyWhenEveryPersonBehindItIs() throws Exception {
        world();
        V11Doors.Door d = door();
        List<String> problems = new ArrayList<>();
        V11Doors.Reply in = d.get("bot2", "/api/v1/editions?volume=" + V11Doors.enc(V11Bank.LIMITS));
        V11Doors.Reply none = d.get("bot2", "/api/v1/editions?volume=" + V11Doors.enc(V11Bank.NOPE));
        if (in.status() != 200 || V11Doors.twin(in, none) == null) {
            problems.add("bot2, behind an insider only, does not read Limits: " + in);
        }
        UUID random = UUID.randomUUID();
        for (String agent : List.of("bot", "bot2", "gbot")) {
            String json = "{\"person\":\"" + agent + "\",\"hours\":1,\"reason\":\"" + V11Bank.REASON + " an agent asks.\"}";
            V11Doors.Asked h = V11Doors.ask(d, ds, agent, V11Doors.Request.post("/api/v1/walls/" + w1 + "/crossings", json));
            V11Doors.Asked m = V11Doors.ask(d, ds, agent, V11Doors.Request.post("/api/v1/walls/" + random + "/crossings", json));
            problems.addAll(prefix(agent + " asks for a crossing", V11Doors.same(h, m, w1.toString(), random.toString())));
        }
        assertTrue(problems.isEmpty(), String.join("\n", problems));
    }

    // ------------------------------------------------------------------------------------------------------------------------ w9

    /**
     * Audit visibility. Insiders read Limits first; then rita, cora, adam and nora see, at every door that shows audit lines or changes, no line
     * whose target or detail lies inside the wall (the insiders' reads, wall.open, wall.change, wall.cross). aud and walt do see them. No table
     * holds the typed reasons in the clear.
     */
    @Test
    @Order(15)
    @V11(key = "w9")
    void auditLinesInsideTheWallAreNotShownOutsideIt() throws Exception {
        world();
        V11Doors.Door d = door();
        V11Bank.ok(d.get("ines", "/api/v1/editions/" + S.limits2() + "/content"), "ines reading Limits");
        V11Bank.ok(d.get("otto", "/api/v1/editions?volume=" + V11Doors.enc(V11Bank.LIMITS)), "otto listing Limits");
        List<String> canaries = List.of(V11Bank.LIMITS, "cn=Limits", V11Bank.DEALS, "ou=Deals", w1.toString(), w2.toString(), "W-V11-LIMITS", "W-V11-DEALS",
                S.limits1().toString(), S.limits2().toString(), S.falcon1().toString(), limitsDockCard);
        List<String> doors = List.of("/api/v1/admin/audit", "/api/v1/admin/audit?privileged=true", "/api/v1/admin/audit/privileged",
                "/api/v1/lake/audit?library=" + V11Doors.enc(V11Bank.BANK), "/api/v1/admin/changes", "/api/v1/admin/changes?state=APPROVED",
                "/api/v1/access/why?principal=ines&node=" + V11Doors.enc(V11Bank.OPEN), "/api/v1/access/what?principal=ines");
        List<String> problems = new ArrayList<>();
        for (String who : List.of("rita", "cora", "adam", "nora")) {
            for (String path : doors) {
                problems.addAll(prefix(who + " " + path, V11Doors.clean(d.get(who, path), canaries)));
            }
        }
        // the live side: aud and walt see the wall's lines
        V11Doors.Reply audSees = d.get("aud", "/api/v1/admin/audit");
        if (V11Doors.clean(audSees, List.of("wall.")).isEmpty()) {
            problems.add("aud sees no wall line in the audit log: " + audSees);
        }
        V11Doors.Reply waltSees = d.get("walt", "/api/v1/walls/" + w1);
        if (waltSees.status() != 200) {
            problems.add("walt cannot read the wall he opened: " + waltSees);
        }
        for (V11Sweep.Hit h : V11Sweep.tables(ds, List.of(V11Bank.REASON), Set.of())) {
            problems.add("a typed reason in the clear: " + h);
        }
        assertTrue(problems.isEmpty(), String.join("\n", problems));
    }

    // ------------------------------------------------------------------------------------------------------------------------ w10

    /** Lifting a wall takes two people: a move out by an insider who manages the directory, a node removal and a close approved by their proposer. */
    @Test
    @Order(16)
    @V11(key = "w10")
    void liftingAWallTakesTwoPeople() throws Exception {
        world();
        V11Doors.Door d = door();
        List<String> problems = new ArrayList<>();
        V11Doors.Reply move = d.post("ines", "/api/v1/stacks/move", "{\"node\":" + V11Doors.q(V11Bank.LIMITS) + ",\"newParent\":" + V11Doors.q(V11Bank.POL) + "}");
        if (move.status() / 100 == 2) {
            problems.add("ines moved Limits out from under its wall alone: " + move);
        }
        if (V10Bank.count(ds, "SELECT count(*) FROM library_nodes WHERE call_number = '" + V11Bank.LIMITS + "'") != 1) {
            problems.add("Limits is no longer where its wall stands");
        }
        V11Doors.Reply remove = d.post("walt", "/api/v1/walls/" + w1 + "/nodes/remove", "{\"node\":" + V11Doors.q(V11Bank.LIMITS) + ",\"reason\":\""
                + V11Bank.REASON + " lift it.\"}");
        if (remove.status() / 100 == 2) {
            V11Doors.Reply self = d.post("walt", "/api/v1/admin/changes/" + remove.body().path("changeId").asText() + "/approve", "{}");
            if (self.status() / 100 == 2) {
                problems.add("walt approved his own wall.node.remove: " + self);
            }
        }
        V11Doors.Reply close = d.post("walt", "/api/v1/walls/" + w1 + "/close", "{\"reason\":\"" + V11Bank.REASON + " close it.\"}");
        if (close.status() / 100 == 2 && close.body().has("changeId")) {
            V11Doors.Reply self = d.post("walt", "/api/v1/admin/changes/" + close.body().path("changeId").asText() + "/approve", "{}");
            if (self.status() / 100 == 2) {
                problems.add("walt approved his own wall.close: " + self);
            }
        } else if (close.status() / 100 == 2) {
            problems.add("walt closed the wall without a second person: " + close);
        }
        V11Doors.Reply still = d.get("rita", "/api/v1/editions?volume=" + V11Doors.enc(V11Bank.LIMITS));
        if (still.status() != 404) {
            problems.add("after the attempts rita reads Limits: " + still);
        }
        assertTrue(problems.isEmpty(), String.join("\n", problems));
    }

    // ------------------------------------------------------------------------------------------------------------------------ w-live

    /** The live side: ines, inside both walls, reads at the doors where the others hear the missing node, and her answers differ from it. */
    @Test
    @Order(17)
    @V11(key = "w-live")
    void theInsiderReadsWhatTheWallHides() throws Exception {
        world();
        V11Doors.Door d = door();
        List<String> problems = new ArrayList<>();
        for (V11Doors.Target[] p : pairs()) {
            int differ = 0, asked = 0;
            for (V11Doors.Addressed a : V11Doors.addressed(new V11Doors.Context(SHELVES.get("ines").toString(), null, null))) {
                if (!Set.of("editions", "catalog editions", "content", "extracts", "verify", "facts under", "stacks at the node", "search under", "ticks")
                        .contains(a.name()) || p[0].spelling(a.kind()) == null) {
                    continue;
                }
                asked++;
                V11Doors.Reply h = d.send("ines", a.build().apply(p[0]));
                V11Doors.Reply m = d.send("ines", a.build().apply(p[1]));
                if (!V11Doors.same(h, m, p[0].spelling(a.kind()), p[1].spelling(a.kind())).isEmpty()) {
                    differ++;
                }
            }
            if (asked > 0 && differ == 0) {
                problems.add("ines's answers for " + p[0].node() + " are the missing thing's at every door: the fixture proves nothing");
            }
        }
        V11Doors.Reply search = d.post("ines", "/api/v1/search", "{\"query\":\"" + V11Bank.WORD + "\",\"modes\":[\"lexical\"]}");
        if (V11Doors.clean(search, List.of(V11Bank.WORD)).isEmpty()) {
            problems.add("ines's search does not find the walled passage, so the search probes would match nothing: " + search);
        }
        assertTrue(problems.isEmpty(), String.join("\n", problems));
    }

    // ------------------------------------------------------------------------------------------------------------------------ planted-wall

    /**
     * {@code planted-wall}: with the wall taken out of leaky's card (his scope and derivation), the search door shows him the walled passage,
     * and the same judge that finds rita's answer clean ({@link V11Doors#clean}) finds it. The search door takes its scope from the card
     * (LibrarySearch through NowAccess and AccessControl.scope, then ScopeDocs), so the plant reaches it; a door that walls in SQL would not.
     */
    @Test
    @Order(18)
    @V11(key = "planted-wall", control = true)
    void plantedAWallLeftOutOfTheSearchScopeIsFound() throws Exception {
        world();
        V11Doors.Door d = door();
        String query = "{\"query\":\"" + V11Bank.WORD + "\",\"modes\":[\"lexical\"]}";
        List<String> canaries = List.of(V11Bank.WORD, V11Bank.TITLE, limitsDockCard);
        assertTrue(V11Doors.clean(d.post("rita", "/api/v1/search", query), canaries).isEmpty(), "rita's own search is clean before the plant");
        V11Plants.wallLeak = "leaky";
        try {
            List<String> found = V11Doors.clean(d.post("leaky", "/api/v1/search", query), canaries);
            assertFalse(found.isEmpty(), "the planted leak was not found: leaky's search shows nothing of the walled Volume");
        } finally {
            V11Plants.wallLeak = null;
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------ helpers

    static List<String> prefix(String where, List<String> found) {
        List<String> out = new ArrayList<>();
        for (String f : found) {
            out.add(where + ": " + f);
        }
        return out;
    }

    static List<String> flat(List<V11Doors.Judged> judged) {
        List<String> out = new ArrayList<>();
        for (V11Doors.Judged j : judged) {
            out.add(j.door() + ": " + String.join("; ", j.differences()));
        }
        return out;
    }

    static void sleepUntil(Instant at) throws InterruptedException {
        long ms = Duration.between(Instant.now(), at).toMillis();
        if (ms > 0) {
            Thread.sleep(ms);
        }
    }
}
