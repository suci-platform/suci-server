// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.pilot;

import static com.ash.suci.eval.pilot.PilotClient.enc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The twelve stops of the tour (S18 contract §6), each asserting what it says as the person it names, reaching nothing that person could not
 * reach alone. Shared by {@code pilot check} and the server test, so the live installation and the test cannot disagree. A stop that rests on a
 * sprint this server does not have answers NOT_ON_THIS_SERVER with the reason; it never passes for something it did not see. See docs/TOUR.md.
 */
public final class PilotTour {

    public static final int STOPS = 12;

    public enum Outcome {
        PASS, FAIL, NOT_ON_THIS_SERVER
    }

    public record Result(int stop, String who, Outcome outcome, String sentence) {
        public String line() {
            return String.format("%2d  %-8s %-18s %s", stop, who, outcome, sentence);
        }
    }

    /** The stop rests on something this server does not have. */
    private static final class NotHere extends RuntimeException {
        NotHere(String why) {
            super(why);
        }
    }

    private static final Duration WAIT = Duration.ofMinutes(5);
    private static final String NO_ANSWERS = "No answering model was seeded on this installation, so ";
    private static final String S17 = "rests on S17, not on this server";

    private final PilotHome home;
    private final PilotClient http;

    public PilotTour(PilotHome home, PilotClient http) {
        this.home = home;
        this.http = http;
    }

    public Result run(int stop) {
        String who = switch (stop) {
            case 1, 2 -> "Priya";
            case 3, 4 -> "Marc";
            case 5 -> "owners";
            case 6 -> "Elena";
            case 7 -> "Daniel";
            case 8 -> "Elena";
            case 9 -> "Daniel";
            case 10 -> "Nadia";
            case 11 -> "Vera";
            case 12 -> "agent";
            default -> throw new IllegalArgumentException("the tour has stops 1 to " + STOPS);
        };
        try {
            String said = switch (stop) {
                case 1 -> searchAndReadingRoom();
                case 2 -> timeMachine();
                case 3 -> publish();
                case 4 -> diff();
                case 5 -> tasksAndNotice();
                case 6 -> wall();
                case 7 -> withheld();
                case 8 -> breakGlass();
                case 9 -> holdAndDestruction();
                case 10 -> dsar();
                case 11 -> cardsAndReports();
                default -> agent();
            };
            return new Result(stop, who, Outcome.PASS, said);
        } catch (NotHere e) {
            return new Result(stop, who, Outcome.NOT_ON_THIS_SERVER, e.getMessage());
        } catch (AssertionError | RuntimeException | IOException e) {
            return new Result(stop, who, Outcome.FAIL, String.valueOf(e.getMessage()));
        }
    }

    public List<Result> all() {
        List<Result> out = new ArrayList<>();
        for (int i = 1; i <= STOPS; i++) {
            out.add(run(i));
        }
        return out;
    }

    // -------------------------------------------------------------------------------------------------------------------------- stops

    private String searchAndReadingRoom() throws IOException {
        signIn("priya");
        check(volumes(search("priya", "Rates VaR limit", null)).contains(PilotBank.MRLP), "Priya's search does not find the limits policy");
        String shelf = shelf("priya", PilotBank.SHELF_MARKET);
        JsonNode rooms = http.get("priya", "/api/v1/reading-rooms").need("the Reading Rooms");
        check(rooms.toString().contains(shelf), "the Market Risk Reading Room is not listed for Priya");
        requireAnswers("Priya found the policy by search, but there is no answer with quotes to open.");
        JsonNode a = ask("priya", shelf, PilotBank.VAR_QUESTION, null);
        check(a.path("result").asText().equals("ANSWERED"), "the Reading Room did not answer: " + a.path("result").asText());
        check(a.path("sentences").size() > 0, "the answer has no sentence");
        for (JsonNode s : a.path("sentences")) {
            check(s.path("cites").size() > 0, "a sentence of the answer quotes nothing");
            for (JsonNode c : s.path("cites")) {
                String text = content("priya", c.path("cardId").asText());
                check(text.contains(c.path("quote").asText()), "a quote is not in the passage it cites");
            }
        }
        return "search finds the policy; every sentence of the answer quotes a passage that opens";
    }

