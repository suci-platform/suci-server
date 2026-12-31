// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.pilot;

import static com.ash.suci.eval.pilot.PilotBank.ADMIN;
import static com.ash.suci.eval.pilot.PilotBank.APPROVER;
import static com.ash.suci.eval.pilot.PilotClient.enc;

import com.ash.suci.core.CallNumber;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Makes Bank of Example through the product's doors only (S18 contract §1): every node, document, grant and card goes over HTTP, and every
 * grant is proposed by one administrator and approved by the other. Each finished step is written to {@code state.json}, so a second seed
 * changes nothing and a killed one carries on; steps also tolerate finding their work already done, for the step that was killed halfway.
 * What this server cannot do is collected as "owed" sentences and never faked. Single-threaded.
 */
public final class PilotSeed {

    /** The language model the server answers with, and the {@code models.lock} entry its card is written from. */
    public record Llm(String model, JsonNode lockEntry) {
    }

    private static final String REASON = "Pilot demo data: Bank of Example.";
    private static final Duration WAIT = Duration.ofHours(12);

    private final PilotHome home;
    private final PilotClient http;
    private final Llm llm;
    private final boolean replay;
    private final Consumer<String> say;
    private final List<String> owed = new ArrayList<>();
    private ObjectNode state;

    public PilotSeed(PilotHome home, PilotClient http, Llm llm, boolean replay, Consumer<String> say) {
        this.home = home;
        this.http = http;
        this.llm = llm;
        this.replay = replay;
        this.say = say;
    }

    /** The one test document made to fail the ontology (a limit scope of DESK), which the gate must hold. */
    public static final String FX_DESK = "market-risk/fx-desk-limits/@1.md";

    /** Seeds what is not seeded yet; returns what is owed, one sentence each. */
    public List<String> run() throws IOException {
        state = Files.isRegularFile(home.state()) ? (ObjectNode) PilotHome.JSON.readTree(home.state().toFile()) : PilotHome.JSON.createObjectNode();
        Map<String, String> passwords = home.readSignIns();
        http.signIn(ADMIN, passwords.get(ADMIN));
        http.signIn(APPROVER, passwords.get(APPROVER));
        boolean s17 = http.get(ADMIN, "/api/v1/break-glass/mine").status() != 404;

        say.accept("Making the directory");
        tree();
        ontology();
        once("embed-policy", () -> apply(http.put(ADMIN, "/api/v1/embed-policies",
                Map.of("node", PilotBank.LIBRARY, "maxResidency", "local", "locked", false, "reason", REASON)), "the embedding policy"));
        say.accept("Adding the people and their roles");
        people();
        say.accept("Acquiring the documents, oldest first");
        documents();
        owners();
        shelves();
        reviewWorkflow(s17);
        boolean answers = model();
        if (answers) {
            ask();
        }
        say.accept("Publishing the new Market Risk Limits Policy");
        newPolicy(s17);
        agent();
        records(s17);
        return owed;
    }

    public List<String> owed() {
        return owed;
    }

    // ---------------------------------------------------------------------------------------------------------------------------- state

    private boolean done(String key) {
        return state.path("done").has(key);
    }

    private String recorded(String key) {
        return state.path("done").path(key).asText(null);
    }

    private void record(String key, String value) {
        state.withObjectProperty("done").put(key, value);
        try {
            PilotHome.replace(home.state(), PilotHome.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(state), false);
        } catch (IOException e) {
            throw new IllegalStateException("cannot write the seed's state file", e);
        }
    }

    private void once(String key, Runnable work) {
        if (!done(key)) {
            work.run();
            record(key, "done");
        }
    }

    /** A change that was applied at once, or proposed and then approved by the second administrator. */
    private void apply(PilotClient.Reply r, String what) {
        JsonNode body = r.need(what);
        if (r.status() == 202 || body.path("state").asText().equals("PROPOSED")) {
            approve(APPROVER, body.path("changeId").asText(), what);
        }
    }

    private void approve(String approver, String change, String what) {
        http.post(approver, "/api/v1/admin/changes/" + change + "/approve", Map.of()).need("approving " + what);
    }

