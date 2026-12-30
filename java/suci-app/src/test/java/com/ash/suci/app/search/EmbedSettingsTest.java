// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;

/** The embedder's modes and settings (S11 §6): in-server by default, worker when an endpoint is named, off on request. */
class EmbedSettingsTest {

    static EmbedSettings of(Map<String, String> m) {
        return EmbedSettings.from(m::get);
    }

    @Test
    void inServerIsTheDefaultAndANamedWorkerKeepsItsMode() {
        EmbedSettings d = of(Map.of("suci.home", "home"));
        assertEquals(EmbedSettings.Mode.IN_SERVER, d.mode());
        assertTrue(d.on() && d.inServer() && !d.remote());
        assertEquals(Path.of("home").toAbsolutePath().normalize().resolve("cache").resolve("models"), d.cacheDir());
        assertEquals(2, d.queryThreads());
        assertEquals(Math.max(1, Math.min(16, Runtime.getRuntime().availableProcessors() / 4)), d.passageThreads());
        assertFalse(Files.isDirectory(d.modelsDir()), "under test the default models folder does not exist: " + d.modelsDir());
        EmbedSettings w = of(Map.of("suci.search.embed.endpoint", "localhost:50061"));
        assertEquals(EmbedSettings.Mode.WORKER, w.mode());
        assertEquals(EmbedSettings.Mode.OFF, of(Map.of("suci.search.embed.mode", "off")).mode());
        assertEquals(EmbedSettings.Mode.IN_SERVER, of(Map.of("suci.search.embed.mode", "in-server", "suci.search.embed.endpoint", "localhost:1")).mode());
        assertEquals(Path.of("m").toAbsolutePath().normalize(), of(Map.of("suci.search.embed.models-dir", "m")).modelsDir());
    }

    @Test
    void theModelsFolderIsTheOverrideThenTheSettingThenBesideTheJarThenTheCheckout(@TempDir Path dir) throws Exception {
        Path beside = dir.resolve("models"), checkout = Files.createDirectories(dir.resolve("suci-models"));
        Path set = Path.of("set").toAbsolutePath().normalize();
        assertEquals(set, of(Map.of("suci.models.dir", "set")).modelsDir());
        assertEquals(Path.of("o").toAbsolutePath().normalize(), of(Map.of("suci.search.embed.models-dir", "o", "suci.models.dir", "set")).modelsDir());
        assertEquals(set, EmbedSettings.modelsDir(null, "set", beside, checkout.toString()));
        assertEquals(checkout, EmbedSettings.modelsDir(null, " ", beside, checkout.toString()));
        assertEquals(beside, EmbedSettings.modelsDir(null, null, beside, dir.resolve("none").toString()), "nothing there: the path beside the jar is named");
        Files.createDirectories(beside);
        assertEquals(beside, EmbedSettings.modelsDir(null, null, beside, checkout.toString()));
    }

    @Test
    void wrongSettingsAreRefusedWithOneSentence() {
        assertEquals("suci.search.embed.mode must be in-server, worker or off: gpu",
                assertThrows(IllegalArgumentException.class, () -> of(Map.of("suci.search.embed.mode", "gpu"))).getMessage());
        assertEquals("suci.search.embed.mode is worker but suci.search.embed.endpoint is empty",
                assertThrows(IllegalArgumentException.class, () -> of(Map.of("suci.search.embed.mode", "worker"))).getMessage());
        assertEquals("suci.search.embed.passage-threads must be a whole number from 1 to 16: 17",
                assertThrows(IllegalArgumentException.class, () -> of(Map.of("suci.search.embed.passage-threads", "17"))).getMessage());
        assertEquals("suci.search.embed.query-threads must be a whole number from 1 to 8: 0",
                assertThrows(IllegalArgumentException.class, () -> of(Map.of("suci.search.embed.query-threads", "0"))).getMessage());
    }

    @Test
    void nothingIsHostedUntilAnEndpointIsNamedAndTheKeyIsNeverPrinted() {
        assertFalse(of(Map.of()).hostedOn(), "off by default");
        assertFalse(of(Map.of("suci.search.embed.hosted.api-key", "sk-1", "suci.search.embed.hosted.residency", "external")).hostedOn());
        EmbedSettings h = of(Map.of("suci.search.embed.hosted.base-url", "https://gw.bank.example", "suci.search.embed.hosted.residency", "bank-cloud",
                "suci.search.embed.hosted.api-key", "sk-never-printed-77", "suci.search.embed.hosted.tokens-per-day", "5000000",
                "suci.search.embed.batch", "16"));
        assertTrue(h.hostedOn());
        assertEquals("https://gw.bank.example/v1/embeddings", h.hosted().endpoint().endpoint().toString());
        assertEquals(new com.ash.suci.embed.hosted.RateGate.Caps(300, 1_000_000, 5_000_000), h.hosted().caps());
        assertEquals(100_000, h.hosted().batchChars());
        assertFalse(h.hosted().allowExternal());
        assertEquals(16, h.hostedSettings().maxBatch());
        assertEquals(3, h.hostedSettings().attempts());
        assertFalse(h.toString().contains("sk-never-printed-77"), h.toString());
        assertFalse(h.hosted().endpoint().toString().contains("sk-never-printed-77"));
        assertEquals(EmbedSettings.Mode.IN_SERVER, h.mode(), "the file model still runs as its mode says");
    }

    @Test
    void aHostedEndpointOffThisHostIsHttpsAndHasAResidency() {
        assertThrows(IllegalArgumentException.class, () -> of(Map.of("suci.search.embed.hosted.base-url", "http://gw.bank.example",
                "suci.search.embed.hosted.residency", "bank-cloud")));
        assertThrows(IllegalArgumentException.class, () -> of(Map.of("suci.search.embed.hosted.base-url", "https://gw.bank.example")));
        String m = assertThrows(IllegalArgumentException.class, () -> of(Map.of("suci.search.embed.hosted.base-url", "https://gw.bank.example",
                "suci.search.embed.hosted.residency", "local", "suci.search.embed.hosted.requests-per-minute", "0"))).getMessage();
        assertEquals("suci.search.embed.hosted.requests-per-minute must be a whole number from 1 to 100000.", m);
        assertTrue(of(Map.of("suci.search.embed.hosted.base-url", "http://127.0.0.1:8080", "suci.search.embed.hosted.residency", "local")).hostedOn(),
                "a model server on this host");
    }
}