    private String timeMachine() throws IOException {
        signIn("priya");
        String then = "2026-10-01T00:00:00Z";
        String before = currentCard("priya", search("priya", "unsecured exposure limit non-bank financial counterparty", then), PilotBank.CCP);
        String now = currentCard("priya", search("priya", "unsecured exposure limit non-bank financial counterparty", null), PilotBank.CCP);
        check(!before.equals(now), "Time Machine shows today's Edition of the credit policy");
        PilotClient.Reply old = http.get("priya", "/api/v1/editions/" + before + "/content?validAt=" + enc(then));
        check(old.ok() && old.text().contains("40000000"), "the Edition of then does not open in Time Machine saying EUR 40m: " + old.why());
        check(content("priya", now).contains("50000000"), "the current Edition does not say EUR 50m");
        if (state("priya-answer") == null) {
            return "search as of 1 October 2026 shows the Edition of then (EUR 40m), today the newer one (EUR 50m); no answering model was seeded";
        }
        JsonNode a = ask("priya", shelf("priya", PilotBank.SHELF_CREDIT), PilotBank.CREDIT_QUESTION, then);
        check(a.path("result").asText().equals("ANSWERED"), "the Reading Room did not answer as of then: " + a.path("result").asText());
        for (JsonNode p : a.path("passages")) {
            check(!p.path("cardId").asText().equals(now), "an answer of then rests on today's Edition");
        }
        return "the answer as of 1 October 2026 rests only on the Editions of then (EUR 40m, not EUR 50m)";
    }

    private String publish() throws IOException {
        signIn("marc");
        signIn("priya");
        String card = newPolicyCard();
        String current = null;
        for (JsonNode e : http.get("priya", "/api/v1/editions?volume=" + enc(PilotBank.MRLP)).need("the policy's Editions")) {
            current = e.path("cardId").asText();
        }
        check(card.equals(current), "Priya does not read Marc's new Edition of the limits policy");
        PilotClient.Reply runs = http.get("marc", "/api/v1/workflows/runs?state=approved");
        if (runs.status() == 404) {
            throw new NotHere("Marc's new Edition went through the Dock and Priya reads it; the review step and Aisha's approval " + S17);
        }
        signIn("aisha");
        boolean approved = false;
        for (JsonNode r : runs.need("the review runs").path("items")) {
            approved |= r.path("cardId").asText().equals(card);
        }
        check(approved, "the new Edition has no approved review");
        return "Marc's new Edition passed Aisha's review and Priya reads it";
    }

    private String diff() {
        signIn("marc");
        String path = "/api/v1/editions/diff?volume=" + enc(PilotBank.MRLP) + "&from=1&to=2";
        PilotClient.Reply r = until("the diff", () -> {
            PilotClient.Reply x = http.get("marc", path);
            return x.status() == 202 ? null : x;
        });
        JsonNode items = r.need("the diff").path("items");
        check(items.size() > 0 && items.get(0).path("section").asText().equals("NUMBERS"), "the numbers do not come first");
        boolean found = false;
        for (JsonNode i : items) {
            found |= i.path("section").asText().equals("NUMBERS") && has(i, new BigDecimal("12000000")) && has(i, new BigDecimal("10000000"));
        }
        check(found, "the diff does not show VaR EUR 12m becoming EUR 10m");
        return "numbers first: the Rates VaR limit goes from EUR 12m to EUR 10m";
    }

    private String tasksAndNotice() {
        signIn("marc");
        signIn("aisha");
        quoteTask("marc", PilotBank.MONITORING_SHEET);
        quoteTask("aisha", PilotBank.ESCALATION_SHEET);
        signIn("priya");
        requireAnswers("the two owners have their tasks, but Priya has no earlier answer to be told about.");
        String seeded = state("priya-answer");
        until("Priya's notice", () -> {
            for (JsonNode n : http.get("priya", "/api/v1/notices").need("the notices").path("items")) {
                // the notice is on the answer the seed asked for her, not on any answer (S18 review, non-blocking 6)
                if (n.path("answerId").asText().equals(seeded)) {
                    return Boolean.TRUE;
                }
            }
            return null;
        });
        return "Marc and Aisha each have a task for a limit sheet whose table restates EUR 12m; Priya has a notice on her earlier answer";
    }

