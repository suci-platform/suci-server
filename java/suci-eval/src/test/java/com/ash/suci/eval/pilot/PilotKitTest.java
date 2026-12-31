// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.pilot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** The kit without a server: the home, its manifest and sign-ins, what remove refuses, the documents it seeds. */
class PilotKitTest {

    Path base;
    final ByteArrayOutputStream said = new ByteArrayOutputStream();
    final PilotKit kit = new PilotKit(new PrintStream(said, true, StandardCharsets.UTF_8));

    @BeforeEach
    void folder() throws IOException {
        Path scratch = Path.of(System.getProperty("user.home"), "suci-bench-scratch", "tmp", "s18-kit");
        Files.createDirectories(scratch);
        base = Files.createTempDirectory(scratch, "kit");
    }

    @AfterEach
    void clean() throws IOException {
        PilotHome.deleteTree(base);
    }

    @Test
    void removeAndStopRefuseAFolderTheKitDidNotMake() throws IOException {
        Path mine = Files.createDirectories(base.resolve("mine"));
        Files.writeString(mine.resolve("keep.txt"), "mine");
        PilotHome home = new PilotHome(mine);
        assertThrows(IllegalStateException.class, () -> kit.remove(home));
        assertThrows(IllegalStateException.class, () -> kit.stop(home));
        assertEquals(2, kit.run(new String[] {"remove", "--home", mine.toString()}));
        assertTrue(Files.exists(mine.resolve("keep.txt")));
        // a manifest copied from another home is refused too
        Files.createDirectories(home.pilot());
        Files.writeString(home.manifest(), "{\"home\":\"/somewhere/else\",\"made\":[]}");
        assertThrows(IllegalStateException.class, () -> kit.remove(home));
        assertTrue(Files.exists(mine.resolve("keep.txt")));
    }

    @Test
    void installRefusesAHomeThatIsNotEmpty() throws IOException {
        Files.writeString(base.resolve("something"), "x");
        assertThrows(IllegalStateException.class,
                () -> kit.install(new PilotKit.Install(base, "jdbc:postgresql://127.0.0.1:1/x", "u", null, 19590, null, "suci_s18kit_")));
        assertEquals(List.of("something"), names(base));
    }

    @Test
    void signInsAreOwnerOnlyAndAPersonIsListedOnce() throws IOException {
        PilotHome home = new PilotHome(base.resolve("home"));
        home.addSignIn("priya", "first");
        home.addSignIn("marc", "second");
        home.addSignIn("priya", "another");
        assertEquals("first", home.readSignIns().get("priya"));
        assertEquals(List.of("priya", "marc"), List.copyOf(home.readSignIns().keySet()));
        if (Files.getFileStore(home.signIns()).supportsFileAttributeView("posix")) {
            assertTrue(Files.getPosixFilePermissions(home.signIns()).stream().allMatch(p -> p == PosixFilePermission.OWNER_READ
                    || p == PosixFilePermission.OWNER_WRITE));
        }
    }

    @Test
    void theDocumentsAreOldestFirstAndEveryOneHasAPlaceTheDirectoryAllows() throws IOException {
        var docs = PilotBank.documents();
        assertEquals(19, docs.size());
        for (int i = 1; i < docs.size(); i++) {
            assertFalse(docs.get(i).effective().isBefore(docs.get(i - 1).effective()));
        }
        for (var d : docs) {
            assertTrue(d.volume().startsWith("cn=") && d.volume().contains(",ou="), d.volume());
            assertEquals("ou", d.volume().split(",")[1].substring(0, 2));
            assertEquals("ou", d.volume().split(",")[2].substring(0, 2), "a Volume sits in a Stack under a Wing: " + d.volume());
            Instant at = d.effectiveAt(Instant.parse("2026-12-30T00:00:00Z"));
            assertTrue(!at.isAfter(Instant.parse("2026-12-30T00:00:00Z")), "no Edition is dated into the future");
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
    void installMakesAManifestSecretsAndADatabaseAndRemoveTakesThemAway() throws Exception {
        String url = System.getenv("SUCI_TEST_DB_URL");
        String user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        String password = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        Path pwFile = Files.writeString(base.resolve("pw"), password + "\n");
        Path dir = base.resolve("home-" + UUID.randomUUID().toString().substring(0, 8));
        PilotHome home = new PilotHome(dir);
        kit.install(new PilotKit.Install(dir, url, user, pwFile, 19590, base.resolve("models"), "suci_s18kit_"));
        String database = home.readManifest().path("database").asText();
        try {
            assertTrue(database.startsWith("suci_s18kit_"));
            assertEquals(1, databases(url, user, password, database));
            assertEquals(List.of(PilotBank.ADMIN, PilotBank.APPROVER), List.copyOf(home.readSignIns().keySet()));
            String settings = Files.readString(home.settings());
            assertTrue(settings.contains("suci.demo=true") && settings.contains(database));
            for (String secret : home.readSignIns().values()) {
                assertFalse(settings.contains(secret) || Files.readString(home.manifest()).contains(secret)
                        || said.toString(StandardCharsets.UTF_8).contains(secret), "a password outside the owner-only files");
            }
            Files.writeString(dir.resolve("notes.txt"), "not the kit's");
            kit.remove(home);
            assertEquals(0, databases(url, user, password, database));
            assertEquals(List.of("notes.txt"), names(dir), "only what install made is gone");
        } finally {
            try (Connection c = DriverManager.getConnection(url, user, password); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + database + " WITH (FORCE)");
            }
        }
    }

    private static int databases(String url, String user, String password, String name) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, password); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM pg_database WHERE datname = '" + name + "'")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static List<String> names(Path dir) throws IOException {
        try (var all = Files.list(dir)) {
            return all.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }
}
