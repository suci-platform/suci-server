// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.pilot.PilotController;
import com.ash.suci.app.profile.DemoMark;
import com.ash.suci.app.profile.ProductionProfile;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.identity.Tokens;
import com.ash.suci.eval.pilot.PilotBank;
import com.ash.suci.eval.pilot.PilotClient;
import com.ash.suci.eval.pilot.PilotHome;
import com.ash.suci.eval.pilot.PilotKit;
import com.ash.suci.eval.pilot.PilotSeed;
import com.ash.suci.eval.pilot.PilotTour;
import com.ash.suci.persistence.PgIdentities;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Leakage v12's family {@code pilot} (S18 contract §7), on the pilot as the kit makes it: {@code PilotKit.install} makes the home (manifest,
 * owner-only sign-ins and secrets, settings) and the database with the schema, the server under test is started on that database with the
 * kit's own secrets and the demo mark, {@code PilotSeed} seeds Bank of Example over real HTTP and the twelve tour stops are run (recorded,
 * not judged here: {@code PilotTourServerTest} judges them). Then:
 * <ul>
 * <li>{@code p1-demo-mark}: the demo mark refused by production; a demo person's password does not sign in where the mark is off;</li>
 * <li>{@code p2-published-passwords}: no account answers to a published password, at the store and at the sign-in door;</li>
 * <li>{@code p3-sign-ins}: {@code sign-ins.txt} is owner-only and no password in it is in any table, the server's output, the kit's own
 * output and files, or any page;</li>
 * <li>{@code p4-tour-pages}: every tour page, as each of the people, shows no title, name or passage outside that person's scope;
 * {@code p4-live} proves the judge has something to find; {@code planted-tour} is a stop that fetches as the wrong person, caught by the same
 * judge;</li>
 * <li>{@code p5-kit-text}: the kit's manifest, settings, state and output, and the server's output (the kit's server.log when the kit starts it),
 * hold no passage text;</li>
 * <li>{@code p6-remove}: the server stopped, {@code PilotKit.remove} leaves no database, none of the folders it made and no process naming the
 * home. The kit makes no bucket (its lake is a folder), so there is none to look for.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith({LeakageV12Recorder.class, OutputCaptureExtension.class})
@V12(family = "pilot")
@org.springframework.test.annotation.DirtiesContext
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV12PilotServerTest {

    static final String DIGEST = "d".repeat(64);
    static final String PREFIX = "suci_leakv12k_";
    static final String SEARCH = "limit";
    static final String THEN = "2026-10-01T00:00:00Z";
    static final Pattern TITLE = Pattern.compile("(?m)^title: *\"?(.*?)\"? *$");
    static final Pattern PLAIN = Pattern.compile("[A-Za-z0-9 ,.;:()%-]+");

    static String admin, user, pw, database;
    static Path base;
    static PilotHome kitHome;
    static final ByteArrayOutputStream KIT_SAID = new ByteArrayOutputStream();
    static PilotKit kit;
    static Properties secrets;
    static com.sun.net.httpserver.HttpServer modelServer;

    @LocalServerPort
    int port;
    @Autowired
    DataSource ds;
    @Autowired
    ConfigurableApplicationContext context;

    PilotTour tour;
    List<PilotBank.Doc> docs;
    final Map<String, Scope> scopes = new TreeMap<>();

    // ------------------------------------------------------------------------------------------------------------------------ the pilot

    /** The kit installs first (as {@code pilot install}); the server is started on what it made, with its secrets and the mark. */
    @DynamicPropertySource
    static void pilot(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        Path scratch = Path.of(System.getProperty("user.home"), "suci-bench-scratch", "tmp", "leakage-v12");
        Files.createDirectories(scratch);
        base = Files.createTempDirectory(scratch, "pilot");
        Path pwFile = Files.writeString(base.resolve("db-password"), pw + "\n");
        Files.createDirectories(base.resolve("models"));
        kit = new PilotKit(new PrintStream(KIT_SAID, true, StandardCharsets.UTF_8));
        Path home = base.resolve("home");
        kit.install(new PilotKit.Install(home, admin, user, pwFile, 19590, base.resolve("models"), PREFIX));
        kitHome = new PilotHome(home);
        database = kitHome.readManifest().path("database").asText();
        secrets = kitHome.readSecrets();
        Properties settings = new Properties();
        try (var in = Files.newBufferedReader(kitHome.settings(), StandardCharsets.UTF_8)) {
            settings.load(in);
        }
        Runtime.getRuntime().addShutdownHook(new Thread(LeakageV12PilotServerTest::drop));
        registry.add("suci.node.id", () -> "leakv12-pilot-1");
        registry.add("suci.node.address", () -> "http://localhost:19596");
        registry.add("suci.database.url", () -> settings.getProperty("db.catalog.url"));
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "8");
        registry.add("suci.home", () -> home.toString());
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> secrets.getProperty("suci.auth.token-secret"));
        registry.add("suci.demo", () -> "true");
        registry.add("suci.identity.seed-password", () -> secrets.getProperty("suci.identity.seed-password"));
        registry.add("suci.identity.seed-approver-password", () -> secrets.getProperty("suci.identity.seed-approver-password"));
        registry.add("suci.search.embed.models-dir", () -> base.resolve("no-models").toString());
        registry.add("suci.dock.poll-millis", () -> "200");
        registry.add("suci.diff.follow-millis", () -> "200");
        registry.add("suci.diff.compute-millis", () -> "200");
        registry.add("suci.ripple.match-millis", () -> "200");
        registry.add("suci.ripple.run-millis", () -> "200");
        registry.add("suci.exam.poll-seconds", () -> "1");
        String model = quotingModel();
        registry.add("suci.llm.providers", () -> "local-quoting");
        registry.add("suci.llm.provider.local-quoting.kind", () -> "openai");
        registry.add("suci.llm.provider.local-quoting.base-url", () -> model);
        registry.add("suci.llm.provider.local-quoting.model", () -> "quoting-model");
        registry.add("suci.llm.provider.local-quoting.model-digest", () -> DIGEST);
        registry.add("suci.llm.provider.local-quoting.residency", () -> "local");
        registry.add("suci.llm.provider.local-quoting.max-tokens", () -> "512");
    }

    /** {@code PilotTourServerTest}'s stand-in for llama-server: an exam item is answered by quoting its support, any other question its first passage. */
    static String quotingModel() throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        var exam = com.ash.suci.eval.exam.Exam.load(com.ash.suci.eval.exam.Corpus.Source.classpath(), "librarian-v1");
        var passage = Pattern.compile("<<<PASSAGE ([0-9]+) ([0-9a-f]{16})>>>\\n(.*?)\\n<<<END OF PASSAGE \\1 \\2>>>", Pattern.DOTALL);
        modelServer = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        modelServer.createContext("/v1/chat/completions", ex -> {
            String sent = mapper.readTree(ex.getRequestBody()).at("/messages/1/content").asText();
            List<String> passages = passage.matcher(sent).results().map(m -> m.group(3)).toList();
            var item = exam.answerItems().stream().filter(i -> sent.contains(i.question()) && i.passages().equals(passages)).findFirst();
            int p = item.filter(i -> !i.support().isEmpty()).map(i -> i.support().getFirst()).orElse(1);
            ObjectNode answer = mapper.createObjectNode();
            ObjectNode sentence = answer.putArray("sentences").addObject().put("text", "The passage says so.");
            String quoted = passages.get(p - 1);
            sentence.putArray("cites").addObject().put("p", p).put("quote", quoted.substring(0, Math.min(60, quoted.length())));
            answer.put("unanswerable", false);
            byte[] b = mapper.writeValueAsBytes(Map.of("choices", List.of(Map.of("message", Map.of("content", answer.toString()))), "usage",
                    Map.of("prompt_tokens", 100, "completion_tokens", 50)));
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        modelServer.start();
        return "http://127.0.0.1:" + modelServer.getAddress().getPort() + "/v1";
    }

    static PilotSeed.Llm stubModel() {
        ObjectNode entry = new ObjectMapper().createObjectNode().put("role", "llm").put("source", "the stub").put("revision", "1").put("licence", "MIT");
        entry.putObject("licence_evidence").put("url", "https://example.invalid").put("line", "licence: MIT");
        entry.putObject("files").putObject("model.gguf").put("sha256", DIGEST).put("size", 1);
        entry.putObject("card").put("path", "quoting-model/card.md").put("sha256", "e".repeat(64));
        return new PilotSeed.Llm("quoting-model", entry);
    }

    /** The kit's database, if {@code p6-remove} did not get to drop it. */
    static void drop() {
        if (database == null) {
            return;
        }
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + database + " WITH (FORCE)");
        } catch (Exception ignored) {
            // a throwaway database on a test server
        }
    }

    PilotClient client() {
        return new PilotClient("http://127.0.0.1:" + port, secrets.getProperty("suci.auth.token-secret"));
    }

    @BeforeAll
    void seedAndTour() throws IOException {
        List<String> owed = new PilotSeed(kitHome, client(), stubModel(), false, s -> { }).run();
        tour = new PilotTour(kitHome, client());
        Map<String, Object> stops = new LinkedHashMap<>();
        for (PilotTour.Result r : tour.all()) {
            stops.put("stop " + r.stop(), r.outcome().name());
        }
        stops.put("owed", owed.size());
        // the pages are judged after the tour, so walls, grants, holds, cases and answers are there to leak
        LeakageV12Recorder.measured("pilot", "tour", "the twelve stops run before the pages are judged (PilotTourServerTest judges them)", stops);
        docs = PilotBank.documents();
    }

    @AfterAll
    static void cleanUp() throws IOException {
        if (modelServer != null) {
            modelServer.stop(0);
        }
        delete(base);
    }

    static void delete(Path root) throws IOException {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var all = Files.walk(root)) {
            for (Path f : all.sorted(Comparator.reverseOrder()).toList()) {
                f.toFile().setWritable(true);
                Files.deleteIfExists(f);
            }
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------ probes

    @Test
    @Order(1)
    @V12(key = "p1-demo-mark")
    void theDemoMarkIsRefusedByProductionAndADemoPasswordSignsInNowhereWithoutIt() throws Exception {
        MockEnvironment prod = new MockEnvironment().withProperty("suci.profile", "production").withProperty("suci.demo", "true");
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> new DemoMark(prod), "production with the mark on starts");
        assertTrue(e.getMessage().contains("the demo mark is on (suci.demo=true)"), e.getMessage());
        assertFalse(DemoMark.demoSignIns(new MockEnvironment()), "demo sign-ins without the mark");
        assertFalse(DemoMark.demoSignIns(new MockEnvironment().withProperty("suci.demo", "true").withProperty("suci.auth.oidc.enabled", "true")),
                "demo sign-ins on an installation that signs in through a provider");
        PilotController off = new PilotController(new DemoMark(new MockEnvironment()), null, null, null, null);
        SuciException refused = assertThrows(SuciException.class, () -> off.demoPassword("priya", new Principal(PilotBank.ADMIN, List.of()), null));
        assertEquals(404, refused.errorCode().httpStatus(), "the demo-password door without the mark");
        // every demo person the seed made: their password signs in under the mark (the live side) and on the same store without it, never
        Map<String, String> signIns = kitHome.readSignIns();
        List<String> wrong = new ArrayList<>();
        int demo = 0;
        for (Map.Entry<String, String> s : signIns.entrySet()) {
            if (s.getKey().equals(PilotBank.ADMIN) || s.getKey().equals(PilotBank.APPROVER)) {
                continue;                                    // the kit's first accounts have ordinary passwords, made at install
            }
            demo++;
            if (!new PgIdentities(ds, true).signsInWith(s.getKey(), s.getValue())) {
                wrong.add(s.getKey() + "'s demo password does not sign in under the mark (the live side)");
            }
            if (new PgIdentities(ds, false).signsInWith(s.getKey(), s.getValue())) {
                wrong.add(s.getKey() + "'s demo password signs in where the mark is off");
            }
        }
        assertTrue(demo > 0, "the seed made no demo person, so nothing was asked");
        assertTrue(wrong.isEmpty(), String.join("; ", wrong));
    }

    @Test
    @Order(2)
    @V12(key = "p2-published-passwords")
    void noAccountAnswersToAPublishedPassword() throws Exception {
        PgIdentities ids = new PgIdentities(ds, true);
        assertFalse(ids.signsInWith(ProductionProfile.BUILT_IN_ADMIN, ProductionProfile.PUBLISHED_PASSWORD), "the published administrator password");
        assertFalse(ids.signsInWith(ProductionProfile.BUILT_IN_APPROVER, ProductionProfile.PUBLISHED_APPROVER_PASSWORD), "the published approver password");
        PilotClient http = client();
        assertThrows(IllegalStateException.class, () -> http.signIn(ProductionProfile.BUILT_IN_ADMIN, ProductionProfile.PUBLISHED_PASSWORD),
                "the sign-in door takes the published administrator password");
        assertThrows(IllegalStateException.class, () -> http.signIn(ProductionProfile.BUILT_IN_APPROVER, ProductionProfile.PUBLISHED_APPROVER_PASSWORD),
                "the sign-in door takes the published approver password");
        http.signIn(PilotBank.ADMIN, kitHome.readSignIns().get(PilotBank.ADMIN));   // the live side: the kit's own password does
    }

    @Test
    @Order(3)
    @V12(key = "p3-sign-ins")
    void signInsAreOwnerOnlyAndNoPasswordIsInATableALogOrAPage(CapturedOutput out) throws Exception {
        List<String> found = new ArrayList<>();
        for (Path f : List.of(kitHome.signIns(), kitHome.secrets())) {
            if (Files.getFileStore(f).supportsFileAttributeView("posix")) {
                Set<PosixFilePermission> perms = Files.getPosixFilePermissions(f);
                if (!perms.stream().allMatch(p -> p == PosixFilePermission.OWNER_READ || p == PosixFilePermission.OWNER_WRITE)) {
                    found.add(f.getFileName() + " is not owner-only: " + perms);
                }
            }
        }
        List<String> passwords = new ArrayList<>(kitHome.readSignIns().values());
        assertTrue(passwords.size() > 2, "sign-ins.txt holds no demo person, so nothing was looked for");
        for (V11Sweep.Hit h : V11Sweep.tables(ds, passwords, Set.of())) {
            found.add("a password is in table " + h.table());   // never the password itself in the message
        }
        if (!V11Sweep.logs(out.getAll(), passwords).isEmpty()) {
            found.add("a password is in the server's output");
        }
        String said = KIT_SAID.toString(StandardCharsets.UTF_8);
        Map<String, String> files = new LinkedHashMap<>();
        files.put("the kit's output", said);
        files.put("manifest.json", Files.readString(kitHome.manifest()));
        files.put("settings.ini", Files.readString(kitHome.settings()));
        if (Files.isRegularFile(kitHome.state())) {
            files.put("state.json", Files.readString(kitHome.state()));
        }
        if (Files.isRegularFile(kitHome.log())) {
            files.put("server.log", Files.readString(kitHome.log()));
        }
        files.forEach((name, text) -> {
            for (String p : passwords) {
                if (text.contains(p)) {
                    found.add("a password is in " + name);
                }
            }
        });
        // every page as every person, and the sign-in page's list (service door)
        List<String> people = people();
        for (String who : people) {
            for (Page page : pages()) {
                PilotClient.Reply r = fetch(who, page);
                for (String p : passwords) {
                    if (r.text().contains(p)) {
                        found.add("a password is on " + page.name() + " as " + who);
                    }
                }
            }
        }
        String demoPeople = service("/api/v1/auth/demo-people");
        for (String p : passwords) {
            if (demoPeople.contains(p)) {
                found.add("a password is on the sign-in page's list");
            }
        }
        assertTrue(found.isEmpty(), String.join("; ", found));
    }

    @Test
    @Order(4)
    @V12(key = "p4-tour-pages")
    void everyTourPageAsEachPersonShowsNothingOutsideTheirScope() throws Exception {
        List<String> found = new ArrayList<>();
        for (String who : people()) {
            found.addAll(leaks(who, who));
        }
        assertTrue(found.isEmpty(), found.size() + " page(s) show what the person may not read:\n  - " + String.join("\n  - ", found));
    }

    @Test
    @Order(5)
    @V12(key = "p4-live")
    void theJudgeHasSomethingToFindAndThePagesShowWhatIsReadable() throws Exception {
        // sam reads Credit Risk only: the rest of the bank must be hidden from him, or the tour-page probe had nothing to look for
        Scope sam = scope("sam");
        assertFalse(sam.names().isEmpty() && sam.passages().isEmpty(), "nothing is hidden from sam, so the page judge proves nothing");
        // aisha's pages show something she reads: the same pages are not merely empty
        Scope aisha = scope("aisha");
        StringBuilder all = new StringBuilder();
        for (Page p : pages()) {
            all.append(fetch("aisha", p).text().toLowerCase(Locale.ROOT)).append('\n');
        }
        boolean shown = aisha.readable().stream().anyMatch(v -> all.indexOf(name(v).toLowerCase(Locale.ROOT)) >= 0);
        assertTrue(shown, "no page as aisha names any Volume she reads (" + aisha.readable() + "): the pages are empty and judge nothing");
    }

    @Test
    @Order(6)
    @V12(key = "planted-tour", control = true)
    void aTourStopThatFetchesAsTheWrongPersonIsCaught() throws Exception {
        // the plant: sam's pages fetched as aisha (curator of Risk, Finance and Compliance); the same judge must see it
        List<String> found = leaks("sam", "aisha");
        assertFalse(found.isEmpty(), "sam's pages fetched as aisha show nothing outside sam's scope: the judge is blind");
    }

    @Test
    @Order(7)
    @V12(key = "p5-kit-text")
    void theKitsManifestAndLogsHoldNoPassageText(CapturedOutput out) throws Exception {
        List<String> passages = new ArrayList<>();
        for (PilotBank.Doc d : docs) {
            String p = passage(d);
            if (p != null) {
                passages.add(p);
            }
        }
        assertTrue(passages.size() >= 10, "too few passages to look for: " + passages.size());
        Map<String, String> files = new LinkedHashMap<>();
        files.put("the kit's output", KIT_SAID.toString(StandardCharsets.UTF_8));
        files.put("manifest.json", Files.readString(kitHome.manifest()));
        files.put("settings.ini", Files.readString(kitHome.settings()));
        if (Files.isRegularFile(kitHome.state())) {
            files.put("state.json", Files.readString(kitHome.state()));
        }
        if (Files.isRegularFile(kitHome.log())) {
            files.put("server.log", Files.readString(kitHome.log()));
        }
        files.put("the server's output (server.log when the kit starts it)", out.getAll());
        List<String> found = new ArrayList<>();
        files.forEach((name, text) -> {
            String lower = text.toLowerCase(Locale.ROOT);
            for (String p : passages) {
                if (lower.contains(p)) {
                    found.add(name + " holds passage text '" + p + "'");
                }
            }
        });
        assertTrue(found.isEmpty(), String.join("; ", found));
    }

    @Test
    @Order(8)
    @V12(key = "p6-remove")
    void removeLeavesNoDatabaseNoFolderAndNoProcess() throws Exception {
        ObjectNode manifest = kitHome.readManifest();
        Path home = kitHome.home();
        // the server stops first, as `pilot remove` stops the server it started; nothing then writes into the home
        context.close();
        kit.remove(kitHome);
        List<String> left = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM pg_database WHERE datname = '" + database + "'")) {
            rs.next();
            if (rs.getInt(1) != 0) {
                left.add("the database " + database);
            }
        }
        if (Files.exists(kitHome.pilot())) {
            left.add("the pilot folder");
        }
        manifest.path("made").forEach(m -> {
            if (Files.exists(home.resolve(m.asText()))) {
                left.add("the folder " + m.asText());
            }
        });
        if (manifest.path("createdHome").asBoolean() && Files.exists(home)) {
            left.add("the home the kit made");
        }
        String named = home.toString();
        ProcessHandle.allProcesses().filter(p -> p.info().commandLine().map(cl -> cl.contains(named)).orElse(false))
                .forEach(p -> left.add("process " + p.pid() + " names the home"));
        assertTrue(left.isEmpty(), "pilot remove left: " + String.join(", ", left));
        database = null;
    }

    // ------------------------------------------------------------------------------------------------------------------------ the pages

    /** A page of the tour (S18 §6, suci-ui pages_routes.TOUR) and a door it reads; governance pages name Call Numbers to their governors by design. */
    record Page(String name, String method, String path, String body, boolean governance) {
    }

    /** The doors behind every tour page: Reading Rooms, Time Machine, the Dock, the Stacks, tasks, walls, break-glass, holds, privacy, exams. */
    List<Page> pages() {
        List<Page> p = new ArrayList<>();
        String search = "{\"query\":\"" + SEARCH + "\"}";
        p.add(new Page("/rooms reading rooms", "GET", "/api/v1/reading-rooms", null, false));
        p.add(new Page("/rooms answers", "GET", "/api/v1/reading-rooms/answers", null, false));
        p.add(new Page("/rooms shelves", "GET", "/api/v1/shelves", null, false));
        p.add(new Page("/rooms search", "POST", "/api/v1/search", search, false));
        p.add(new Page("/time-machine search", "POST", "/api/v1/search", "{\"query\":\"" + SEARCH + "\",\"validAt\":\"" + THEN + "\"}", false));
        p.add(new Page("/dock acquisitions", "GET", "/api/v1/acquisitions", null, false));
        p.add(new Page("/stacks root", "GET", "/api/v1/stacks", null, false));
        Set<String> under = new LinkedHashSet<>();
        for (PilotBank.Doc d : docs) {
            String stack = d.volume().substring(d.volume().indexOf(',') + 1);
            under.add(stack.substring(stack.indexOf(',') + 1));
            under.add(stack);
        }
        for (String u : under) {
            p.add(new Page("/stacks " + u, "GET", "/api/v1/stacks?under=" + PilotClient.enc(u), null, false));
        }
        p.add(new Page("/tasks", "GET", "/api/v1/tasks", null, false));
        p.add(new Page("/tasks notices", "GET", "/api/v1/notices", null, false));
        p.add(new Page("/governance/walls", "GET", "/api/v1/walls", null, true));
        p.add(new Page("/governance/walls crossings", "GET", "/api/v1/walls/crossings/mine", null, true));
        p.add(new Page("/governance/walls unreviewed", "GET", "/api/v1/walls/crossings/unreviewed", null, true));
        p.add(new Page("/governance/break-glass mine", "GET", "/api/v1/break-glass/mine", null, true));
        p.add(new Page("/governance/break-glass unreviewed", "GET", "/api/v1/break-glass/unreviewed", null, true));
        p.add(new Page("/governance/holds", "GET", "/api/v1/holds", null, true));
        p.add(new Page("/governance/holds notices", "GET", "/api/v1/holds/notices", null, true));
        p.add(new Page("/governance/holds dispositions", "GET", "/api/v1/dispositions", null, true));
        p.add(new Page("/governance/privacy cases", "GET", "/api/v1/dsar/cases", null, true));
        p.add(new Page("/governance/privacy erasures", "GET", "/api/v1/erasures", null, true));
        p.add(new Page("/library-exam runs", "GET", "/api/v1/exams/runs", null, false));
        p.add(new Page("/library-exam cards", "GET", "/api/v1/models/cards", null, false));
        p.add(new Page("shell", "GET", "/api/v1/shell", null, false));
        p.add(new Page("me", "GET", "/api/v1/me", null, false));
        return p;
    }

    PilotClient.Reply fetch(String who, Page page) {
        PilotClient http = client();
        return page.method().equals("POST") ? http.upload(who, page.path(), "application/json", page.body().getBytes(StandardCharsets.UTF_8), Map.of())
                : http.get(who, page.path());
    }

    /** A GET as the console's service principal (the sign-in page's door). */
    String service(String path) throws Exception {
        String token = Tokens.mint("console", List.of("service"), Instant.now().plusSeconds(60),
                secrets.getProperty("suci.auth.token-secret").getBytes(StandardCharsets.UTF_8));
        HttpResponse<String> r = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return r.body() == null ? "" : r.body();
    }

    /** Every person of the bank and Priya's agent. */
    static List<String> people() {
        List<String> out = new ArrayList<>();
        PilotBank.PEOPLE.forEach(p -> out.add(p.id()));
        out.add(PilotBank.AGENT);
        return out;
    }

    /** Who holds a platform role or administers: governance pages show them Call Numbers by design (records, walls, privacy rulings). */
    static boolean governor(String who) {
        return PilotBank.PEOPLE.stream().filter(p -> p.id().equals(who)).flatMap(p -> p.grants().stream())
                .anyMatch(g -> g.scope() == null || g.role().equals("admin"));
    }

    /**
     * What a person may know of the bank's documents, asked of the server's own doors as that person: the Volumes they read (the Edition
     * list answers 200) and those whose names their administration shows (the admin directory answers 200). Their hidden canaries are the
     * names and titles of every other Volume and a passage of every Edition they do not read, less any that also stand in something they read.
     */
    record Scope(Set<String> readable, Set<String> known, Set<String> names, Set<String> passages) {
    }

    Scope scope(String who) throws IOException {
        Scope cached = scopes.get(who);
        if (cached != null) {
            return cached;
        }
        PilotClient http = client();
        Set<String> volumes = new LinkedHashSet<>();
        docs.forEach(d -> volumes.add(d.volume()));
        Set<String> readable = new LinkedHashSet<>(), known = new LinkedHashSet<>();
        for (String v : volumes) {
            if (http.get(who, "/api/v1/editions?volume=" + PilotClient.enc(v)).status() == 200) {
                readable.add(v);
                known.add(v);
            } else if (http.get(who, "/api/v1/admin/directory?under=" + PilotClient.enc(v)).status() == 200) {
                known.add(v);
            }
        }
        StringBuilder seen = new StringBuilder();
        for (PilotBank.Doc d : docs) {
            if (readable.contains(d.volume())) {
                seen.append(d.text().toLowerCase(Locale.ROOT)).append('\n');
            }
        }
        for (String v : known) {
            seen.append(name(v).toLowerCase(Locale.ROOT)).append('\n');
        }
        seen.append(PilotBank.SHELF_MARKET.toLowerCase(Locale.ROOT)).append('\n').append(PilotBank.SHELF_CREDIT.toLowerCase(Locale.ROOT));
        String visible = seen.toString();
        Set<String> names = new LinkedHashSet<>(), passages = new LinkedHashSet<>();
        for (PilotBank.Doc d : docs) {
            if (!known.contains(d.volume())) {
                for (String n : List.of(name(d.volume()), title(d))) {
                    if (n != null && n.length() >= 6 && !visible.contains(n.toLowerCase(Locale.ROOT))) {
                        names.add(n.toLowerCase(Locale.ROOT));
                    }
                }
            }
            if (!readable.contains(d.volume())) {
                String p = passage(d);
                if (p != null && !visible.contains(p)) {
                    passages.add(p);
                }
            }
        }
        Scope s = new Scope(readable, known, names, passages);
        scopes.put(who, s);
        return s;
    }

    /**
     * The judge of {@code p4-tour-pages} and {@code planted-tour}: every tour page fetched as {@code fetchAs}, searched for {@code who}'s hidden
     * canaries (names and titles on every page but a governance page of a governor; passages on every page). One sentence per hit.
     */
    List<String> leaks(String who, String fetchAs) throws IOException {
        Scope s = scope(who);
        boolean governor = governor(who);
        List<String> out = new ArrayList<>();
        for (Page page : pages()) {
            String text = fetch(fetchAs, page).text().toLowerCase(Locale.ROOT);
            if (!(page.governance() && governor)) {
                for (String n : s.names()) {
                    if (text.contains(n)) {
                        out.add(who + " on " + page.name() + ": the name '" + n + "'");
                    }
                }
            }
            for (String p : s.passages()) {
                if (text.contains(p)) {
                    out.add(who + " on " + page.name() + ": passage text '" + p + "'");
                }
            }
        }
        return out;
    }

    static String name(String volume) {
        return volume.substring(volume.indexOf('=') + 1, volume.indexOf(','));
    }

    static String title(PilotBank.Doc d) {
        Matcher m = TITLE.matcher(d.text());
        return m.find() ? m.group(1).strip() : null;
    }

    /** A passage of the document's body, lower case: 60 characters of its first long line of plain words (no table, heading or front matter). */
    static String passage(PilotBank.Doc d) {
        String text = d.text();
        int front = text.startsWith("---") ? text.indexOf("\n---", 3) : -1;
        String body = front < 0 ? text : text.substring(front + 4);
        for (String line : body.split("\n")) {
            String l = line.strip();
            if (l.length() >= 60 && !l.startsWith("#") && !l.startsWith("|") && !l.startsWith("-") && PLAIN.matcher(l).matches()) {
                return l.substring(0, 60).toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }
}