    private String wall() {
        requireS17("priya", "Elena's wall around Market Risk " + S17);
        signIn("elena");
        signIn("priya");
        String answer = currentAnswer();
        List<String> quotes = answer == null ? List.of() : quotes(http.get("priya", "/api/v1/reading-rooms/answers/" + answer).need("her answer"));
        check(answer == null || !quotes.isEmpty(), "her answer before the wall quotes nothing, so the wall's effect on it cannot be seen");
        JsonNode wall = http.post("elena", "/api/v1/walls",
                Map.of("code", "TOUR-" + stamp().toUpperCase(java.util.Locale.ROOT), "nodes", List.of(PilotBank.MARKET), "reason", "The tour's wall.")).need("opening the wall");
        String id = wall.path("wallId").asText();
        try {
            check(!volumes(search("priya", "Rates VaR limit", null)).contains(PilotBank.MRLP), "search still shows Priya the walled policy");
            PilotClient.Reply hidden = http.get("priya", "/api/v1/editions?volume=" + enc(PilotBank.MRLP));
            check(hidden.status() == 404, "the walled policy is not the same 404 as a missing one: " + hidden.status());
            String shelf = shelf("priya", PilotBank.SHELF_MARKET);
            check(!http.get("priya", "/api/v1/shelves/" + shelf + "/members").text().contains(PilotBank.MRLP), "her Shelf still shows the policy");
            if (answer != null) {
                // the old answer is the missing one, or it shows none of the words it quoted (S18 review, non-blocking 6)
                PilotClient.Reply old = http.get("priya", "/api/v1/reading-rooms/answers/" + answer);
                check(old.status() == 404 || quotes.stream().noneMatch(q -> old.text().contains(q)), "her old answer still shows the walled words");
            }
        } finally {
            signIn(PilotBank.APPROVER);
            JsonNode change = http.post("elena", "/api/v1/walls/" + id + "/close", Map.of("reason", "The tour is over.")).need("closing the wall");
            http.post(PilotBank.APPROVER, "/api/v1/admin/changes/" + change.path("changeId").asText() + "/approve", null).need("closing the wall");
        }
        return "behind the wall Priya loses the policy from search, her Shelf and her old answer, and is told only that it is not there";
    }

    private String withheld() throws IOException {
        signIn("daniel");
        signIn("marc");
        String card = newPolicyCard();
        boolean logged = false;
        for (JsonNode line : http.get("daniel", "/api/v1/admin/audit?days=365").need("the audit log").path("lines")) {
            logged |= line.path("action").asText().equals("ripple.run") && line.path("target").asText().equals(card);
        }
        check(logged, "the audit log has no ripple run for the new Edition");
        JsonNode run = http.get("daniel", "/api/v1/ripples/" + card).need("the ripple run");
        check(run.path("withheld").asInt() >= 1, "nothing was withheld, so the boundary rule is not shown");
        PilotClient.Reply publisher = http.get("marc", "/api/v1/ripples/" + card);
        check(publisher.status() == 404, "the publisher can see the ripple run: " + publisher.status());
        return "Daniel sees " + run.path("withheld").asInt() + " edge withheld (no task crosses what its owner may not read); Marc, the publisher, sees no count";
    }

    private String breakGlass() {
        requireS17("priya", "Elena's break-glass read " + S17);
        signIn("elena");
        signIn(PilotBank.APPROVER);
        signIn("daniel");
        String path = "/api/v1/editions?volume=" + enc(PilotBank.MRLP);
        check(http.get("elena", path).status() == 404, "Elena, who administers, reads content without a grant");
        JsonNode asked = http.post("elena", "/api/v1/break-glass",
                Map.of("node", PilotBank.MRLP, "reason", "The tour: an incident needs the limit.", "mode", "APPROVED")).need("asking to break glass");
        http.post(PilotBank.APPROVER, "/api/v1/admin/changes/" + asked.path("changeId").asText() + "/approve", null).need("Daniel's second");
        String card = null;
        for (JsonNode e : http.get("elena", path).need("reading under break-glass")) {
            card = e.path("cardId").asText();
        }
        check(card != null, "the policy shows no Edition under the grant");
        content("elena", card);                     // the text itself: the read a reviewer must see
        String grant = null;
        for (JsonNode g : http.get("elena", "/api/v1/break-glass/mine").need("her grants").path("items")) {
            if (g.path("closedBy").isNull()) {
                grant = g.path("grantId").asText();
            }
        }
        check(grant != null, "there is no open grant");
        http.post("elena", "/api/v1/break-glass/" + grant + "/close", null).need("closing the grant");
        check(http.get("elena", path).status() == 404, "Elena still reads after the grant ended");
        check(http.get("daniel", "/api/v1/break-glass/" + grant + "/reads").need("what she read").toString().contains(PilotBank.MRLP),
                "the reviewer does not see what was read");
        http.post("daniel", "/api/v1/break-glass/" + grant + "/review", Map.of("outcome", "JUSTIFIED", "note", "The tour.")).need("the review");
        return "Elena read nothing until a second person opened a grant; Daniel reviewed what she read";
    }

