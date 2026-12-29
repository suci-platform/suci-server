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
}
