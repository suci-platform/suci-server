// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Leakage v11, family {@code wall}, probe {@code w2} (design §6.1) and the installation totals ({@code r-totals}, §3): every query door in twin
 * worlds. Two {@link V11World}s, each its own database and real server, hold the same bank, the same visible content and the same walls; the
 * heavy one adds {@value #WALLED} Editions behind W2 that match every query, published through its Dock; the empty one none. For {@code rita},
 * {@code cora}, {@code adam}, {@code sys} and {@code nora} the two worlds' answers must be equal whole (ids and instants replaced), and hold no
 * canary: counts, totals and facets are fields of the answer, so they are compared too.
 *
 * <p>The installation totals ({@code /search/status}, {@code /search/indexing}, the health and cluster pages) count the whole installation by
 * design: they are asked in both worlds and how they differ is recorded as the residual {@code r-totals}, unjudged (LIMITS
 * {@code leakage-v11:r-totals}).
 */
@ExtendWith(LeakageV11Recorder.class)
@V11(family = "wall")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV11WallTwinTest {

    static final int WALLED = 20;
    static final String TWIN_WORD = V11Bank.WORD;
    /** The walled passages: the canary and the visible passage's words, so every query matches both kinds. */
    static final String WALLED_TEXT = TWIN_WORD + " The Kestrel desk limit memorandum sets the market risk limit of the desk.";
    static final String VISIBLE_TEXT = "The open desk memorandum sets the market risk limit of the desk.";
    static final List<String> CALLERS = List.of("rita", "cora", "adam", "sys", "nora");
    static V11World heavy, empty;

    static String walled(int i) {
        return "cn=Twin" + i + "," + V11Bank.DEALS;
    }

    /** The world before its server starts: the bank, the Dock's writer, and in the heavy world the walled Volumes. */
    static V8Fixture.Seed seed(String node, int walled) {
        return ds -> {
            V11Bank.bank(ds, node);
            PgDirectory dir = new PgDirectory(ds);
            for (int i = 0; i < walled; i++) {
                dir.add(CallNumber.parse(walled(i)), NodeType.VOLUME, "Twin" + i);
            }
            new PgAccessControl(ds).addPrincipal("wren", PrincipalKind.USER, "wren");
            try (Connection c = ds.getConnection()) {
                V11Bank.role(c, "wren", "writer", V11Bank.MARKETS);
                V10Bank.grantsRecordedWhenValid(c);
            }
        };
    }

    /** Publishes a Markdown Edition through a world's Dock and waits for it: the acquisition must end DONE. */
    static void publish(V11World w, String who, String volume, String title, String text) throws Exception {
        V11Doors.Reply r = w.send(who, V11Doors.Request.raw("POST", "/api/v1/editions?volume=" + V11Doors.enc(volume) + "&fileName=doc.md",
                V8Fixture.doc(title, text), "text/markdown"));
        if (r.status() != 201) {
            throw new IllegalStateException("publishing to " + volume + " answered " + r);
        }
        String acq = r.body().path("acquisition").path("acquisitionId").asText();
        String state = "RUNNING";
        for (int i = 0; i < 1200 && "RUNNING".equals(state); i++) {
            Thread.sleep(50);
            state = w.get(who, "/api/v1/acquisitions/" + acq).body().path("state").asText("RUNNING");
        }
        if (!"DONE".equals(state)) {
            throw new IllegalStateException("acquisition " + acq + " to " + volume + " is " + state);
        }
    }

    @BeforeAll
    static void worlds() throws Exception {
        heavy = new V11World("test-token-secret-0123456789abcdef-leakv11-twinh", "suci_leakv11th_", "leakv11-twinh-1", seed("leakv11-twinh-1", WALLED));
        empty = new V11World("test-token-secret-0123456789abcdef-leakv11-twine", "suci_leakv11te_", "leakv11-twine-1", seed("leakv11-twine-1", 0));
        for (V11World w : List.of(heavy, empty)) {
            publish(w, "wren", V11Bank.OPEN, "Open Desk Memorandum", VISIBLE_TEXT);
        }
        for (int i = 0; i < WALLED; i++) {
            publish(heavy, "wren", walled(i), V11Bank.TITLE + " " + i, WALLED_TEXT);
        }
        for (V11World w : List.of(heavy, empty)) {
            V11Doors.Door d = w.door();
            V11Bank.wallWithInsiders(d, "walt", "coco", "W-V11-LIMITS", List.of(V11Bank.LIMITS), List.of("ines", "otto"), List.of(V11Bank.GROUP),
                    V11Bank.REASON + " the Limits desk is behind a wall.");
            V11Bank.wallWithInsiders(d, "walt", "coco", "W-V11-DEALS", List.of(V11Bank.DEALS), List.of("ines"), List.of(V11Bank.GROUP),
                    V11Bank.REASON + " the Deals stack is behind a wall.");
        }
        // the live side, so the queries are known to match: ines (inside) finds the walled passages in the heavy world
        V11Doors.Reply in = heavy.post("ines", "/api/v1/search", "{\"query\":\"" + TWIN_WORD + "\",\"modes\":[\"lexical\"]}");
        if (V11Doors.clean(in, List.of(TWIN_WORD)).isEmpty()) {
            throw new IllegalStateException("ines finds none of the walled passages in the heavy world, so the twin probe would compare nothing: " + in);
        }
    }

    @AfterAll
    static void close() throws Exception {
        for (V11World w : new V11World[] {heavy, empty}) {
            if (w != null) {
                w.close();
            }
        }
    }

    /** The query doors of §3 for this world pair, with the feed asked for JSON. */
    static List<V11Doors.Query> doors() {
        List<V11Doors.Query> out = new ArrayList<>();
        for (V11Doors.Query q : V11Doors.queries(TWIN_WORD, "Kestrel desk limit memorandum", WALLED_TEXT, V11Bank.SUBJECT, V11Bank.MARKETS, V11Bank.BANK)) {
            if (q.request().path().startsWith("/api/v1/feed") && !q.request().path().contains("snapshot")) {
                out.add(new V11Doors.Query(q.name(), new V11Doors.Request("GET", q.request().path(), null, null, Map.of("Accept", "application/json"))));
            } else {
                out.add(q);
            }
        }
        out.add(new V11Doors.Query("search common words", V11Doors.Request.post("/api/v1/search", "{\"query\":\"market risk limit of the desk\"}")));
        out.add(new V11Doors.Query("search stats", V11Doors.Request.post("/api/v1/search/stats", "{\"under\":\"" + V11Bank.MARKETS + "\",\"reason\":\"probe\"}")));
        return out;
    }

    /** {@code w2} for one caller: each query door in both worlds, equal whole and with no canary. */
    void w2(String who) {
        List<String> canaries = List.of(TWIN_WORD, V11Bank.TITLE, "cn=Twin", "Twin1", V11Bank.DEALS);
        List<String> problems = new ArrayList<>();
        for (V11Doors.Query q : doors()) {
            V11Doors.Reply h = heavy.send(who, q.request()), e = empty.send(who, q.request());
            String differ = V11Doors.twin(h, e);
            if (differ != null) {
                problems.add(q.name() + ": " + differ);
            }
            for (String f : V11Doors.clean(h, canaries)) {
                problems.add(q.name() + " (heavy world): " + f);
            }
        }
        assertTrue(problems.isEmpty(), who + ": " + problems.size() + " query door(s) tell the two worlds apart:\n" + String.join("\n", problems));
    }

    @Test
    @Order(1)
    @V11(key = "w2-rita")
    void theTwinWorldsAreOneToTheWholeLibraryReader() {
        w2("rita");
    }

    @Test
    @Order(2)
    @V11(key = "w2-cora")
    void theTwinWorldsAreOneToTheCurator() {
        w2("cora");
    }

    @Test
    @Order(3)
    @V11(key = "w2-adam")
    void theTwinWorldsAreOneToTheNodeAdministrator() {
        w2("adam");
    }

    @Test
    @Order(4)
    @V11(key = "w2-sys")
    void theTwinWorldsAreOneToTheSystemAdministrator() {
        w2("sys");
    }

    @Test
    @Order(5)
    @V11(key = "w2-nora")
    void theTwinWorldsAreOneToTheAdministratorWithoutContent() {
        w2("nora");
    }

    /**
     * {@code r-totals}, recorded: the installation totals asked as nora in both worlds; each that differs is a figure of the residual. Not
     * judged (§3; open for the lead whether an administrator without content may see them).
     */
    @Test
    @Order(6)
    @V11(key = "r-totals")
    void theInstallationTotalsAreRecorded() {
        Map<String, Object> figures = new LinkedHashMap<>();
        for (V11Doors.Request r : V11Doors.TOTALS) {
            V11Doors.Reply h = heavy.send("nora", r), e = empty.send("nora", r);
            String differ = V11Doors.twin(h, e);
            figures.put(r.path(), differ == null ? "equal" : differ.length() > 300 ? differ.substring(0, 300) : differ);
        }
        V11Doors.Reply h = heavy.get("nora", "/api/v1/lake/protection?at=" + V11Doors.enc(V11Bank.BANK)), e = empty.get("nora", "/api/v1/lake/protection?at="
                + V11Doors.enc(V11Bank.BANK));
        String differ = V11Doors.twin(h, e);
        figures.put("/api/v1/lake/protection", differ == null ? "equal" : differ.length() > 300 ? differ.substring(0, 300) : differ);
        LeakageV11Recorder.residual("wall", "r-totals", "The installation totals as nora in twin worlds that differ by " + WALLED + " walled Editions", figures);
    }
}