    // ------------------------------------------------------------------------------------------------------------------------ directory

    private void tree() {
        node(null, PilotBank.LIBRARY, "LIBRARY", "Bank of Example");
        for (String wing : List.of(PilotBank.RISK, PilotBank.FINANCE, PilotBank.COMPLIANCE, PilotBank.BOARD)) {
            node(PilotBank.LIBRARY, wing, "WING", own(wing));
        }
        node(PilotBank.RISK, PilotBank.MARKET, "STACK", "Market Risk");
        node(PilotBank.RISK, PilotBank.CREDIT, "STACK", "Credit Risk");
    }

    private static String own(String callNumber) {
        return CallNumber.parse(callNumber).rdns().getFirst().value();
    }

    private void node(String parent, String at, String type, String name) {
        if (done("node:" + at)) {
            return;
        }
        if (!http.get(ADMIN, "/api/v1/stacks?under=" + enc(at)).ok()) {
            String rdn = parent == null ? at : at.substring(0, at.length() - parent.length() - 1);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("parent", parent);
            body.put("rdn", rdn);
            body.put("type", type);
            body.put("name", name);
            http.post(ADMIN, "/api/v1/stacks", body).need("adding " + at);
        }
        record("node:" + at, "done");
    }

    /**
     * The test ontology (suci-testdata 0.2.0) and its ERM module, published and bound at the bank's Library through maker-checker (S18 review
     * ruling 2): its Document takes the test documents' own front matter (call_number, edition, note, change_note), so the gate holds only
     * the document made to fail, FX Desk Limits (a limit scope of DESK, which the ontology does not allow). The ERM module declares the Risk
     * Appetite Statement's class, so both are bound. Bound before the documents are acquired, so the Dock's gate judges every one of them.
     */
    private void ontology() {
        owed.add("The jurisdiction packs are skeletons with no content, so none is loaded.");
        for (String name : List.of("suci-test-bundle.json", "suci-test-erm-bundle.json")) {
            once("ontology:" + name, () -> {
                byte[] bundle;
                try (InputStream in = PilotSeed.class.getResourceAsStream("/pilot/" + name)) {
                    bundle = in.readAllBytes();
                } catch (IOException | NullPointerException e) {
                    throw new IllegalStateException("the pilot's ontology is not packaged", e);
                }
                JsonNode b;
                try {
                    b = PilotHome.JSON.readTree(bundle);
                } catch (IOException e) {
                    throw new IllegalStateException("the pilot's ontology cannot be read", e);
                }
                PilotClient.Reply published = http.upload(ADMIN, "/api/v1/ontologies", "application/json", bundle, Map.of());
                if (published.status() != 409) {
                    published.need("publishing the ontology");
                }
                apply(http.put(ADMIN, "/api/v1/stacks/ontologies", Map.of("at", PilotBank.LIBRARY, "ontologyIri", b.path("ontologyIri").asText(),
                        "versionIri", b.path("versionIri").asText())), "binding the ontology");
            });
        }
    }

    // --------------------------------------------------------------------------------------------------------------------------- people

    private void people() throws IOException {
        for (PilotBank.Person p : PilotBank.PEOPLE) {
            person(p.id(), p.name(), "USER");
            if (!home.readSignIns().containsKey(p.id())) {
                // the password comes back once and goes straight into the owner-only file; it is never printed
                JsonNode made = http.post(ADMIN, "/api/v1/admin/people/" + p.id() + "/demo-password", null).need("the password of " + p.id());
                home.addSignIn(p.id(), made.path("password").asText());
            }
            for (PilotBank.Grant g : p.grants()) {
                grant(p.id(), g.role(), g.scope());
            }
        }
    }

    private void person(String id, String name, String kind) {
        once("person:" + id, () -> {
            PilotClient.Reply r = http.post(ADMIN, "/api/v1/admin/people", Map.of("id", id, "kind", kind, "name", name));
            if (r.status() != 409) {
                r.need("adding " + id);
            }
        });
    }