    private String holdAndDestruction() {
        requireS17("priya", "the hold, the destruction and its certificate " + S17);
        signIn("aisha");
        signIn("daniel");
        signIn("nadia");
        signIn("karl");
        signIn("omar");
        signIn("elena");
        signIn(PilotBank.APPROVER);
        String stamp = stamp();
        // a note made for this stop, so that no document of the bank is ever destroyed by running the tour
        String volume = "cn=Destruction Exercise " + stamp + "," + PilotBank.CREDIT;
        http.post("elena", "/api/v1/stacks", Map.of("parent", PilotBank.CREDIT, "rdn", "cn=Destruction Exercise " + stamp, "type", "VOLUME", "name",
                "Destruction Exercise " + stamp)).need("adding the exercise Volume");
        JsonNode up = http.upload("aisha", "/api/v1/acquisitions?volume=" + enc(volume), "text/markdown",
                "---\ntitle: Destruction exercise\n---\n# Destruction exercise\n\nA note made to be destroyed.\n".getBytes(StandardCharsets.UTF_8),
                Map.of()).need("adding the note");
        String card = up.path("cardId").asText();
        String acquisition = up.path("acquisition").path("acquisitionId").asText();
        until("the Dock", () -> http.get("aisha", "/api/v1/acquisitions/" + acquisition).need("the note").path("state").asText().equals("RUNNING")
                ? null : Boolean.TRUE);
        JsonNode matter = http.post("daniel", "/api/v1/holds", Map.of("code", "TOUR-" + stamp.toUpperCase(java.util.Locale.ROOT), "title", "The tour's matter",
                "scopes", List.of(Map.of("kind", "CARD", "card", card)), "custodians", List.of())).need("placing the hold");
        Map<String, Object> erase = Map.of("basis", "ORDER", "cards", List.of(card));
        PilotClient.Reply refused = http.post("nadia", "/api/v1/erasures", erase);
        check(refused.status() == 409, "a held Edition can be proposed for destruction: " + refused.status());
        JsonNode release = http.post("daniel", "/api/v1/holds/" + matter.path("matterId").asText() + "/release", Map.of("reason", "The tour."))
                .need("releasing the hold");
        http.post(PilotBank.APPROVER, "/api/v1/admin/changes/" + release.path("changeId").asText() + "/approve", null).need("the release");
        String erasure = http.post("nadia", "/api/v1/erasures", erase).need("proposing the erasure").path("erasureId").asText();
        JsonNode approval = http.post("nadia", "/api/v1/erasures/" + erasure + "/approve", null).need("asking for approval");
        http.post(PilotBank.APPROVER, "/api/v1/admin/changes/" + approval.path("changeId").asText() + "/approve", null).need("the approval");
        JsonNode destroyed = http.post("karl", "/api/v1/erasures/" + erasure + "/editions/" + card + "/destroy", null).need("Karl's destruction");
        JsonNode certificate = http.get("omar", "/api/v1/certificates/" + destroyed.path("certificateId").asText()).need("the certificate");
        check(certificate.path("verified").asBoolean(), "the certificate does not verify");
        return "a held Edition cannot be destroyed; released, Karl destroys it and Omar verifies the certificate";
    }

