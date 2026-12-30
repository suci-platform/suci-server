// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.librarian;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.identity.Tokens;
import com.ash.suci.eval.bench.Stats;
import com.ash.suci.eval.exam.Corpus;
import com.ash.suci.eval.exam.Exam;
import com.ash.suci.eval.exam.ExamRunner;
import com.ash.suci.eval.exam.LibrarianExam;
import com.ash.suci.eval.exam.LibrarianProvider;
import com.ash.suci.llm.Gateway;
import com.ash.suci.llm.Hashes;
import com.ash.suci.llm.LlmGateway.Purpose;
import com.ash.suci.llm.LlmGateway.Residency;
import com.ash.suci.llm.Prompt;
import com.ash.suci.llm.spi.ProviderInfo;
import com.ash.suci.llm.store.LlmBudgets;
import com.ash.suci.llm.store.LlmPolicies;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.SchemaFile;
import com.ash.suci.shelves.NodeScope;
import com.ash.suci.shelves.PgShelves;
import com.ash.suci.shelves.TypeExpander;
import com.ash.suci.shelves.Viewer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariDataSource;
import java.io.BufferedWriter;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The S14 bench (contract §7, §8): the Librarian on the bundled model, through the real server over HTTP. Four phases, each recorded and none
 * gating (owner decision: performance does not gate in R2 or R3):
 *
 * <ul>
 * <li>{@code latency}: at the product's settings, the search that gives the passages, the first answer sentence and the full answer, p95 each,
 * against "under 3 s to first token". The answer is sent only when it is wholly checked, so these are measured on the event stream as sent.</li>
 * <li>{@code replay}: recorded answers replayed on the same image give SAME; a changed template, passage or seed gives DIFFERENT.</li>
 * <li>{@code kill}: an ask whose server process is killed mid-call, retried with its askKey on another node, is charged once.</li>
 * <li>{@code audit}: at least 2,000 model answers over generated items, every kept sentence audited by QuoteAudit from the raw text
 * (LibrarianExam; the exam review's B3).</li>
 * </ul>
 *
 * <p>Every ask of latency, replay and kill also counts the stale-Edition figure: each Volume of the Shelf has three Editions, and no passage
 * or cite may name a superseded one. The bench creates its own database and drops it. Run it with {@code suci-eval/bin/s14-bench.sh}.
 */
class LibrarianBenchRun {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SECRET = "s14-bench-token-secret-0123456789abcdef";
    private static final int EDITIONS_PER_VOLUME = 3;
    private static final String[] TOPICS = {"liquidity coverage ratio", "counterparty limit", "review interval", "capital target",
            "breach reporting time", "collateral haircut", "record retention period", "daily value-at-risk limit"};

    private Map<String, String> a;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(10)).build();
    private final Map<String, Object> figures = new LinkedHashMap<>();
    private String admin, user, password, db, url;
    private Path scratch, home, out;
    private ConfigurableApplicationContext app;
    private int port;
    private UUID shelf;
    private final Set<String> currentCards = new LinkedHashSet<>();
    private int staleAsks, stalePassagesSeen, stalePassagesStale, staleCitesSeen, staleCitesStale;

    @Test
    void run() throws Exception {
        String args = System.getProperty("suci.bench.args");
        assumeTrue(args != null && args.contains("--s14"), "not asked for: pass -Dsuci.bench.args=\"--s14 ...\"");
        a = new HashMap<>();
        String[] v = args.trim().split("\\s+");
        for (int i = 0; i < v.length; i++) {
            if (!v[i].equals("--s14")) {
                a.put(v[i].substring(2), v[++i]);
            }
        }
        go();
    }

    private String opt(String k, String d) {
        return a.getOrDefault(k, d);
    }

    private int num(String k, int d) {
        return Integer.parseInt(opt(k, String.valueOf(d)));
    }

    private static void say(String s) {
        System.err.println("s14-bench " + Instant.now() + " " + s);
    }

    // ----------------------------------------------------------------------------------------------------------------------------- driver

    private void go() throws Exception {
        admin = opt("db-url", "jdbc:postgresql://localhost:55432/postgres");
        user = opt("db-user", "postgres");
        password = opt("db-password", System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "t"));
        scratch = Path.of(opt("scratch", System.getProperty("user.home") + "/suci-bench-scratch/s14-bench"));
        out = Path.of(opt("out", scratch.resolve("result").toString()));
        Files.createDirectories(out);
        home = scratch.resolve("server-home");
        deleteTree(home);
        Files.createDirectories(home);
        Set<String> phases = Set.of(opt("phases", "latency,replay,kill,audit").split(","));
        byte[] r = new byte[6];
        new SecureRandom().nextBytes(r);
        db = "suci_s14bench_" + HexFormat.of().formatHex(r);
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + db + "$1");
        Thread hook = new Thread(this::drop);
        Runtime.getRuntime().addShutdownHook(hook);
        loadEarlier();
        try {
            try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
                st.execute("CREATE DATABASE " + db);
            }
            try (Connection c = DriverManager.getConnection(url, user, password)) {
                SchemaFile.build(c);
            }
            seed();
            start(num("passages", 12));
            card();
            world();
            if (phases.contains("latency")) {
                record("latency", latency());
            }
            if (phases.contains("replay") || phases.contains("kill") || phases.contains("audit")) {
                stop();
                // short prompts from here on: the runs need answers, not the product's latency
                start(num("short-passages", 3));
            }
            if (phases.contains("replay")) {
                record("replay", replay());
            }
            if (phases.contains("kill")) {
                record("killAndRetry", kill());
            }
            if (staleAsks > 0) {
                record("staleEditions", stale());
            }
            if (phases.contains("audit")) {
                record("quoteAudit", audit());
            }
        } finally {
            stop();
            drop();
            deleteTree(home);
            Runtime.getRuntime().removeShutdownHook(hook);
        }
    }

    private void drop() {
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + db + " WITH (FORCE)");
        } catch (SQLException e) {
            say("could not drop " + db + ": " + e.getMessage());
        }
    }

    private static void deleteTree(Path root) {
        if (!Files.exists(root)) {
            return;
        }
        try (var all = Files.walk(root)) {
            for (Path f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                f.toFile().setWritable(true);
                Files.deleteIfExists(f);
            }
        } catch (IOException e) {
            say("could not delete " + root + ": " + e);
        }
    }

    // ----------------------------------------------------------------------------------------------------------------------------- server

    private Map<String, String> settings(String node, int serverPort, int passages) {
        Path models = Path.of(opt("models-dir", System.getenv().getOrDefault("SUCI_TEST_MODELS_DIR", "")));
        if (!Files.isDirectory(models.resolve("runtime"))) {
            throw new IllegalStateException("Pass --models-dir: the suci-models folder with the embedding model, the bundled model and runtime/.");
        }
        Map<String, String> p = new LinkedHashMap<>();
        p.put("server.port", String.valueOf(serverPort));
        p.put("suci.home", home.toString());
        p.put("suci.lake.root", home.resolve("lake").toString());
        p.put("suci.node.id", node);
        p.put("suci.node.address", "http://127.0.0.1:" + serverPort);
        p.put("suci.database.url", url);
        p.put("suci.database.user", user);
        p.put("suci.database.password", password);
        p.put("suci.database.pool-size", "8");
        p.put("suci.auth.token-secret", SECRET);
        p.put("suci.dock.poll-millis", "200");
        p.put("suci.models.dir", models.toString());
        p.put("suci.search.embed.models-dir", models.toString());
        p.put("suci.llm.providers", "bundled");
        p.put("suci.llm.bundled.idle-minutes", "0");
        if (a.containsKey("threads")) {
            p.put("suci.llm.bundled.threads", opt("threads", ""));
        }
        p.put("suci.librarian.passages", String.valueOf(passages));
        p.put("suci.librarian.reader.daily-tokens", "100000000");
        return p;
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private void start(int passages) throws IOException {
        port = freePort();
        app = LibrarianBenchServer.start(LibrarianBenchServer.args(settings("s14-bench", port, passages)));
    }

    private void stop() {
        if (app != null) {
            app.close();
            app = null;
        }
    }

    private DataSource ds() {
        return app.getBean(DataSource.class);
    }

    private ProviderInfo model() {
        return app.getBean(Gateway.class).routes().getFirst().resilient().provider().info();
    }

    // ----------------------------------------------------------------------------------------------------------------------------- world

    private void seed() throws Exception {
        try (HikariDataSource s = Database.open(new SuciConfig.Database(url, user, password, 2), "seed")) {
            PgDirectory dir = new PgDirectory(s);
            dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse("ou=Risk,o=Bank"), NodeType.WING, "Risk");
            dir.add(CallNumber.parse("ou=Desk,ou=Risk,o=Bank"), NodeType.STACK, "Desk");
            for (int i = 0; i < num("volumes", 40); i++) {
                dir.add(volume(i), NodeType.VOLUME, "V" + i);
            }
            PgAccessControl ac = new PgAccessControl(s);
            Instant before = Instant.now().minusSeconds(60);
            for (String p : List.of("cara", "rita", "rita-warm", "rita-kill", "m1", "c1")) {
                ac.addPrincipal(p, PrincipalKind.USER, p);
            }
            ac.assignRole("cara", "curator", CallNumber.parse("o=Bank"), before, "bench");
            for (String p : List.of("rita", "rita-warm", "rita-kill")) {
                ac.assignRole(p, "reader", CallNumber.parse("o=Bank"), before, "bench");
            }
            try (Connection c = s.getConnection()) {
                c.setAutoCommit(false);
                LlmPolicies.set(c, CallNumber.parse("ou=Risk,o=Bank"), new LlmPolicies.Policy(true, Residency.LOCAL, false, false), "bench", null,
                        Purpose.ANSWER);
                LlmBudgets.set(c, null, "DAY", 1_000_000_000L, null, null, false, "bench", null, Purpose.ANSWER);
                c.commit();
            }
        }
    }

    /** An APPROVED ANSWER card for the bundled model's digest, written as an approval would leave it: the bench measures, it approves nothing. */
    private void card() throws SQLException {
        try (Connection c = ds().getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO admin_changes (change_id, kind, payload, proposed_by, reason) VALUES ('00000000-0000-4000-8000-0000000000c1', "
                    + "'model.card.approve', '{}', 'm1', 'bench')");
            st.execute("INSERT INTO model_cards (model, version, kind, lock_entry, lock_entry_sha256, model_sha256, intended_use, out_of_scope_use, "
                    + "limits, training_data, risk_tier, owner, monitoring, human_oversight, card, card_sha256, created_by, languages, usages, state, "
                    + "proposed_by, proposed_at, approved_by, approved_at, approve_change_id) VALUES ('s14-bench-model', 1, 'LLM', '{}', repeat('a', 64), '"
                    + model().modelDigest() + "', 'i', 'o', 'l', 't', 'LOW', 'm1', 'm', 'h', '{}', repeat('b', 64), 'm1', ARRAY['en'], ARRAY['ANSWER'], "
                    + "'APPROVED', 'm1', now(), 'c1', now(), '00000000-0000-4000-8000-0000000000c1')");
        }
    }

    private static CallNumber volume(int i) {
        return CallNumber.parse("cn=V" + i + ",ou=Desk,ou=Risk,o=Bank");
    }

    private static String topic(int i) {
        return TOPICS[i % TOPICS.length];
    }

    private static String question(int n, int volumes) {
        int i = n % volumes;
        String[] forms = {"What is the %s of desk %d?", "Which %s applies to desk %d?", "State the %s set for desk %d.",
                "What does the policy say about the %s for desk %d?", "For desk %d, what is the %s?"};
        int f = (n / volumes) % forms.length;
        String q = f == 4 ? String.format(forms[f], i, topic(i)) : String.format(forms[f], topic(i), i);
        return n < volumes * forms.length ? q : q + " (" + n + ")";
    }

    private static String document(int i, int edition) {
        String title = "Desk " + i + " " + topic(i);
        return "---\ntitle: " + title + "\n---\n# " + title + "\n\nThe " + topic(i) + " of desk " + i + " is " + (100 + 7 * i + edition) + " units.\n\n"
                + "This rule is version " + edition + " of the policy for desk " + i + ". It was approved by the risk committee and applies from the "
                + "day it is published. A breach is reported to the committee within one working day, with the amount, the cause and the plan to "
                + "bring the position back inside the limit.\n";
    }

    private void world() throws Exception {
        int volumes = num("volumes", 40);
        say("publishing " + volumes + " Volumes of " + EDITIONS_PER_VOLUME + " Editions");
        for (int e = 1; e <= EDITIONS_PER_VOLUME; e++) {
            for (int i = 0; i < volumes; i++) {
                publish(volume(i), document(i, e));
            }
        }
        NodeScope all = NodeScope.of(List.of(CallNumber.parse("o=Bank")), List.of());
        Viewer cara = Viewer.person("cara", all, all, false, (perm, node) -> true);
        PgShelves shelves = new PgShelves(ds(), "s14-bench", TypeExpander.NONE);
        shelf = shelves.create(cara, new PgShelves.Draft("SHELF", CallNumber.parse("o=Bank"), "Limits", "Desk limits", "STATIC", null, null)).id();
        for (int i = 0; i < volumes; i++) {
            shelves.addMembers(cara, shelf, List.of(new PgShelves.MemberSpec(volume(i), "INCLUDE", null)));
        }
        currentCards.addAll(column("SELECT reader_edition(n.node_id, now(), now())::text FROM library_nodes n WHERE n.call_number LIKE 'cn=V%'"));
        long cards = count("SELECT count(*) FROM catalog_cards");
        if (currentCards.size() != volumes || cards != (long) volumes * EDITIONS_PER_VOLUME) {
            throw new IllegalStateException("The world is not as built: " + currentCards.size() + " current of " + cards + " Editions.");
        }
    }

    private void publish(CallNumber volume, String text) throws Exception {
        String q = "volume=" + java.net.URLEncoder.encode(volume.toString(), StandardCharsets.UTF_8) + "&fileName=doc.md";
        HttpResponse<String> r = http.send(request(port, "cara", "/api/v1/editions?" + q).header("Content-Type", "text/markdown")
                .POST(HttpRequest.BodyPublishers.ofString(text)).build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 201) {
            throw new IllegalStateException("publish: " + r.statusCode() + " " + r.body());
        }
        String acq = JSON.readTree(r.body()).path("acquisition").path("acquisitionId").asText();
        String state = "RUNNING";
        for (int i = 0; i < 2_400 && "RUNNING".equals(state); i++) {
            Thread.sleep(50);
            state = JSON.readTree(http.send(request(port, "cara", "/api/v1/acquisitions/" + acq).GET().build(), HttpResponse.BodyHandlers.ofString())
                    .body()).path("state").asText();
        }
        if (!"DONE".equals(state)) {
            throw new IllegalStateException("acquisition " + acq + " is " + state);
        }
    }

    // ----------------------------------------------------------------------------------------------------------------------------- HTTP

    private static HttpRequest.Builder request(int at, String who, String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + at + path)).timeout(Duration.ofMinutes(10))
                .header("Authorization", "Bearer " + Tokens.mint(who, List.of(), Instant.now().plusSeconds(7_200), SECRET.getBytes(StandardCharsets.UTF_8)));
    }

    private HttpRequest askRequest(int at, String who, String question, String key, boolean stream) {
        ObjectNode body = JSON.createObjectNode().put("question", question).put("askKey", key);
        return request(at, who, "/api/v1/reading-rooms/" + shelf + "/ask").header("Content-Type", "application/json")
                .header("Accept", stream ? "text/event-stream" : "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
    }

    private JsonNode json(HttpRequest req) throws Exception {
        HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) {
            throw new IllegalStateException(req.uri().getPath() + ": " + r.statusCode() + " " + r.body());
        }
        return JSON.readTree(r.body());
    }

    /** Every passage and cite of an answer the reader saw, against the current Editions. */
    private void staleness(JsonNode passages, Iterable<JsonNode> sentences) {
        staleAsks++;
        for (JsonNode p : passages) {
            stalePassagesSeen++;
            if (!currentCards.contains(p.path("cardId").asText())) {
                stalePassagesStale++;
            }
        }
        for (JsonNode s : sentences) {
            for (JsonNode cite : s.path("cites")) {
                staleCitesSeen++;
                if (!currentCards.contains(cite.path("cardId").asText())) {
                    staleCitesStale++;
                }
            }
        }
    }

    private Map<String, Object> stale() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("editionsPerVolume", EDITIONS_PER_VOLUME);
        m.put("volumes", currentCards.size());
        m.put("asks", staleAsks);
        m.put("passagesChecked", stalePassagesSeen);
        m.put("passagesOfASupersededEdition", stalePassagesStale);
        m.put("citesChecked", staleCitesSeen);
        m.put("citesOfASupersededEdition", staleCitesStale);
        return m;
    }

    // ----------------------------------------------------------------------------------------------------------------------------- latency

    private Map<String, Object> latency() throws Exception {
        int volumes = num("volumes", 40), asks = num("latency-asks", 40);
        long t0 = System.nanoTime();
        JsonNode cold = json(askRequest(port, "rita-warm", question(volumes - 1, volumes), "warm-" + UUID.randomUUID(), false));
        double coldMs = ms(t0);
        List<Double> search = new ArrayList<>(), firstByte = new ArrayList<>(), firstSentence = new ArrayList<>(), full = new ArrayList<>();
        Map<String, Integer> results = new LinkedHashMap<>();
        int under3 = 0;
        for (int n = 0; n < asks; n++) {
            String q = question(n, volumes);
            ObjectNode body = JSON.createObjectNode().put("query", q).put("shelf", shelf.toString()).put("limit", num("passages", 12))
                    .put("perEdition", Librarian.PER_EDITION);
            t0 = System.nanoTime();
            json(request(port, "rita", "/api/v1/search").header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build());
            search.add(ms(t0));

            t0 = System.nanoTime();
            HttpResponse<java.util.stream.Stream<String>> r = http.send(askRequest(port, "rita", q, "lat-" + UUID.randomUUID(), true),
                    HttpResponse.BodyHandlers.ofLines());
            double first = -1, sentence = -1;
            String event = "", result = "HTTP_" + r.statusCode();
            JsonNode passages = JSON.createArrayNode();
            List<JsonNode> sentences = new ArrayList<>();
            for (Iterator<String> it = r.body().iterator(); it.hasNext(); ) {
                String line = it.next();
                if (first < 0) {
                    first = ms(t0);
                }
                if (line.startsWith("event: ")) {
                    event = line.substring(7);
                    if (sentence < 0 && event.equals("sentence")) {
                        sentence = ms(t0);
                    }
                } else if (line.startsWith("data: ") && r.statusCode() == 200) {
                    JsonNode data = JSON.readTree(line.substring(6));
                    switch (event) {
                        case "passages" -> passages = data.path("passages");
                        case "sentence" -> sentences.add(data);
                        case "done" -> result = data.path("result").asText();
                        default -> {
                        }
                    }
                }
            }
            double done = ms(t0);
            results.merge(result, 1, Integer::sum);
            if (first >= 0) {
                firstByte.add(first);
                if (first < 3_000 && r.statusCode() == 200) {
                    under3++;
                }
            }
            if (sentence >= 0) {
                firstSentence.add(sentence);
            }
            full.add(done);
            staleness(passages, sentences);
            say("latency ask " + (n + 1) + " of " + asks + ": " + result + " in " + Math.round(done) + " ms");
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("passagesPerPrompt", num("passages", 12));
        m.put("coldStartFirstAskMs", Math.round(coldMs));
        m.put("coldStartResult", cold.path("result").asText());
        m.put("passages", Stats.of(search));
        m.put("firstEvent", Stats.of(firstByte));
        m.put("firstSentence", Stats.of(firstSentence));
        m.put("fullAnswer", Stats.of(full));
        m.put("results", results);
        m.put("underThreeSecondsToFirstToken", under3 + " of " + asks);
        m.put("note", "passages: POST /api/v1/search with the ask's own search, timed beside it. The reader's first event is sent only when the "
                + "whole answer is checked, so no passage or sentence reaches them earlier. A FAILED result includes the 30 s wall time.");
        return m;
    }

    private static double ms(long since) {
        return (System.nanoTime() - since) / 1e6;
    }

    // ----------------------------------------------------------------------------------------------------------------------------- replay

    private record Recorded(String id, String question) {
    }

    private Map<String, Object> replay() throws Exception {
        int volumes = num("volumes", 40), want = num("replay-answers", 200);
        List<Recorded> answered = new ArrayList<>();
        int asked = 0;
        for (; asked < want * 2 && answered.size() < want; asked++) {
            String q = question(asked, volumes);
            JsonNode r = json(askRequest(port, "rita", q, "rep-" + UUID.randomUUID(), false));
            staleness(r.path("passages"), r.path("sentences"));
            if ("ANSWERED".equals(r.path("result").asText())) {
                answered.add(new Recorded(r.path("answerId").asText(), q));
            }
            if ((asked + 1) % 10 == 0) {
                say("replay: " + answered.size() + " answered of " + (asked + 1) + " asked");
            }
        }
        Map<String, Integer> same = new LinkedHashMap<>();
        int drift = 0, n = 0;
        for (Recorded x : answered) {
            JsonNode r = replayed(x.id());
            same.merge(r.path("replay").asText(), 1, Integer::sum);
            drift += r.path("retrievalDrift").asBoolean() ? 1 : 0;
            if (++n % 10 == 0) {
                say("replayed " + n + " of " + answered.size() + ": " + same);
            }
        }
        List<Recorded> some = answered.subList(0, Math.min(num("changed", 10), answered.size()));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("asked", asked);
        m.put("recordedAnswers", answered.size());
        m.put("wanted", want);
        m.put("unchanged", same);
        m.put("retrievalDrift", drift);
        m.put("changedTemplate", changedTemplate(some));
        m.put("changedPassage", changedPassage(some));
        m.put("changedSeed", changedSeed(some));
        return m;
    }

    private JsonNode replayed(String id) throws Exception {
        return json(request(port, "rita", "/api/v1/reading-rooms/answers/" + id + "/replay").POST(HttpRequest.BodyPublishers.noBody()).build());
    }

    /** A connection on which the schema's append-only and only-forget triggers do not fire: how the bench tampers with its own database. */
    private Connection tamper() throws SQLException {
        Connection c = DriverManager.getConnection(url, user, password);
        try (Statement st = c.createStatement()) {
            st.execute("SET search_path = suci, public");
            st.execute("SET session_replication_role = replica");
        }
        return c;
    }

    private Map<String, Integer> changedTemplate(List<Recorded> some) throws Exception {
        Map<String, Integer> got = new LinkedHashMap<>();
        try (Connection c = tamper(); Statement st = c.createStatement()) {
            st.execute("UPDATE llm_prompts SET template = replace(template, 'Write plain sentences', 'Write short plain sentences') "
                    + "WHERE prompt_id = 'librarian.answer'");
            try {
                for (Recorded x : some) {
                    got.merge(replayed(x.id()).path("replay").asText(), 1, Integer::sum);
                }
            } finally {
                st.execute("UPDATE llm_prompts SET template = replace(template, 'Write short plain sentences', 'Write plain sentences') "
                        + "WHERE prompt_id = 'librarian.answer'");
            }
        }
        return got;
    }

    private Map<String, Integer> changedPassage(List<Recorded> some) throws Exception {
        Map<String, Integer> got = new LinkedHashMap<>();
        for (Recorded x : some) {
            String where = " FROM librarian_answer_passages p WHERE p.answer_id = '" + x.id() + "' AND p.used AND p.rank = 1 "
                    + "AND k.card_id = p.card_id AND k.ordinal = p.ordinal";
            try (Connection c = tamper(); Statement st = c.createStatement()) {
                // the recorded hash is left as it is, so the replay rebuilds the prompt from the changed text
                if (st.executeUpdate("UPDATE catalog_chunks k SET content = k.content || ' Amended.'" + where + " AND k.content IS NOT NULL") != 1) {
                    got.merge("NOT_CHANGED (sealed passage)", 1, Integer::sum);
                    continue;
                }
                try {
                    got.merge(replayed(x.id()).path("replay").asText(), 1, Integer::sum);
                } finally {
                    st.executeUpdate("UPDATE catalog_chunks k SET content = left(k.content, -9)" + where);
                }
            }
        }
        return got;
    }

    /**
     * The seed is a constant of the build, so it is changed on the record's side: the recorded request hash is replaced by the hash of the same
     * request with another seed, as a build with that seed would have recorded it. The bench's own rebuilding of the request is first shown to
     * give the recorded hash (the control); without that the case is not counted.
     */
    private Map<String, Integer> changedSeed(List<Recorded> some) throws Exception {
        Map<String, Integer> got = new LinkedHashMap<>();
        LibrarianCrypto crypto = app.getBean(LibrarianCrypto.class);
        Gateway gateway = app.getBean(Gateway.class);
        ProviderInfo info = model();
        for (Recorded x : some) {
            String recorded, params, keyId, promptId;
            int version;
            try (Connection c = ds().getConnection(); PreparedStatement ps = c.prepareStatement("SELECT request_sha256, params::text, question_key_id, "
                    + "prompt_id, prompt_version FROM librarian_answers WHERE answer_id = ?")) {
                ps.setObject(1, UUID.fromString(x.id()));
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    recorded = rs.getString(1);
                    params = rs.getString(2);
                    keyId = rs.getString(3);
                    promptId = rs.getString(4);
                    version = rs.getInt(5);
                }
            }
            Prompt prompt = gateway.prompts().version(promptId, version).orElseThrow();
            List<String> texts = column("SELECT k.content FROM librarian_answer_passages p JOIN catalog_chunks k ON k.card_id = p.card_id AND "
                    + "k.ordinal = p.ordinal WHERE p.answer_id = '" + x.id() + "' AND p.used ORDER BY p.rank");
            String tag = Prompt.delimiterTag(UUID.fromString(x.id()));
            String schema = Hashes.canonical(prompt.outputSchema());
            Prompt.Rendered rendered = prompt.renderAnswer(x.question(), texts.stream().map(t -> Prompt.strip(t, tag)).toList(), schema, tag);
            int maxTokens = JSON.readTree(params).path("maxTokens").asInt();
            var mac = LibrarianCrypto.requestMac(crypto.macKey(keyId));
            java.util.function.Function<Long, String> hash = seed -> {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("temperature", 0);
                p.put("seed", seed);
                p.put("maxTokens", maxTokens);
                Map<String, Object> request = new LinkedHashMap<>();
                request.put("model", info.model());
                request.put("modelDigest", info.modelDigest());
                request.put("system", rendered.system());
                request.put("user", rendered.user());
                request.put("schema", schema);
                request.put("params", Hashes.canonical(p));
                return mac.apply(Hashes.canonical(request).getBytes(StandardCharsets.UTF_8));
            };
            Long seed = info.seeds() ? (long) Gateway.SEED : null;
            if (!hash.apply(seed).equals(recorded)) {
                got.merge("NOT_CHANGED (the control did not match)", 1, Integer::sum);
                continue;
            }
            String update = "UPDATE librarian_answers SET request_sha256 = '%s' WHERE answer_id = '" + x.id() + "'";
            try (Connection c = tamper(); Statement st = c.createStatement()) {
                st.executeUpdate(String.format(update, hash.apply((long) Gateway.SEED + 1)));
                try {
                    got.merge(replayed(x.id()).path("replay").asText(), 1, Integer::sum);
                } finally {
                    st.executeUpdate(String.format(update, recorded));
                }
            }
        }
        return got;
    }

    // ----------------------------------------------------------------------------------------------------------------------------- kill

    private static final String OPEN = "SELECT DISTINCT r.reservation_id::text FROM llm_ledger r WHERE r.kind = 'RESERVE' AND NOT EXISTS "
            + "(SELECT 1 FROM llm_ledger x WHERE x.reservation_id = r.reservation_id AND x.kind <> 'RESERVE')";

    private Map<String, Object> kill() throws Exception {
        int volumes = num("volumes", 40), trials = num("kills", 3);
        List<Map<String, Object>> rows = new ArrayList<>();
        int once = 0, counted = 0;
        for (int t = 0; t < trials; t++) {
            Map<String, Object> row = killOnce(t, question(t, volumes));
            rows.add(row);
            if (Boolean.TRUE.equals(row.get("killedMidCall"))) {
                counted++;
                once += Boolean.TRUE.equals(row.get("chargedOnce")) ? 1 : 0;
            }
            say("kill " + (t + 1) + " of " + trials + ": " + row);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("killedMidCall", counted);
        m.put("chargedOnce", once);
        m.put("trials", rows);
        return m;
    }

    private Map<String, Object> killOnce(int trial, String question) throws Exception {
        int victimPort = freePort();
        Path log = out.resolve("victim-" + trial + ".log");
        List<String> command = new ArrayList<>(List.of(ProcessHandle.current().info().command().orElse("java"),
                "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")), LibrarianBenchServer.class.getName()));
        command.addAll(List.of(LibrarianBenchServer.args(settings("s14-victim", victimPort, num("short-passages", 3)))));
        Process victim = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        Map<String, Object> row = new LinkedHashMap<>();
        List<ProcessHandle> children = new ArrayList<>();
        try {
            awaitReady(victim, victimPort, log);
            json(askRequest(victimPort, "rita-warm", question, "warm-" + UUID.randomUUID(), false));      // the model is loaded
            Set<String> openBefore = new LinkedHashSet<>(column(OPEN));
            long callsBefore = count("SELECT count(*) FROM llm_calls WHERE principal = 'rita-kill'");
            long settlesBefore = count("SELECT count(*) FROM llm_ledger WHERE kind = 'SETTLE'");
            String key = "kill-" + UUID.randomUUID();
            CompletableFuture<HttpResponse<String>> first = http.sendAsync(askRequest(victimPort, "rita-kill", question, key, false),
                    HttpResponse.BodyHandlers.ofString());
            Set<String> mine = new LinkedHashSet<>();
            for (int i = 0; i < 600 && mine.isEmpty() && !first.isDone(); i++) {
                Thread.sleep(100);
                mine.addAll(column(OPEN));
                mine.removeAll(openBefore);
            }
            Thread.sleep(num("kill-after-ms", 2_000));
            boolean midCall = !mine.isEmpty() && !first.isDone()
                    && count("SELECT count(*) FROM librarian_answers WHERE ask_key = '" + key + "'") == 0;
            row.put("killedMidCall", midCall);
            victim.descendants().forEach(children::add);
            victim.destroyForcibly().waitFor(30, TimeUnit.SECONDS);
            children.forEach(ProcessHandle::destroyForcibly);
            row.put("callsChargedByTheKilledAsk", count("SELECT count(*) FROM llm_calls WHERE principal = 'rita-kill'") - callsBefore);

            JsonNode retry = json(askRequest(port, "rita-kill", question, key, false));
            JsonNode again = json(askRequest(port, "rita-kill", question, key, false));
            staleness(retry.path("passages"), retry.path("sentences"));
            row.put("retryResult", retry.path("result").asText());
            row.put("secondRetrySameAnswer", retry.path("answerId").equals(again.path("answerId")));
            long calls = count("SELECT count(*) FROM llm_calls WHERE principal = 'rita-kill'") - callsBefore;
            long settles = count("SELECT count(*) FROM llm_ledger WHERE kind = 'SETTLE'") - settlesBefore;
            long answers = count("SELECT count(*) FROM librarian_answers WHERE principal = 'rita-kill' AND ask_key = '" + key + "'");
            row.put("callsCharged", calls);
            row.put("budgetSettlements", settles);
            row.put("answersRecorded", answers);
            // the dead node's reservation is given back by the sweeper once it expires; here it is expired by hand
            if (!mine.isEmpty()) {
                try (Connection c = tamper(); Statement st = c.createStatement()) {
                    for (String id : mine) {
                        st.executeUpdate("UPDATE llm_ledger SET expires_at = now() - interval '1 second' WHERE kind = 'RESERVE' AND reservation_id = '" + id + "'");
                    }
                }
                new LlmBudgets(ds()).sweep();
                row.put("reservationGivenBack", column(OPEN).stream().noneMatch(mine::contains));
            }
            row.put("chargedOnce", calls == 1 && settles == 1 && answers == 1);
        } finally {
            victim.descendants().forEach(children::add);
            victim.destroyForcibly();
            children.forEach(ProcessHandle::destroyForcibly);
        }
        return row;
    }

    private void awaitReady(Process victim, int at, Path log) throws Exception {
        for (int i = 0; i < 600; i++) {
            if (!victim.isAlive()) {
                break;
            }
            try {
                if (http.send(request(at, "cara", "/api/v1/health/ready").GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
                    return;
                }
            } catch (IOException e) {
                // not listening yet
            }
            Thread.sleep(500);
        }
        throw new IllegalStateException("The second server did not start; see " + log);
    }

    // ----------------------------------------------------------------------------------------------------------------------------- audit

    private Map<String, Object> audit() throws Exception {
        Path file = Path.of(opt("audit-exam", out.resolve("librarian-bench.yaml").toString()));
        Exam exam = Exam.parse(Files.readString(file));
        Corpus corpus = Corpus.open(Corpus.Source.classpath(), exam.corpusLock());
        Gateway gateway = app.getBean(Gateway.class);
        LibrarianProvider reader = LibrarianProvider.of(gateway.routes().getFirst().resilient(),
                gateway.prompts().newest(Prompt.ANSWER).orElseThrow(), app.getBean(LibrarianSettings.class).answerTokens());
        int[] given = {0};
        long t0 = System.nanoTime();
        ExamRunner.Outcome o;
        try (BufferedWriter w = Files.newBufferedWriter(out.resolve("answers.jsonl"), StandardCharsets.UTF_8)) {
            o = LibrarianExam.run(exam, corpus, reader, new ExamRunner.Context("s14-bench-" + UUID.randomUUID(), null, null, 1,
                    s -> say("audit: " + s)), null, m -> {
                        given[0] += m.get("raw") == null ? 0 : 1;
                        try {
                            w.write(JSON.writeValueAsString(m));
                            w.newLine();
                            w.flush();
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    });
        }
        JSON.copy().enable(SerializationFeature.INDENT_OUTPUT).writeValue(out.resolve("audit-report.json").toFile(), o.body());
        JsonNode body = JSON.valueToTree(o.body());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", exam.answerItems().size());
        m.put("modelAnswers", given[0]);
        m.put("atLeast2000", given[0] >= 2_000);
        m.put("keptSentences", body.path("scores").path("keptSentences").asLong());
        m.put("ungroundedKeptSentences", body.path("scores").path("ungrounded").asLong());
        m.put("invalidAnswers", body.path("scores").path("invalidAnswers").asLong());
        m.put("unansweredCalls", body.path("scores").path("unanswered").asLong());
        m.put("injectionCitationsChanged", body.path("scores").path("injectionCitationsChanged").asLong());
        m.put("minutes", Math.round(ms(t0) / 60_000));
        m.put("answersFile", out.resolve("answers.jsonl").toString());
        return m;
    }

    // ----------------------------------------------------------------------------------------------------------------------------- results

    private Map<String, Object> hardware() {
        Map<String, Object> m = new LinkedHashMap<>();
        String cpu = System.getProperty("os.arch"), memory = "unknown memory";
        try {
            cpu = Files.readAllLines(Path.of("/proc/cpuinfo")).stream().filter(l -> l.startsWith("model name")).findFirst()
                    .map(l -> l.substring(l.indexOf(':') + 1).strip()).orElse(cpu);
            memory = Math.round(Long.parseLong(Files.readAllLines(Path.of("/proc/meminfo")).getFirst().replaceAll("\\D+", "")) / 1_048_576.0) + " GB";
        } catch (IOException e) {
            // not Linux: the label says what is known
        }
        int cores = Runtime.getRuntime().availableProcessors();
        m.put("class", opt("hardware", cpu + ", " + cores + " threads, " + memory).replace('_', ' '));
        m.put("os", System.getProperty("os.name"));
        m.put("threads", cores);
        return m;
    }

    /** Figures of phases run before on this hardware class and image are kept, so the phases may be run one at a time. */
    private void loadEarlier() throws IOException {
        Map<String, Object> hw = hardware();
        Path f = out.resolve("s14-bench.json");
        if (Files.exists(f)) {
            JsonNode old = JSON.readTree(f.toFile());
            if (old.path("hardware").path("class").asText().equals(hw.get("class")) && old.path("image").asText().equals(opt("image", "unknown"))) {
                old.fields().forEachRemaining(e -> figures.put(e.getKey(), e.getValue()));
            }
        }
        figures.put("hardware", hw);
        figures.put("image", opt("image", "unknown"));
        figures.put("gating", "none: figures are recorded");
    }

    private void record(String phase, Map<String, Object> result) throws IOException {
        if (app != null) {
            result.put("model", model().model());
            result.put("modelSha256", model().modelDigest());
        }
        result.put("at", Instant.now().toString());
        result.put("loadAverage", java.lang.management.ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage());
        figures.put(phase, result);
        JSON.copy().enable(SerializationFeature.INDENT_OUTPUT).writeValue(out.resolve("s14-bench.json").toFile(), figures);
        limits();
    }

    static final String BEGIN = "<!-- s14-bench:begin -->", END = "<!-- s14-bench:end -->";

    /** The LIMITS lines, written beside the figures and, when {@code --limits} names the file, between its two markers. */
    private void limits() throws IOException {
        JsonNode f = JSON.valueToTree(figures);
        StringBuilder b = new StringBuilder();
        b.append("- **Hardware class:** ").append(f.path("hardware").path("class").asText()).append(", image ").append(f.path("image").asText())
                .append(". Recorded, never gating.\n");
        JsonNode l = f.path("latency");
        b.append("- **Latency:** ").append(l.isMissingNode() ? "not run" : "passages p95 " + p95(l, "passages") + ", first sentence p95 "
                + p95(l, "firstSentence") + ", full answer p95 " + p95(l, "fullAnswer") + " (" + l.path("passagesPerPrompt").asInt()
                + " passages; results " + l.path("results") + "). Under 3 s to first token: " + l.path("underThreeSecondsToFirstToken").asText()).append(".\n");
        JsonNode r = f.path("replay");
        b.append("- **Replay:** ").append(r.isMissingNode() ? "not run" : r.path("recordedAnswers").asInt() + " recorded answers: " + r.path("unchanged")
                + "; changed template " + r.path("changedTemplate") + ", passage " + r.path("changedPassage") + ", seed " + r.path("changedSeed")).append(".\n");
        JsonNode k = f.path("killAndRetry");
        b.append("- **Kill and retry:** ").append(k.isMissingNode() ? "not run" : k.path("chargedOnce").asInt() + " of " + k.path("killedMidCall").asInt()
                + " asks killed mid-call and retried were charged once").append(".\n");
        JsonNode s = f.path("staleEditions");
        b.append("- **Stale Editions:** ").append(s.isMissingNode() ? "not run" : s.path("asks").asInt() + " asks over " + s.path("volumes").asInt()
                + " Volumes of " + s.path("editionsPerVolume").asInt() + " Editions: " + s.path("passagesOfASupersededEdition").asInt() + " of "
                + s.path("passagesChecked").asInt() + " passages and " + s.path("citesOfASupersededEdition").asInt() + " of " + s.path("citesChecked").asInt()
                + " cites named a superseded Edition").append(".\n");
        JsonNode q = f.path("quoteAudit");
        b.append("- **Quote audit:** ").append(q.isMissingNode() ? "not run" : q.path("modelAnswers").asInt() + " model answers, "
                + q.path("keptSentences").asInt() + " kept sentences audited from the raw text, " + q.path("ungroundedKeptSentences").asInt()
                + " without a verbatim quote in the cited passage").append(".\n");
        Files.writeString(out.resolve("s14-bench.limits.md"), b.toString());
        if (a.containsKey("limits")) {
            Path doc = Path.of(opt("limits", ""));
            String text = Files.readString(doc);
            int from = text.indexOf(BEGIN), to = text.indexOf(END);
            if (from < 0 || to < from) {
                say(doc + " has no s14-bench markers; the lines are in " + out.resolve("s14-bench.limits.md"));
                return;
            }
            Files.writeString(doc, text.substring(0, from + BEGIN.length()) + "\n" + b + text.substring(to));
        }
    }

    private static String p95(JsonNode latency, String which) {
        JsonNode v = latency.path(which).path("p95Ms");
        return v.isMissingNode() ? "no figure (none arrived)" : Math.round(v.asDouble()) + " ms";
    }

    // ----------------------------------------------------------------------------------------------------------------------------- SQL

    private List<String> column(String query) throws SQLException {
        try (Connection c = ds().getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(query)) {
            List<String> rows = new ArrayList<>();
            while (rs.next()) {
                rows.add(rs.getString(1));
            }
            return rows;
        }
    }

    private long count(String query) throws SQLException {
        return Long.parseLong(column(query).getFirst());
    }
}
