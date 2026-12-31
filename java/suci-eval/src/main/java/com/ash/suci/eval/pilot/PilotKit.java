// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.pilot;

import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.InetAddress;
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
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * The pilot kit (S18 contract §1): {@code pilot install|start|stop|seed|check|remove --home DIR}. {@code install} makes a fresh database from
 * the schema file and one home holding the lake, the keys, the settings and the sign-ins, and asks for no other setting. {@code remove} takes
 * away what {@code install} made, by its manifest, and refuses a folder that has none.
 */
public final class PilotKit {

    static final int DEFAULT_PORT = 19590;
    static final String ANSWER_MODEL = "phi-4-mini-instruct-q4km";
    /** SQLSTATE insufficient_privilege: a database user that is not a superuser may not set log_parameter_max_length. */
    static final String INSUFFICIENT_PRIVILEGE = "42501";
    /** The one sentence when it may not (v11 ruling 13). */
    public static final String NO_SUPERUSER = "The pilot's database user cannot set log_parameter_max_length; run the install as a PostgreSQL superuser.";
    private static final Duration START_WAIT = Duration.ofMinutes(10);
    private static final SecureRandom RANDOM = new SecureRandom();

    /** What {@code install} is told; only the home is required. {@code databasePrefix} exists for tests, which name their own databases. */
    public record Install(Path home, String dbUrl, String dbUser, Path dbPasswordFile, int port, Path modelsDir, String databasePrefix) {
    }

    private final java.io.PrintStream out;

    public PilotKit(java.io.PrintStream out) {
        this.out = out;
    }

    public static void main(String[] args) {
        System.exit(new PilotKit(System.out).run(args));
    }

    int run(String[] args) {
        try {
            if (args.length == 0) {
                return usage();
            }
            Map<String, String> o = options(args);
            Path home = Path.of(required(o, "home"));
            switch (args[0]) {
                case "install" -> install(new Install(home, o.getOrDefault("db-url", "jdbc:postgresql://127.0.0.1:5432/postgres"),
                        o.getOrDefault("db-user", "postgres"), path(o.get("db-password-file")),
                        Integer.parseInt(o.getOrDefault("port", Integer.toString(DEFAULT_PORT))), path(o.get("models-dir")),
                        System.getProperty("suci.pilot.database-prefix", "suci_pilot_")));
                case "start" -> start(new PilotHome(home), path(o.get("server-jar")));
                case "stop" -> stop(new PilotHome(home));
                case "seed" -> seed(new PilotHome(home), path(o.get("server-jar")), o.containsKey("replay"));
                case "check" -> {
                    return check(new PilotHome(home), path(o.get("server-jar")));
                }
                case "remove" -> remove(new PilotHome(home));
                default -> {
                    return usage();
                }
            }
            return 0;
        } catch (IllegalStateException | IllegalArgumentException e) {
            System.err.println("pilot: " + e.getMessage());
            return 2;
        } catch (IOException | SQLException e) {
            System.err.println("pilot: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return 2;
        }
    }

    private int usage() {
        System.err.println("usage: pilot install|start|stop|seed [--replay]|check|remove --home DIR");
        System.err.println("  install also takes: --db-url URL --db-user U --db-password-file F --port N --models-dir D");
        return 2;
    }

    private static Map<String, String> options(String[] args) {
        Map<String, String> o = new HashMap<>();
        for (int i = 1; i < args.length; i++) {
            if (!args[i].startsWith("--")) {
                throw new IllegalArgumentException("unknown argument " + args[i]);
            }
            String name = args[i].substring(2);
            if (name.equals("replay")) {
                o.put(name, "true");
            } else if (i + 1 < args.length) {
                o.put(name, args[++i]);
            } else {
                throw new IllegalArgumentException("--" + name + " needs a value");
            }
        }
        return o;
    }

    private static String required(Map<String, String> o, String name) {
        String v = o.get(name);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("--" + name + " is required");
        }
        return v;
    }

    private static Path path(String s) {
        return s == null || s.isBlank() ? null : Path.of(s);
    }

    // ------------------------------------------------------------------------------------------------------------------------- install