    private String dsar() {
        requireS17("priya", "Nadia's DSAR case " + S17);
        signIn("nadia");
        signIn(PilotBank.APPROVER);
        JsonNode made = http.post("nadia", "/api/v1/dsar/cases", Map.of("names", List.of(PilotBank.DSAR_SUBJECT), "reason", "The tour."))
                .need("opening the case");
        String id = made.path("caseId").asText();
        http.get(PilotBank.APPROVER, "/api/v1/dsar/cases/" + id + "/subject").need("reading the subject");
        http.post(PilotBank.APPROVER, "/api/v1/admin/changes/" + made.path("changeId").asText() + "/approve", null).need("the case's approval");
        JsonNode hits = until("the search", () -> {
            JsonNode h = http.get("nadia", "/api/v1/dsar/cases/" + id + "/hits").need("the hits").path("hits");
            return h.size() > 0 ? h : null;
        });
        // three places, two she may read, the third routed to its owner as a review (S18 review, non-blocking 6)
        Set<String> places = new java.util.TreeSet<>(), readable = new java.util.TreeSet<>(), routed = new java.util.TreeSet<>();
        for (JsonNode h : hits) {
            String place = h.path("callNumber").asText() + "@" + h.path("edition").asText();
            places.add(place);
            if (h.path("readable").asBoolean()) {
                readable.add(place);
            } else if (!h.path("review").isMissingNode() && !h.path("review").isNull()) {
                routed.add(place);
            }
        }
        http.post("nadia", "/api/v1/dsar/cases/" + id + "/close", null).need("closing the case");
        check(places.size() == 3 && readable.size() == 2 && routed.size() == 1 && !readable.containsAll(routed),
                "the case does not show three places, two readable and one routed to its owner: " + hits);
        return "Nadia's case finds three places, reads two and routes the third to its owner, named without its words";
    }

    private String cardsAndReports() throws IOException {
        signIn("vera");
        String id = null;
        for (JsonNode c : http.get("vera", "/api/v1/models/cards").need("the model cards").path("cards")) {
            if (c.path("state").asText().equals("APPROVED")) {
                id = c.path("cardId").asText();
            }
        }
        if (id == null && state("llm-policy") == null) {
            throw new NotHere(NO_ANSWERS + "there is no model card or exam report to open.");
        }
        check(id != null, "no model card is approved");
        String run = null;
        for (JsonNode r : http.get("vera", "/api/v1/models/cards/" + id).need("the card").path("examRuns")) {
            if (r.path("state").asText().equals("PASSED")) {
                run = r.path("runId").asText();
            }
        }
        check(run != null, "the approved card shows no passed exam run");
        JsonNode report = http.get("vera", "/api/v1/exams/runs/" + run + "/report").need("the report");
        check(!report.path("signature").asText().isBlank() && !report.path("signingKeyId").asText().isBlank(), "the report is not signed");
        return "Vera opens the approved card and its signed exam report";
    }

    private String agent() {
        signIn("priya");
        // an agent has no password: it is Priya's program, and the token below is its identity, as an access key would be
        String agent = PilotBank.AGENT;
        Set<String> priyas = volumes(search("priya", "limit", null));
        Set<String> agents = volumes(search(agent, "limit", null));
        check(!agents.isEmpty(), "the agent finds nothing at all");
        check(priyas.containsAll(agents), "the agent reads something Priya does not");
        for (String v : agents) {
            check(v.endsWith(PilotBank.MARKET), "the agent reads outside its own role: " + v);
        }
        check(priyas.stream().anyMatch(v -> v.endsWith(PilotBank.CREDIT)), "Priya should find credit limits that the agent does not");
        String shelf = shelf("priya", PilotBank.SHELF_MARKET);
        PilotClient.Reply room = http.post(agent, "/api/v1/reading-rooms/" + shelf + "/ask",
                Map.of("question", PilotBank.VAR_QUESTION, "askKey", "tour-" + stamp()));
        check(room.status() == 404, "the agent was let into the Reading Room: " + room.status());
        signIn(PilotBank.ADMIN);
        for (JsonNode a : http.get(PilotBank.ADMIN, "/api/v1/admin/people/priya").need("Priya's roles").path("roles")) {
            // the administrator's role the kit gave her to sponsor the agent has ended (S18 review ruling 5)
            check(!(a.path("role").asText().equals("admin") && a.path("validTo").isNull()), "Priya still holds an administrator's role");
        }
        return "Priya's agent finds what she finds less what it may not read, and is not let into the Reading Room";
    }

    // ------------------------------------------------------------------------------------------------------------------------- helpers

    private void signIn(String who) {
        try {
            String password = home.readSignIns().get(who);
            check(password != null, "sign-ins.txt has no line for " + who);
            http.signIn(who, password);
        } catch (IOException e) {
            throw new IllegalStateException("sign-ins.txt cannot be read", e);
        }
    }

    private void requireS17(String who, String why) {
        signIn(who);
        if (http.get(who, "/api/v1/break-glass/mine").status() == 404) {
            throw new NotHere(why);
        }
    }

