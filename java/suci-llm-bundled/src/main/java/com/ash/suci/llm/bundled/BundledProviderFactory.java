// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.bundled;

import com.ash.suci.llm.LlmSettings;
import com.ash.suci.llm.spi.LlmProvider;
import com.ash.suci.llm.spi.LlmProviderFactory;
import com.ash.suci.llm.spi.LlmStatus;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Makes the {@code bundled} providers and reports the first of them under {@code llm} in {@code /api/v1/health/ready}. Without one configured it
 * reports {@code off} or {@code idle} as the server would without this module. Closing it stops every child it started.
 */
public final class BundledProviderFactory implements LlmProviderFactory, LlmStatus, AutoCloseable {

    private final BundledSettings settings;
    private final BundledProvider.Audit audit;
    private final java.util.function.Supplier<LlmSettings> llm;
    private final List<BundledProvider> made = new CopyOnWriteArrayList<>();

    public BundledProviderFactory(BundledSettings settings, BundledProvider.Audit audit, java.util.function.Supplier<LlmSettings> llm) {
        this.settings = settings;
        this.audit = audit;
        this.llm = llm;
    }

    @Override
    public String kind() {
        return LlmSettings.BUNDLED;
    }

    @Override
    public LlmProvider create(LlmSettings.Provider config, LlmSettings llmSettings) {
        BundledProvider p = BundledProvider.create(config, llmSettings, settings, audit);
        made.add(p);
        if (settings.start() == BundledSettings.Start.AT_BOOT) {
            p.startInBackground();
        }
        return p;
    }

    /**
     * Why this node cannot run the bundled model, in one sentence, or null when its model folder and a runtime for this platform are there. Read
     * once at start when {@code suci.llm.providers} is not set: only then does the default become {@code bundled}, so a node without the models
     * folder has Tier 3 off exactly as before, and nothing retries.
     */
    public static String missing(BundledSettings s, String model) {
        java.nio.file.Path folder = s.modelsDir().resolve(model);
        if (!java.nio.file.Files.isRegularFile(folder.resolve(com.ash.suci.embed.ModelPieces.MANIFEST))) {
            return "The bundled language model is not available on this node: there is no model folder " + folder + ", so Tier 3 is off.";
        }
        if (s.runtimeDir() != null) {
            return null;
        }
        String platform = RuntimePackage.platform();
        if (platform == null) {
            return "The bundled language model is not available on this node: no runtime is built for " + System.getProperty("os.name") + " on "
                    + System.getProperty("os.arch") + ", so Tier 3 is off.";
        }
        java.nio.file.Path runtime = s.modelsDir().resolve("runtime").resolve(s.runtime()).resolve(platform);
        if (!java.nio.file.Files.isDirectory(runtime)) {
            return "The bundled language model is not available on this node: there is no runtime folder " + runtime + ", so Tier 3 is off.";
        }
        return null;
    }

    public BundledSettings settings() {
        return settings;
    }

    public List<BundledProvider> providers() {
        return List.copyOf(made);
    }

    @Override
    public Map<String, Object> report() {
        if (!made.isEmpty()) {
            return made.getFirst().report();
        }
        LlmSettings s = llm.get();
        return Map.of("state", s != null && s.enabled() ? IDLE : OFF);
    }

    @Override
    public void close() {
        made.forEach(BundledProvider::close);
    }
}