    public void install(Install in) throws IOException, SQLException {
        PilotHome home = new PilotHome(in.home());
        Path dir = home.home();
        boolean created = !Files.exists(dir);
        if (!created) {
            try (Stream<Path> inside = Files.isDirectory(dir) ? Files.list(dir) : null) {
                if (inside == null || inside.findAny().isPresent()) {
                    throw new IllegalStateException(dir + " exists and is not an empty folder; install needs a new one.");
                }
            }
        }
        String password = in.dbPasswordFile() == null ? System.getenv().getOrDefault("SUCI_DB_PASSWORD", "")
                : Files.readAllLines(in.dbPasswordFile(), StandardCharsets.UTF_8).stream().findFirst().orElse("");
        String name = in.databasePrefix() + hex(6);
        String url = in.dbUrl().replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(in.dbUrl(), in.dbUser(), password); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
            // CONFIGURATION: Sūci's sessions never log statement parameters (the DSAR search refuses to run otherwise)
            try {
                st.execute("ALTER DATABASE " + name + " SET log_parameter_max_length = 0");
            } catch (SQLException e) {
                if (!INSUFFICIENT_PRIVILEGE.equals(e.getSQLState())) {
                    throw e;
                }
                try {
                    st.execute("DROP DATABASE " + name);              // the half-made database is not left behind
                } catch (SQLException ignored) {
                    // the refusal below is what the person needs to hear
                }
                throw new IllegalStateException(NO_SUPERUSER, e);
            }
        }
        try {
            Files.createDirectories(home.pilot());
            PilotHome.permissions(home.pilot(), "rwx------");
            for (String sub : List.of("lake", "keys", "tmp")) {
                Files.createDirectories(dir.resolve(sub));
            }
            PilotHome.permissions(dir.resolve("keys"), "rwx------");
            Path models = in.modelsDir() != null ? in.modelsDir() : checkoutModels();
            boolean madeModels = models == null;
            if (madeModels) {
                models = Files.createDirectories(dir.resolve("models"));
            }
            models = models.toAbsolutePath().normalize();

            ObjectNode m = PilotHome.JSON.createObjectNode();
            m.put("home", dir.toString()).put("createdHome", created).put("adminDbUrl", in.dbUrl()).put("dbUser", in.dbUser())
                    .put("database", name).put("databasePrefix", in.databasePrefix()).put("port", in.port()).put("modelsDir", models.toString());
            ArrayNode made = m.putArray("made");
            // the server also makes cache, work, run and tmp under its home; nothing else in the home is ever removed
            List.of("pilot", "lake", "keys", "tmp", "cache", "work", "run", "data").forEach(made::add);
            if (madeModels) {
                made.add("models");
            }
            home.writeManifest(m);

            String admin = secret(), approver = secret();
            home.addSignIn(PilotBank.ADMIN, admin);
            home.addSignIn(PilotBank.APPROVER, approver);
            PilotHome.replace(home.secrets(), "# Secrets of this pilot; owner-only.\n"
                    + "db.catalog.password=" + password + "\n"
                    + "suci.auth.token-secret=" + secret() + secret() + "\n"
                    + "suci.identity.seed-password=" + admin + "\n"
                    + "suci.identity.seed-approver-password=" + approver + "\n", true);
            PilotHome.replace(home.settings(), "# The pilot's server settings. Local only: no outbound address is configured.\n"
                    + "suci.demo=true\n"
                    + "suci.home=" + slashes(dir) + "\n"
                    + "db.catalog.url=" + url + "\n"
                    + "db.catalog.user=" + in.dbUser() + "\n"
                    + "lake.editions.root=" + slashes(dir.resolve("lake")) + "\n"
                    + "suci.keys.dir=" + slashes(dir.resolve("keys")) + "\n"
                    + "suci.models.dir=" + slashes(models) + "\n"
                    + "suci.node.id=pilot-1\n"
                    + "suci.node.address=http://127.0.0.1:" + in.port() + "\n", false);
            try (Connection c = DriverManager.getConnection(url, in.dbUser(), password)) {
                SchemaFile.build(c);
            }
        } catch (IOException | SQLException | RuntimeException e) {
            drop(in.dbUrl(), in.dbUser(), password, in.databasePrefix(), name);
            PilotHome.deleteTree(home.pilot());
            throw e;
        }
        out.println("Installed in " + dir + " with the database " + name + ".");
        out.println("Sign-ins are in " + home.signIns() + " (only you can read it). Next: pilot seed --home " + dir);
    }

    private static Path checkoutModels() {
        String d = System.getProperty("suci.models.checkout-dir");
        return d == null || !Files.isDirectory(Path.of(d)) ? null : Path.of(d);
    }

    private static String slashes(Path p) {
        return p.toString().replace('\\', '/');
    }

    private static String secret() {
        byte[] b = new byte[24];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static String hex(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return java.util.HexFormat.of().formatHex(b);
    }

    /** Drops only a database the kit made: its prefix as the manifest stores it and 12 hex digits (S18 review, non-blocking 5). */
    static void drop(String adminUrl, String user, String password, String prefix, String database) throws SQLException {
        if (prefix == null || prefix.isEmpty() || !prefix.matches("[a-z0-9_]+") || !database.startsWith(prefix)
                || !database.substring(prefix.length()).matches("[0-9a-f]{12}")) {
            throw new IllegalStateException("the manifest's database name is not one the kit makes.");
        }
        try (Connection c = DriverManager.getConnection(adminUrl, user, password); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + database + " WITH (FORCE)");
        }
    }

    // ------------------------------------------------------------------------------------------------------------------- start and stop

    /** Starts the server as a child of this home unless it already answers: temporary files and the log stay under the home. */
    public void start(PilotHome home, Path jar) throws IOException {
        ObjectNode m = home.readManifest();
        int port = m.path("port").asInt();
        if (ours(m).isPresent()) {
            await(port, ours(m).get());
            out.println("The server is running on http://127.0.0.1:" + port + ".");
            return;
        }
        try (ServerSocket probe = new ServerSocket(port, 1, InetAddress.getLoopbackAddress())) {
            probe.setReuseAddress(true);
        } catch (IOException e) {
            throw new IllegalStateException("port " + port + " is taken by another program; nothing was started.");
        }
        Path server = jar != null ? jar.toAbsolutePath() : serverJar();
        Path tmp = Files.createDirectories(home.home().resolve("tmp"));
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder p = new ProcessBuilder(java, "--enable-native-access=ALL-UNNAMED", "-Djava.io.tmpdir=" + tmp,
                "-Dsuci.settings.file=" + home.settings() + "," + home.secrets(), "-jar", server.toString(), "--server.port=" + port,
                "--server.address=127.0.0.1");
        p.directory(home.home().toFile());
        // the pilot's settings files are the whole configuration: a SUCI_ variable of the shell that runs the kit must not reach into it
        p.environment().keySet().removeIf(k -> k.startsWith("SUCI_"));
        p.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(home.log().toFile()));
        if (!Files.exists(home.log())) {
            Files.createFile(home.log());
            PilotHome.permissions(home.log(), "rw-------");
        }
        Process child = p.start();
        m.put("pid", child.pid());
        m.put("command", child.info().command().orElse(java));
        m.put("startedAt", child.info().startInstant().map(Instant::toString).orElse(""));
        home.writeManifest(m);
        out.println("Starting the server; waiting until it is ready (log: " + home.log() + ").");
        await(port, child.toHandle());
        out.println("The server is running on http://127.0.0.1:" + port + ".");
    }

    private static Path serverJar() {
        String first = System.getProperty("java.class.path", "").split(java.io.File.pathSeparator)[0];
        if (!first.endsWith(".jar") || !Files.isRegularFile(Path.of(first))) {
            throw new IllegalStateException("name the server jar with --server-jar.");
        }
        return Path.of(first).toAbsolutePath();
    }

    private void await(int port, ProcessHandle child) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        HttpRequest ready = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/health/ready"))
                .timeout(Duration.ofSeconds(5)).build();
        Instant until = Instant.now().plus(START_WAIT);
        while (true) {
            try {
                if (http.send(ready, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
                    return;
                }
            } catch (IOException e) {
                // not listening yet
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted");
            }
            if (!child.isAlive()) {
                throw new IllegalStateException("the server stopped while starting; see the log in the home.");
            }
            if (Instant.now().isAfter(until)) {
                throw new IllegalStateException("the server did not become ready; see the log in the home.");
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted");
            }
        }
    }

    /** The process the manifest names, only when it is still the one the kit started: same program, same start instant. */
    private static Optional<ProcessHandle> ours(ObjectNode m) {
        if (!m.hasNonNull("pid")) {
            return Optional.empty();
        }
        return ProcessHandle.of(m.path("pid").asLong()).filter(ProcessHandle::isAlive)
                .filter(h -> h.info().command().map(c -> c.equals(m.path("command").asText())).orElse(false))
                .filter(h -> h.info().startInstant().map(Instant::toString).orElse("").equals(m.path("startedAt").asText()));
    }

    public void stop(PilotHome home) throws IOException {
        ObjectNode m = home.readManifest();
        Optional<ProcessHandle> h = ours(m);
        if (h.isPresent()) {
            h.get().destroy();
            try {
                h.get().onExit().get(60, TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                h.get().destroyForcibly();
                h.get().onExit().join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted");
            } catch (java.util.concurrent.ExecutionException e) {
                throw new IllegalStateException("the server could not be stopped: " + e.getCause());
            }
            out.println("The server is stopped.");
        } else {
            out.println("No server of this home is running.");
        }
        m.remove(List.of("pid", "command", "startedAt"));
        home.writeManifest(m);
    }

    // ------------------------------------------------------------------------------------------------------------------- seed and check

    private PilotClient client(PilotHome home) throws IOException {
        ObjectNode m = home.readManifest();
        Properties secrets = home.readSecrets();
        return new PilotClient("http://127.0.0.1:" + m.path("port").asInt(), secrets.getProperty("suci.auth.token-secret"));
    }

    private void seed(PilotHome home, Path jar, boolean replay) throws IOException {
        start(home, jar);
        PilotSeed.Llm llm = answerModel(Path.of(home.readManifest().path("modelsDir").asText()));
        List<String> owed = new PilotSeed(home, client(home), llm, replay, out::println).run();
        out.println("Seeded. Sign-ins are in " + home.signIns() + ".");
        owed.forEach(s -> out.println("Owed: " + s));
    }

    /** The bundled answering model's {@code models.lock} entry, from its folder's manifest; null when the folder is not there. */
    static PilotSeed.Llm answerModel(Path models) throws IOException {
        Path folder = models.resolve(ANSWER_MODEL);
        if (!Files.isRegularFile(folder.resolve("pieces.json")) || !Files.isRegularFile(folder.resolve("card.md"))) {
            return null;
        }
        JsonNode pieces = PilotHome.JSON.readTree(folder.resolve("pieces.json").toFile());
        ObjectNode entry = PilotHome.JSON.createObjectNode();
        entry.put("role", "llm").put("source", pieces.path("source").asText()).put("revision", pieces.path("revision").asText())
                .put("licence", pieces.path("licence").asText());
        entry.putObject("licence_evidence").put("url", pieces.path("source").asText()).put("line", "licence: " + pieces.path("licence").asText());
        ObjectNode files = entry.putObject("files");
        pieces.path("files").properties().forEach(f -> {
            if (f.getKey().endsWith(".gguf")) {
                files.putObject(f.getKey()).put("sha256", f.getValue().path("sha256").asText()).put("size", f.getValue().path("size").asLong());
            }
        });
        try {
            entry.putObject("card").put("path", ANSWER_MODEL + "/card.md").put("sha256", java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(folder.resolve("card.md")))));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        return files.isEmpty() ? null : new PilotSeed.Llm(ANSWER_MODEL, entry);
    }

    private int check(PilotHome home, Path jar) throws IOException {
        start(home, jar);
        boolean failed = false;
        List<String> addresses = new ArrayList<>();
        for (String line : Files.readAllLines(home.settings(), StandardCharsets.UTF_8)) {
            String key = line.split("=", 2)[0].strip();
            if (key.endsWith("base-url") || key.endsWith("endpoint") || key.endsWith("proxy")) {
                addresses.add(key);
            }
        }
        out.println("    settings  " + (addresses.isEmpty() ? "PASS               no outbound address is configured"
                : "FAIL               an outbound address is configured: " + addresses));
        failed |= !addresses.isEmpty();
        PilotTour tour = new PilotTour(home, client(home));
        for (int i = 1; i <= PilotTour.STOPS; i++) {
            PilotTour.Result r = tour.run(i);
            out.println(r.line());
            failed |= r.outcome() != PilotTour.Outcome.PASS;      // a stop that did not run is not green (S18 review B3)
        }
        return failed ? 1 : 0;
    }

    // -------------------------------------------------------------------------------------------------------------------------- remove

    public void remove(PilotHome home) throws IOException, SQLException {
        ObjectNode m = home.readManifest();
        String password = home.readSecrets().getProperty("db.catalog.password", "");
        stop(home);
        drop(m.path("adminDbUrl").asText(), m.path("dbUser").asText(), password, m.path("databasePrefix").asText(null), m.path("database").asText());
        for (JsonNode made : m.path("made")) {
            String name = made.asText();
            Path p = home.home().resolve(name).normalize();
            // only direct children of the home: a manifest someone edited cannot send this elsewhere
            if (home.home().equals(p.getParent()) && !name.equals("pilot")) {
                PilotHome.deleteTree(p);
            }
        }
        // the manifest goes last, so that a remove that was cut short can be run again
        PilotHome.deleteTree(home.pilot());
        if (m.path("createdHome").asBoolean()) {
            try (Stream<Path> left = Files.list(home.home())) {
                if (left.findAny().isEmpty()) {
                    Files.delete(home.home());
                }
            }
        }
        out.println("Removed the database and what install made.");
    }
}