    private void requireAnswers(String what) {
        if (state("priya-answer") == null) {
            throw new NotHere(NO_ANSWERS + what);
        }
    }

    /** What the seed recorded under {@code key}, or null. */
    private String state(String key) {
        try {
            if (!Files.isRegularFile(home.state())) {
                return null;
            }
            ObjectNode s = (ObjectNode) PilotHome.JSON.readTree(home.state().toFile());
            return s.path("done").path(key).asText(null);
        } catch (IOException e) {
            throw new IllegalStateException("the seed's state file cannot be read", e);
        }
    }

    private String newPolicyCard() {
        String card = state("card:market-risk/market-risk-limits-policy/@5.md");
        check(card != null, "the new limits policy was never published: run seed");
        return card;
    }

    /** Every quote of an answer's sentences. */
    private static List<String> quotes(JsonNode answer) {
        List<String> out = new ArrayList<>();
        for (JsonNode sentence : answer.path("sentences")) {
            for (JsonNode c : sentence.path("cites")) {
                if (!c.path("quote").asText().isBlank()) {
                    out.add(c.path("quote").asText());
                }
            }
        }
        return out;
    }

    private String currentAnswer() {
        JsonNode mine = http.get("priya", "/api/v1/reading-rooms/answers").need("her answers").path("answers");
        return mine.size() == 0 ? null : mine.get(0).path("answerId").asText();
    }

    private JsonNode search(String who, String query, String validAt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", query);
        body.put("limit", 50);
        if (validAt != null) {
            body.put("validAt", validAt);
        }
        return http.post(who, "/api/v1/search", body).need("searching").path("hits");
    }

    private static Set<String> volumes(JsonNode hits) {
        Set<String> out = new HashSet<>();
        hits.forEach(h -> out.add(h.path("volume").asText()));
        return out;
    }

    private String currentCard(String who, JsonNode hits, String volume) {
        for (JsonNode h : hits) {
            if (h.path("volume").asText().equals(volume)) {
                return h.path("cardId").asText();
            }
        }
        throw new AssertionError(who + "'s search finds no Edition of " + volume);
    }

    private String content(String who, String card) {
        PilotClient.Reply r = http.get(who, "/api/v1/editions/" + card + "/content");
        check(r.ok(), "the passage does not open: " + r.why());
        return r.text();
    }

    private String shelf(String who, String name) {
        String id = PilotSeed.shelfId(http, who, name);
        check(id != null, who + " sees no Shelf " + name);
        return id;
    }

    private JsonNode ask(String who, String shelf, String question, String validAt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("question", question);
        body.put("askKey", "tour-" + UUID.randomUUID());
        if (validAt != null) {
            body.put("validAt", validAt);
        }
        return http.post(who, "/api/v1/reading-rooms/" + shelf + "/ask", body).need("asking the Librarian");
    }

    private void quoteTask(String who, String document) {
        until(who + "'s task", () -> {
            for (JsonNode t : http.get(who, "/api/v1/tasks").need("the tasks").path("items")) {
                if (t.path("kind").asText().equals("ripple.quote") && t.path("callNumber").asText().equals(document)
                        && t.path("source").path("callNumber").asText().equals(PilotBank.MRLP)) {
                    return Boolean.TRUE;
                }
            }
            return null;
        });
    }

    /** Whether the JSON holds this number, as a number or as its text, anywhere. */
    private static boolean has(JsonNode n, BigDecimal value) {
        if (n.isNumber()) {
            return n.decimalValue().compareTo(value) == 0;
        }
        if (n.isTextual()) {
            try {
                return new BigDecimal(n.asText()).compareTo(value) == 0;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        for (JsonNode child : n) {
            if (has(child, value)) {
                return true;
            }
        }
        return false;
    }

    private static String stamp() {
        return Long.toString(Instant.now().toEpochMilli(), 36);
    }

    private static void check(boolean ok, String otherwise) {
        if (!ok) {
            throw new AssertionError(otherwise);
        }
    }

    private static <T> T until(String what, Supplier<T> ready) {
        Instant until = Instant.now().plus(WAIT);
        while (true) {
            T t = ready.get();
            if (t != null) {
                return t;
            }
            if (Instant.now().isAfter(until)) {
                throw new AssertionError("still waiting for " + what);
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted");
            }
        }
    }
}