    private void grant(String who, String role, String scope) {
        String key = "role:" + who + ":" + role + ":" + scope;
        if (done(key)) {
            return;
        }
        // a grant proposed just before the kit was killed waits for its second person: approve that one rather than propose another
        for (JsonNode c : http.get(APPROVER, "/api/v1/admin/changes?state=PROPOSED&kind=role.assign").need("the waiting grants").path("changes")) {
            if (who.equals(c.path("subject").asText()) && c.path("summary").asText().contains(role)) {
                approve(APPROVER, c.path("changeId").asText(), role + " for " + who);
            }
        }
        if (held(who, role, scope) == null) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("principal", who);
            body.put("role", role);
            body.put("scope", scope);
            body.put("reason", REASON);
            PilotClient.Reply r = http.post(ADMIN, "/api/v1/admin/roles/assignments", body);
            if (r.status() == 404 && r.body().path("detail").asText().contains("role")) {
                owed.add("The role " + role + " is not on this server, so " + who + " does not have it (rests on S17).");
                return;
            }
            apply(r, role + " for " + who);
        }
        record(key, "done");
    }

    /** The assignment id when this person holds the role at exactly this scope now, else null. */
    private String held(String who, String role, String scope) {
        JsonNode person = http.get(ADMIN, "/api/v1/admin/people/" + who).need("reading " + who);
        for (JsonNode a : person.path("roles")) {
            String at = a.path("scope").asText("");
            boolean same = scope == null ? at.isBlank() : at.equals(scope) || at.equals(CallNumber.parse(scope).ltree());
            if (a.path("role").asText().equals(role) && same && a.path("validTo").isNull()) {
                return a.path("assignmentId").asText();
            }
        }
        return null;
    }

    // ------------------------------------------------------------------------------------------------------------------------ documents

    private static boolean newPolicyDoc(PilotBank.Doc d) {
        return d.key().equals("market-risk/market-risk-limits-policy/@5.md");
    }

    private void documents() throws IOException {
        for (PilotBank.Doc d : PilotBank.documents()) {
            if (!newPolicyDoc(d)) {
                acquire(d, false);
            }
        }
    }

    private void acquire(PilotBank.Doc d, boolean mayWaitForReview) {
        if (done("doc:" + d.key())) {
            return;
        }
        CallNumber volume = CallNumber.parse(d.volume());
        String stack = volume.parent().toString();
        String wing = volume.parent().parent().toString();
        if (stack.startsWith("ou=General,")) {
            node(wing, stack, "STACK", "General");
        } else if (!stack.equals(PilotBank.MARKET) && !stack.equals(PilotBank.CREDIT)) {
            node(wing, stack, "STACK", own(stack));
        }
        node(stack, d.volume(), "VOLUME", own(d.volume()));
        StringBuilder path = new StringBuilder("/api/v1/acquisitions?volume=").append(enc(d.volume())).append("&fileName=")
                .append(enc(own(d.volume()) + ".md")).append("&classification=").append(enc(d.classification()));
        path.append("&effectiveAt=").append(enc(d.effectiveAt(Instant.now()).toString()));
        JsonNode up = http.upload(d.uploader(), path.toString(), "text/markdown", d.text().getBytes(StandardCharsets.UTF_8),
                Map.of("Idempotency-Key", "pilot:" + d.key())).need("acquiring " + d.key());
        String acquisition = up.path("acquisition").path("acquisitionId").asText();
        String[] last = {"RUNNING"};
        await("the Dock to finish " + d.volume(), () -> {
            last[0] = http.get(d.uploader(), "/api/v1/acquisitions/" + acquisition).need("the progress of " + d.key()).path("state").asText();
            return !last[0].equals("RUNNING") || mayWaitForReview && reviewRun(d.uploader(), up.path("cardId").asText()) != null;
        });
        if (last[0].equals("FAILED")) {
            throw new IllegalStateException("the Dock failed on " + d.key());
        }
        if (last[0].equals("HELD")) {
            say.accept("  held by the Dock's gate: " + d.volume());
            if (!d.key().equals(FX_DESK)) {                 // FX Desk Limits is made to fail the ontology: its hold is the story, not a debt
                owed.add(d.volume() + " is held by the Dock's gate.");
            }
        }
        record("card:" + d.key(), up.path("cardId").asText());
        record("doc:" + d.key(), last[0]);
    }

    private void owners() {
        owner("marc", PilotBank.MONITORING_SHEET, "marc");
        owner("marc", PilotBank.ESCALATION_SHEET, "aisha");
        owner("aisha", PilotBank.CREDIT_SHEET, "sam");
    }

    private void owner(String by, String volume, String owner) {
        once("owner:" + volume, () -> {
            String id = http.get(by, "/api/v1/stacks?under=" + enc(volume)).need("reading " + volume).path("node").path("nodeId").asText();
            http.put(by, "/api/v1/volumes/" + id + "/owner", Map.of("person", owner)).need("naming the owner of " + volume);
        });
    }

    private void shelves() {
        shelf(PilotBank.SHELF_MARKET, "The Market Risk limits policy.", PilotBank.MRLP);
        shelf(PilotBank.SHELF_CREDIT, "The counterparty credit policy.", PilotBank.CCP);
    }

    private void shelf(String name, String description, String member) {
        once("shelf:" + name, () -> {
            String id = shelfId(http, "aisha", name);
            if (id == null) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("kind", "SHELF");
                body.put("home", PilotBank.RISK);
                body.put("name", name);
                body.put("description", description);
                body.put("mode", "STATIC");
                id = http.post("aisha", "/api/v1/shelves", body).need("making the Shelf " + name).path("id").asText();
            }
            PilotClient.Reply r = http.post("aisha", "/api/v1/shelves/" + id + "/members",
                    Map.of("members", List.of(Map.of("node", member, "effect", "INCLUDE"))));
            if (r.status() != 409) {
                r.need("filling the Shelf " + name);
            }
        });
    }

    static String shelfId(PilotClient http, String who, String name) {
        for (JsonNode s : http.get(who, "/api/v1/shelves?limit=100").need("the Shelves").path("shelves")) {
            if (s.path("name").asText().equals(name)) {
                return s.path("id").asText();
            }
        }
        return null;
    }

    // ------------------------------------------------------------------------------------------------------------------ the Librarian

    /** The local answering model's card, examined on this machine and approved by a second validator; false when the pilot has no answers. */
    private boolean model() {
        if (llm == null) {
            owed.add("No local language model is in the models folder, so there is no model card, no exam and no Reading Room answer.");
            return false;
        }
        if (replay) {
            owed.add("This server's exam API takes no replay cache, so the card's exam is owed and no model card is approved (--replay).");
            return false;
        }
        once("llm-policy", () -> apply(http.put(ADMIN, "/api/v1/llm/policies", Map.of("node", PilotBank.LIBRARY, "purpose", "ANSWER",
                "enabled", true, "maxResidency", "local", "locked", false, "queueAfterPublish", false, "reason", REASON)), "the answering policy"));
        once("llm-budget", () -> apply(http.put(ADMIN, "/api/v1/llm/budgets",
                Map.of("purpose", "ANSWER", "period", "DAY", "maxTokens", 2_000_000, "reason", REASON)), "the answering budget"));
        JsonNode card = card();
        String id = card.path("cardId").asText();
        if (!card.path("state").asText().equals("APPROVED")) {
            if (!examined(id)) {
                owed.add("The model card's exam did not pass on this machine, so the card is not approved and there is no Reading Room answer.");
                return false;
            }
            PilotClient.Reply r = http.post("vera", "/api/v1/models/cards/" + id + "/propose", Map.of("action", "approve", "reason", REASON));
            if (r.status() == 409) {
                for (JsonNode c : http.get("victor", "/api/v1/admin/changes?state=PROPOSED&kind=model.card.approve").need("waiting cards")
                        .path("changes")) {
                    approve("victor", c.path("changeId").asText(), "the model card");
                }
            } else {
                approve("victor", r.need("proposing the model card").path("changeId").asText(), "the model card");
            }
        }
        // a signed report opens only to someone who reads the whole exam Library; the server made that node when the run was queued
        // (S18 review ruling 4); who reads reports is the bank's own maker-checker decision, and the kit gives it to the validator
        grant("vera", "reader", "o=Library Exam");
        return true;
    }

    private JsonNode card() {
        for (JsonNode c : http.get("vera", "/api/v1/models/cards?model=" + enc(llm.model())).need("the model cards").path("cards")) {
            if (!c.path("state").asText().equals("RETIRED")) {
                return c;
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", llm.model());
        body.put("kind", "LLM");
        body.put("lockEntry", llm.lockEntry());
        body.put("intendedUse", "Answering a reader's question from the passages that reader may read, on the pilot bank.");
        body.put("outOfScopeUse", "Any decision about a customer, and any use outside the pilot.");
        body.put("limits", "Answers in English are the ones examined; every sentence must carry a verbatim quote or it is dropped.");
        body.put("trainingData", "As the publisher of the model states; Sūci trains nothing.");
        body.put("riskTier", "MEDIUM");
        body.put("owner", "Vera");
        body.put("monitoring", "Every call is recorded; the Library Exam is run again before a new version is approved.");
        body.put("humanOversight", "A reader sees the quoted passages beside each sentence and opens them.");
        body.put("languages", List.of("en"));
        body.put("usages", List.of("ANSWER"));
        return http.post("vera", "/api/v1/models/cards", body).need("writing the model card");
    }

    private boolean examined(String card) {
        String run = null;
        for (JsonNode r : http.get("vera", "/api/v1/exams/runs?card=" + card).need("the exam runs").path("runs")) {
            String s = r.path("state").asText();
            if (s.equals("PASSED")) {
                return true;
            }
            if (s.equals("QUEUED") || s.equals("RUNNING")) {
                run = r.path("runId").asText();
            }
        }
        if (run == null) {
            run = http.post("vera", "/api/v1/exams/librarian-v1/runs", Map.of("cardId", card)).need("starting the exam").path("runId").asText();
        }
        say.accept("Examining the model on this machine; waiting for the exam to finish");
        String id = run;
        String[] last = {""};
        await("the model's exam", () -> {
            last[0] = http.get("vera", "/api/v1/exams/runs/" + id).need("the exam run").path("state").asText();
            return !last[0].equals("QUEUED") && !last[0].equals("RUNNING");
        });
        return last[0].equals("PASSED");
    }

    /** Priya's question before the policy changes: her answer is the one that later receives the notice. */
    private void ask() {
        if (done("priya-answer")) {
            return;
        }
        String shelf = shelfId(http, "priya", PilotBank.SHELF_MARKET);
        JsonNode a = http.post("priya", "/api/v1/reading-rooms/" + shelf + "/ask",
                Map.of("question", PilotBank.VAR_QUESTION, "askKey", "pilot-seed-var")).need("Priya's first question");
        if (!a.path("result").asText().equals("ANSWERED")) {
            owed.add("Priya's first question was not answered (" + a.path("result").asText() + "), so no notice can reach her.");
        }
        // the answer's id, so stop 5 asserts the notice reaches this answer and no other (S18 review, non-blocking 6)
        record("priya-answer", a.path("answerId").asText("done"));
    }

    // ------------------------------------------------------------------------------------------------------------------- the new policy

    /** S17's review step: a second person releases what Marc publishes. */
    private void reviewWorkflow(boolean s17) {
        if (!s17) {
            owed.add("The review step (Aisha approves Marc's new Edition) rests on S17, not on this server.");
            return;
        }
        once("review-binding", () -> {
            String definition = null;
            for (JsonNode d : http.get("elena", "/api/v1/workflows").need("the workflows").path("items")) {
                if (d.path("code").asText().equals("pilot-review")) {
                    definition = d.path("definitionId").asText();
                }
            }
            if (definition == null) {
                definition = http.post("elena", "/api/v1/workflows",
                        Map.of("code", "pilot-review", "steps", List.of(Map.of("permission", "content.curate", "people", 1))))
                        .need("defining the review").path("definitionId").asText();
            }
            apply(http.post("elena", "/api/v1/workflows/bindings", Map.of("node", PilotBank.MRLP, "definition", definition, "reason", REASON)),
                    "binding the review");
        });
    }

    private String reviewRun(String who, String card) {
        PilotClient.Reply r = http.get(who, "/api/v1/workflows/runs?state=open");
        if (r.ok()) {
            for (JsonNode run : r.body().path("items")) {
                if (run.path("cardId").asText().equals(card)) {
                    return run.path("runId").asText();
                }
            }
        }
        return null;
    }

    private void newPolicy(boolean s17) throws IOException {
        for (PilotBank.Doc d : PilotBank.documents()) {
            if (!newPolicyDoc(d)) {
                continue;
            }
            acquire(d, s17);
            if (s17) {
                once("review:" + d.key(), () -> {
                    String run = reviewRun("aisha", recorded("card:" + d.key()));
                    if (run != null) {
                        http.post("aisha", "/api/v1/workflows/runs/" + run + "/approve", null).need("Aisha's approval");
                    }
                });
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------------------------- agent

    /**
     * An agent's sponsor is whoever creates it, so Priya must create hers: she is made administrator of the Library for that one step (it
     * carries no content), and the grant is ended again at once.
     */
    private void agent() {
        if (!done("agent")) {
            if (!http.get(ADMIN, "/api/v1/admin/people/" + PilotBank.AGENT).ok()) {
                // a reader cannot sponsor an agent without an administrator's role (LIMITS): the kit grants it for this one step and
                // always ends it, whatever the step does (S18 review ruling 5)
                grant("priya", "admin", PilotBank.LIBRARY);
                try {
                    http.post("priya", "/api/v1/admin/people",
                            Map.of("id", PilotBank.AGENT, "kind", "AGENT", "name", "Priya's assistant", "library", PilotBank.LIBRARY))
                            .need("adding Priya's agent");
                } finally {
                    endAdmin();
                }
            }
            record("agent", "done");
        }
        endAdmin();
        grant(PilotBank.AGENT, "reader", PilotBank.MARKET);
    }

    /** Ends Priya's one-step administrator role, if she holds it. */
    private void endAdmin() {
        String admin = held("priya", "admin", PilotBank.LIBRARY);
        if (admin != null) {
            http.post(ADMIN, "/api/v1/admin/roles/assignments/" + admin + "/end", null).need("ending Priya's administrator role");
        }
    }

    // ---------------------------------------------------------------------------------------------------------------------- S17 items

    /** One retention schedule and one wall, on parts of the Library the other stops do not use. Holds, DSAR and break-glass are the tour's. */
    private void records(boolean s17) {
        if (!s17) {
            owed.add("The wall, the retention schedule, holds, DSAR and break-glass rest on S17, not on this server.");
            return;
        }
        once("retention", () -> {
            apply(http.post("daniel", "/api/v1/retention/schedules", Map.of("code", "PILOT-7Y", "period", "P7Y", "trigger", "PUBLISHED",
                    "action", "REVIEW", "citation", "Demo schedule of Bank of Example.", "reason", REASON)), "the retention schedule");
            for (JsonNode s : http.get("daniel", "/api/v1/retention/schedules").need("the schedules").path("items")) {
                if (s.path("code").asText().equals("PILOT-7Y")) {
                    apply(http.post("daniel", "/api/v1/retention/bindings",
                            Map.of("node", PilotBank.COMPLIANCE, "schedule", s.path("scheduleId").asText(), "reason", REASON)), "the binding");
                }
            }
        });
        once("wall", () -> http.post("elena", "/api/v1/walls", Map.of("code", "PILOT-BOARD", "nodes", List.of(PilotBank.BOARD),
                "reason", "The Board's papers.")).need("the wall around the Board"));
    }

    // ---------------------------------------------------------------------------------------------------------------------------- waits

    private void await(String what, BooleanSupplier ready) {
        Instant until = Instant.now().plus(WAIT);
        Instant next = Instant.now().plusSeconds(30);
        while (!ready.getAsBoolean()) {
            if (Instant.now().isAfter(until)) {
                throw new IllegalStateException("gave up waiting for " + what + "; run seed again to carry on");
            }
            if (Instant.now().isAfter(next)) {
                say.accept("  still waiting for " + what);
                next = Instant.now().plusSeconds(30);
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
