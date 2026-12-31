// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.bundled;

import com.ash.suci.embed.ModelPieces;
import com.ash.suci.llm.LlmGateway.Residency;
import com.ash.suci.llm.LlmSettings;
import com.ash.suci.llm.provider.OpenAiCompatibleProvider;
import com.ash.suci.llm.spi.Completion;
import com.ash.suci.llm.spi.CompletionRequest;
import com.ash.suci.llm.spi.LlmProvider;
import com.ash.suci.llm.spi.LlmStatus;
import com.ash.suci.llm.spi.ProviderException;
import com.ash.suci.llm.spi.ProviderInfo;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The provider kind {@code bundled} (Sprint 13): the model that ships with the server, run by llama.cpp's {@code llama-server} as a child process
 * of this node. It owns the child and hands the wire work to {@link OpenAiCompatibleProvider} pointed at it; policy, budgets, redaction, output
 * checks and the evidence stay the gateway's.
 *
 * <ul>
 * <li>Identity: {@code modelDigest} is the SHA-256 of the joined GGUF, read from the pinned manifest before anything starts, so it is the card's
 * {@code model_sha256} and the replay key's digest whether or not the model is running. Residency {@code local}, fixed here.
 * <li>Start: on the first call (or in the background at boot): memory checked against the pinned model size (refused with one sentence when
 * short, before a byte is joined), the pieces joined and checked, the runtime unpacked and checked, the child started and asked
 * {@code /health}, then one fixed warm-up completion, and the child still running a moment after it. Only then ready. A refused start is
 * not tried again for {@code REFUSAL_PAUSE} (60 s): calls meanwhile get the same sentence, with when to try again.
 * <li>One request at a time (the gateway's slots, {@code concurrency} 1). A child that dies fails its call as a provider failure and is started
 * again on a later call after a growing pause, at most {@value #RESTARTS} times in 10 minutes; then the provider is unavailable until the
 * server restarts or an administrator calls {@link #restart()}.
 * <li>Idle stop: after {@code idle-minutes} without a call the child is stopped, giving its memory back.
 * <li>Each start, stop and failure to start writes one audit record ({@code llm.model.load}, ALLOWED or FAILED) through {@link Audit}. Nothing
 * this class logs or audits holds a prompt or a passage.
 * </ul>
 */
public final class BundledProvider implements LlmProvider, LlmStatus, AutoCloseable {

    static final int RESTARTS = 3;
    static final Duration RESTART_WINDOW = Duration.ofMinutes(10);
    /** After a refused start, no new attempt for this long, so a run of calls never joins gigabytes or starts a child once each. */
    static final Duration REFUSAL_PAUSE = Duration.ofSeconds(60);
    /**
     * S13 review item 19: how long a close or a restart waits for the lock. A start holds it for minutes (joining, loading, warming up), and a
     * stuck child must never hang the server's shutdown: past this, close ends the child without the lock and the start fails on its own.
     */
    static final Duration LOCK_WAIT = Duration.ofSeconds(10);
    /** How long a warmed-up child must keep running before it counts as ready. */
    static final Duration SETTLE = Duration.ofMillis(250);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(BundledProvider.class);
    /** The warm-up: fixed, a few tokens, no document text. */
    static final CompletionRequest WARM_UP = new CompletionRequest("Answer in JSON.", "Reply with ok set to true.", "warmup",
            "{\"type\":\"object\",\"properties\":{\"ok\":{\"type\":\"boolean\"}},\"required\":[\"ok\"],\"additionalProperties\":false}", 0, 0L, 16);

    /** Where an audit record goes ({@code llm.model.load}); the server writes it with the node as the actor. */
    @FunctionalInterface
    public interface Audit {
        void record(String outcome, Map<String, Object> detail);
    }

    /** How the child is launched: the executable (a stand-in in tests), the folder of its libraries, and what goes into the record. */
    public record Launch(List<String> command, Path libraryDir, Map<String, Object> detail) {
    }

    /** Makes the launch: in the server, the checked runtime package; in tests, a fake llama-server. */
    @FunctionalInterface
    public interface Launcher {
        Launch prepare(BundledSettings settings);
    }

    private final LlmSettings.Provider config;
    private final LlmSettings llm;
    private final BundledSettings settings;
    private final Memory memory;
    private final Launcher launcher;
    private final Audit audit;
    private final Clock clock;
    private final ProviderInfo info;
    private final long modelBytes;

    private final Duration lockWait;
    private final ReentrantLock lock = new ReentrantLock();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final ScheduledExecutorService idleCheck;
    // written under the lock; volatile so that a close that cannot get the lock can still end the child (item 19)
    private volatile Child child;
    /** The child of a start in progress (under the lock), so that a close that cannot get the lock can end it. */
    private volatile Child starting;
    // guarded by lock
    private OpenAiCompatibleProvider wire;
    // read without the lock by report(): /health/ready must answer while a start holds the lock for minutes
    private volatile String state = IDLE;
    private volatile String problem;
    private final Deque<Instant> restarts = new ArrayDeque<>();
    private Instant notBefore = Instant.EPOCH;
    private boolean exhausted;
    private boolean everStarted;
    private volatile boolean closed;
    private volatile Instant lastUse;

    BundledProvider(LlmSettings.Provider config, LlmSettings llm, BundledSettings settings, Memory memory, Launcher launcher, Audit audit, Clock clock) {
        this(config, llm, settings, memory, launcher, audit, clock, LOCK_WAIT);
    }

    BundledProvider(LlmSettings.Provider config, LlmSettings llm, BundledSettings settings, Memory memory, Launcher launcher, Audit audit, Clock clock,
            Duration lockWait) {
        this.lockWait = lockWait;
        if (config.residency() != Residency.LOCAL) {
            throw new IllegalArgumentException("llm.provider." + config.name() + " is the bundled model, which is always local");
        }
        this.config = config;
        this.llm = llm;
        this.settings = settings;
        this.memory = memory;
        this.launcher = launcher;
        this.audit = audit;
        this.clock = clock;
        ModelFile.Pinned known = ModelFile.known(settings.modelsDir(), config.model());
        // a model folder neither pinned nor present: the digest falls back to the configured one, so the card gate holds Tier 3 in production
        this.info = new ProviderInfo(config.name(), LlmSettings.BUNDLED, Residency.LOCAL, config.model(),
                known != null ? known.sha256() : config.modelDigest(), true);
        this.modelBytes = known != null ? known.size() : -1;
        this.lastUse = clock.instant();
        Child.endOrphan(settings.pidFile()).ifPresent(pid -> audit("ALLOWED", Map.of("event", "orphan-ended", "pid", pid)));
        if (settings.idle().isZero()) {
            idleCheck = null;
        } else {
            idleCheck = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("suci-llm-bundled-idle").factory());
            long every = Math.max(1, Math.min(60, settings.idle().toSeconds() / 4));
            idleCheck.scheduleWithFixedDelay(this::stopIfIdle, every, every, TimeUnit.SECONDS);
        }
    }

    /** The server's provider: the runtime package of {@code suci.models.dir} for this platform. */
    public static BundledProvider create(LlmSettings.Provider config, LlmSettings llm, BundledSettings settings, Audit audit) {
        return new BundledProvider(config, llm, settings, Memory.system(), BundledProvider::packaged, audit, Clock.systemUTC());
    }

    static Launch packaged(BundledSettings s) {
        RuntimePackage.Ready r = RuntimePackage.prepare(s, RuntimePackage.platform(), s.nodeId());
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("runtime", "llama-server " + r.version());
        d.put("commit", r.commit());
        d.put("platform", r.platform());
        if (r.zipSha256() != null) {
            d.put("runtimeSha256", r.zipSha256());
        }
        if (!r.portable()) {
            d.put("portable", false);
        }
        return new Launch(List.of(r.executable().toString()), r.dir(), d);
    }

    @Override
    public ProviderInfo info() {
        return info;
    }

    @Override
    public Completion complete(CompletionRequest request) throws ProviderException {
        inFlight.incrementAndGet();
        try {
            OpenAiCompatibleProvider w = ready();
            Completion c;
            try {
                c = w.complete(request);
            } catch (ProviderException e) {
                if (e.kind() != ProviderException.Kind.REJECTED) {
                    checkChild();
                }
                throw e;
            }
            // the digest is the joined file's, whatever the child reports as its fingerprint
            return new Completion(c.text(), c.tokensIn(), c.tokensOut(), info.modelDigest(), c.refused());
        } finally {
            lastUse = clock.instant();
            inFlight.decrementAndGet();
        }
    }

    /** Starts the child in the background ({@code start: at-boot}); the server's own start is never delayed. */
    public void startInBackground() {
        Thread.ofPlatform().daemon().name("suci-llm-bundled-start").start(() -> {
            try {
                ready();
            } catch (ProviderException e) {
                // already logged, audited and shown in the status
            }
        });
    }

    /** An administrator's restart: forgets the failures that made the provider unavailable; the next call starts the child. */
    public void restart() {
        if (!tryLock()) {
            throw new IllegalStateException("The bundled language model is still starting; ask for the restart again when it is ready or has failed.");
        }
        try {
            stopChild("restart");
            restarts.clear();
            exhausted = false;
            notBefore = Instant.EPOCH;
            state = IDLE;
            problem = null;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Map<String, Object> report() {
        String st = state, why = problem;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("state", st);
        m.put("provider", config.name());
        m.put("model", config.model());
        m.put("modelSha256", info.modelDigest());
        m.put("threads", settings.threads());
        m.put("contextTokens", settings.contextTokens());
        if (why != null && st.equals(UNAVAILABLE)) {
            m.put("problem", why);
        }
        return m;
    }

    @Override
    public void close() {
        closed = true;                                          // a start in progress sees it and gives its child up
        if (tryLock()) {
            try {
                stopChild("server stop");
            } finally {
                lock.unlock();
            }
        } else {
            // a start holds the lock (a child loading, or stuck): end its child without the lock; the start then fails and sees closed
            Child c = starting, ready = child;
            if (c != null) {
                c.stop();
            }
            if (ready != null && ready != c) {
                ready.stop();
            }
            LOG.warn("Bundled language model {}: a start held the lock for more than {} s at shutdown; its llama-server was ended without it.",
                    config.model(), lockWait.toSeconds());
        }
        if (idleCheck != null) {
            idleCheck.shutdownNow();
        }
    }

    /** The lock within {@link #lockWait}; false when a start still holds it then. */
    private boolean tryLock() {
        try {
            return lock.tryLock(lockWait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------ start

    private OpenAiCompatibleProvider ready() throws ProviderException {
        lock.lock();
        try {
            if (closed) {
                throw new ProviderException(ProviderException.Kind.UNAVAILABLE, "The bundled language model is stopping with the server.");
            }
            if (child != null && child.alive()) {
                return wire;
            }
            if (child != null) {
                died();
            }
            if (exhausted) {
                throw new ProviderException(ProviderException.Kind.UNAVAILABLE, problem);
            }
            Instant now = clock.instant();
            if (now.isBefore(notBefore)) {
                // after a refused start, its own sentence; after a death, the pause
                String why = UNAVAILABLE.equals(state) && problem != null ? problem
                        : "The bundled language model " + config.model() + " stopped and is started again after a pause.";
                throw new ProviderException(ProviderException.Kind.UNAVAILABLE, why, Duration.between(now, notBefore), null);
            }
            return start();
        } finally {
            lock.unlock();
        }
    }

    /** Under the lock. */
    private OpenAiCompatibleProvider start() throws ProviderException {
        state = STARTING;
        problem = null;
        long t0 = System.nanoTime();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("event", "start");
        detail.put("model", config.model());
        detail.put("modelSha256", info.modelDigest());
        detail.put("threads", settings.threads());
        detail.put("contextTokens", settings.contextTokens());
        Child started = null;
        try {
            // the pinned size is known before anything is joined: a machine short of memory is refused without reading the pieces
            if (modelBytes >= 0) {
                String short_ = memoryShort(modelBytes);
                if (short_ != null) {
                    throw refuse(short_, detail, false);
                }
            }
            ModelFile.Ready model;
            try {
                model = ModelFile.prepare(settings.modelsDir(), config.model(), settings.cacheModels(), settings.nodeId());
            } catch (ModelPieces.Failure e) {
                throw refuse("The bundled language model " + config.model() + " is not available: " + e.getMessage() + ".", detail, false);
            }
            if (!model.sha256().equals(info.modelDigest())) {
                throw refuse("The bundled language model " + config.model() + " is not available: its files do not have the SHA-256 the server was built with.",
                        detail, false);
            }
            if (modelBytes < 0) {
                String short_ = memoryShort(model.size());
                if (short_ != null) {
                    throw refuse(short_, detail, false);
                }
            }
            Launch launch;
            try {
                launch = launcher.prepare(settings);
            } catch (ModelPieces.Failure e) {
                throw refuse("The bundled language model " + config.model() + " was not started: its runtime is not usable: " + e.getMessage() + ".", detail,
                        false);
            }
            detail.putAll(launch.detail());
            if (closed) {                                       // S18 review, non-blocking 4: no child is started once the close has come
                throw new ProviderException(ProviderException.Kind.UNAVAILABLE, "The bundled language model is stopping with the server.");
            }
            try {
                started = Child.start(launch.command(), (port, key) -> arguments(model.path(), port, key), settings.keyFile(), settings.pidFile(),
                        settings.logFile(), launch.libraryDir());
                starting = started;
                if (closed) {
                    started.stop();                             // the close came while the child was being started
                }
            } catch (IOException e) {
                throw refuse("The bundled language model " + config.model() + " was not started: its runtime could not be run (" + e.getClass().getSimpleName()
                        + ").", detail, false);
            }
            boolean healthy;
            try {
                healthy = started.awaitHealthy(settings.startTimeout());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                healthy = false;
            }
            if (closed) {
                throw new ProviderException(ProviderException.Kind.UNAVAILABLE, "The bundled language model is stopping with the server.");
            }
            if (!healthy) {
                boolean exited = !started.alive();
                throw refuse("The bundled language model " + config.model() + " was not started: llama-server "
                        + (exited ? "ended while loading the model; see logs/llm-bundled.log." : "did not report ready within " + settings.startTimeout().toSeconds() + " s."),
                        detail, true);
            }
            OpenAiCompatibleProvider w = new OpenAiCompatibleProvider(wireConfig(started), llm.connectTimeout(),
                    Duration.ofSeconds(Math.max(llm.requestTimeout().toSeconds(), settings.startTimeout().toSeconds())));
            if (!warm(w)) {
                throw refuse("The bundled language model " + config.model() + " was not started: its warm-up answer was not the JSON it was asked for.", detail,
                        true);
            }
            boolean running;
            try {
                running = started.stillRunningAfter(SETTLE);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                running = started.alive();
            }
            if (!running) {
                throw refuse("The bundled language model " + config.model() + " was not started: llama-server ended right after its warm-up; see logs/llm-bundled.log.",
                        detail, true);
            }
            if (closed) {
                throw new ProviderException(ProviderException.Kind.UNAVAILABLE, "The bundled language model is stopping with the server.");
            }
            child = started;
            wire = w;
            state = READY;
            everStarted = true;
            lastUse = clock.instant();
            detail.put("pid", started.pid());
            detail.put("joined", model.joined());
            detail.put("millis", (System.nanoTime() - t0) / 1_000_000);
            LOG.info("Bundled language model {} ready (llama-server process {}, {} threads, {} tokens of context).", config.model(), started.pid(),
                    settings.threads(), settings.contextTokens());
            audit("ALLOWED", detail);
            return w;
        } catch (ProviderException e) {
            if (started != null && child != started) {
                started.stop();
            }
            throw e;
        } catch (RuntimeException e) {
            if (started != null && child != started) {
                started.stop();
            }
            throw refuse("The bundled language model " + config.model() + " was not started: " + e.getClass().getSimpleName() + " while starting it.", detail,
                    false);
        } finally {
            starting = null;
        }
    }

    /**
     * One sentence, at ERROR and in the status, and one FAILED record; the server keeps running and a later call tries again. {@code counts}: the
     * child itself failed (ended while loading, never healthy, a bad warm-up, ended after it), which counts toward the restarts as a death does.
     * Either way no start is tried again for {@link #REFUSAL_PAUSE}.
     */
    private ProviderException refuse(String sentence, Map<String, Object> detail, boolean counts) {
        state = UNAVAILABLE;
        problem = sentence;
        LOG.error(sentence);
        detail.put("problem", sentence);
        audit("FAILED", detail);
        if (counts && !pause()) {
            problem = exhaustedSentence();
            LOG.error(problem);
        }
        Instant until = clock.instant().plus(REFUSAL_PAUSE);
        if (until.isAfter(notBefore)) {
            notBefore = until;
        }
        return new ProviderException(ProviderException.Kind.UNAVAILABLE, sentence, REFUSAL_PAUSE, null);
    }

    /** Under the lock: one more restart in the window, with its growing pause (1 s, 2 s, 4 s); false when the window has none left. */
    private boolean pause() {
        Instant now = clock.instant();
        while (!restarts.isEmpty() && restarts.peekFirst().isBefore(now.minus(RESTART_WINDOW))) {
            restarts.removeFirst();
        }
        if (restarts.size() >= RESTARTS) {
            exhausted = true;
            state = UNAVAILABLE;
            return false;
        }
        restarts.addLast(now);
        notBefore = now.plusSeconds(1L << (restarts.size() - 1));
        return true;
    }

    private String exhaustedSentence() {
        return "The bundled language model " + config.model() + " failed " + (RESTARTS + 1)
                + " times in 10 minutes and is not started again until the server restarts.";
    }

    /** Total under {@code min-ram-gb}, or available under the model's size × 1.3 + 1 GB: the sentence, else null. Unknown figures never refuse. */
    String memoryShort(long modelSize) {
        long total = memory.total(), avail = memory.available();
        long gb = 1L << 30;
        if (total >= 0 && settings.minRamGb() > 0 && total < settings.minRamGb() * gb) {
            return "The bundled language model " + config.model() + " was not started: it needs a machine with at least " + settings.minRamGb()
                    + " GB of memory and this one has " + gb(total) + " GB.";
        }
        long need = (long) (modelSize * 1.3) + gb;
        if (avail >= 0 && avail < need) {
            return "The bundled language model " + config.model() + " was not started: it needs about " + gb(need) + " GB of free memory and this machine has "
                    + gb(avail) + " GB.";
        }
        return null;
    }

    private static String gb(long bytes) {
        return BigDecimal.valueOf(bytes).divide(BigDecimal.valueOf(1L << 30), 1, java.math.RoundingMode.HALF_UP).toPlainString();
    }

    /** The child's flags, each confirmed against llama-server v1.2.0's --help (CONFIGURATION.md lists them). */
    List<String> arguments(Path model, int port, Path keyFile) {
        List<String> a = new ArrayList<>();
        a.addAll(List.of("--model", model.toString()));
        a.addAll(List.of("--alias", config.model()));
        a.addAll(List.of("--host", "127.0.0.1", "--port", String.valueOf(port)));
        a.addAll(List.of("--api-key-file", keyFile.toString()));
        a.addAll(List.of("--parallel", "1"));                              // one slot: one request at a time, deterministic batching
        a.addAll(List.of("--threads", String.valueOf(settings.threads()), "--threads-batch", String.valueOf(settings.threads())));
        a.addAll(List.of("--ctx-size", String.valueOf(settings.contextTokens())));
        a.add("--no-webui");
        a.add("--no-slots");                                               // no slot endpoint; metrics are off by default
        a.add("--no-cache-prompt");                                        // the same request gives the same bytes, warm or cold
        a.add("--offline");                                                // never reaches the network for a model
        a.addAll(List.of("--log-colors", "off"));
        return a;
    }

    private LlmSettings.Provider wireConfig(Child c) {
        return new LlmSettings.Provider(config.name(), "openai", Residency.LOCAL, "http://127.0.0.1:" + c.port() + "/v1", "/chat/completions",
                config.model(), info.modelDigest(), c.keyFile().toString(), "Authorization", true, config.maxTokens(), 1, BigDecimal.ZERO, BigDecimal.ZERO,
                null);
    }

    private static boolean warm(OpenAiCompatibleProvider w) {
        try {
            JsonNode n = JSON.readTree(w.complete(WARM_UP).text());
            return n.isObject() && n.path("ok").isBoolean();
        } catch (ProviderException | IOException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------ life

    /** A failed call: when the child is gone or no longer healthy, it is ended and recorded, and a later call starts it again. */
    private void checkChild() {
        lock.lock();
        try {
            if (child != null && !child.healthy()) {
                died();
            }
        } finally {
            lock.unlock();
        }
    }

    /** Under the lock: the child stopped answering. Counts toward {@value #RESTARTS} restarts in 10 minutes, with a growing pause. */
    private void died() {
        long pid = child.pid();
        child.stop();
        child = null;
        wire = null;
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("event", "died");
        d.put("model", config.model());
        d.put("pid", pid);
        if (!pause()) {
            problem = exhaustedSentence();
            d.put("problem", problem);
            LOG.error(problem);
        } else {
            state = IDLE;
            LOG.warn("Bundled language model {}: llama-server (process {}) stopped answering; it is started again on the next call.", config.model(), pid);
        }
        audit("FAILED", d);
    }

    void stopIfIdle() {
        try {
            if (!lock.tryLock()) {
                return;
            }
            try {
                if (child != null && inFlight.get() == 0 && Duration.between(lastUse, clock.instant()).compareTo(settings.idle()) >= 0) {
                    stopChild("idle");
                    state = IDLE;
                }
            } finally {
                lock.unlock();
            }
        } catch (RuntimeException e) {
            LOG.warn("Bundled language model: the idle check failed ({}).", e.getClass().getSimpleName());
        }
    }

    /** Under the lock. */
    private void stopChild(String why) {
        if (child == null) {
            return;
        }
        long pid = child.pid();
        child.stop();
        child = null;
        wire = null;
        if (!closed || everStarted) {
            audit("ALLOWED", Map.of("event", "stop", "reason", why, "model", config.model(), "pid", pid));
        }
        LOG.info("Bundled language model {} stopped ({}).", config.model(), why);
    }

    private void audit(String outcome, Map<String, Object> detail) {
        try {
            audit.record(outcome, detail);
        } catch (RuntimeException e) {
            // the model's life must not depend on the audit table; the server's own audit failures are reported elsewhere
            LOG.warn("Bundled language model: an audit record of {} could not be written ({}).", detail.get("event"), e.getClass().getSimpleName());
        }
    }

    /** For tests: the child's process id, or -1. */
    long childPid() {
        lock.lock();
        try {
            return child == null ? -1 : child.pid();
        } finally {
            lock.unlock();
        }
    }

    /** For tests: the child's port, or -1. */
    int childPort() {
        lock.lock();
        try {
            return child == null ? -1 : child.port();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public String toString() {
        return "BundledProvider[" + config.name() + ", " + config.model() + ", " + state.toLowerCase(Locale.ROOT) + "]";
    }
}
