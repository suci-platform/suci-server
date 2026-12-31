// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import com.ash.suci.eval.leakage.LeakageV11;
import com.ash.suci.eval.leakage.LeakageV12;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.LifecycleMethodExecutionExceptionHandler;
import org.junit.jupiter.api.extension.TestWatcher;

/**
 * Writes a leakage v11 test class's probes as one part of the v11 result ({@link LeakageV11}): each test is a probe of its {@link V11} family. A
 * test that passes found nothing (a control: found its planted leak); one that fails on an assertion found something (a control: was blind);
 * a timing probe aborted with {@link V11Shared} refused to judge on a loaded machine (SHARED, one-sided or not); anything else that fails or
 * aborts could not run (ERROR or SKIPPED). The v11 classes run one at a time: figures recorded while no class is running are refused.
 */
public final class LeakageV11Recorder implements TestWatcher, BeforeAllCallback, AfterAllCallback, LifecycleMethodExecutionExceptionHandler {

    private static final Map<Class<?>, List<LeakageV11.Probe>> PROBES = new ConcurrentHashMap<>();
    private static final Map<Class<?>, List<LeakageV11.Residual>> RESIDUALS = new ConcurrentHashMap<>();
    private static final Map<Class<?>, List<LeakageV11.Residual>> MEASURED = new ConcurrentHashMap<>();
    /** The class whose tests are running, for figures recorded from a static helper. */
    private static volatile Class<?> current;

    private static Class<?> running() {
        Class<?> c = current;
        if (c == null) {
            throw new IllegalStateException("Leakage v11 figures were recorded while no v11 test class was running.");
        }
        return c;
    }

    /** Whether a v11 test class is running (the gate's own unit tests run outside one and record nothing). */
    public static boolean active() {
        return current != null;
    }

    /** Records a residual the contract states, measured by the running test class. */
    public static void residual(String family, String name, String detail, Map<String, Object> figures) {
        RESIDUALS.computeIfAbsent(running(), k -> new CopyOnWriteArrayList<>()).add(new LeakageV11.Residual(family, name, detail, figures));
    }

    /** Records figures reported beside a gate, which neither pass nor fail the run. */
    public static void measured(String family, String name, String detail, Map<String, Object> figures) {
        MEASURED.computeIfAbsent(running(), k -> new CopyOnWriteArrayList<>()).add(new LeakageV11.Residual(family, name, detail, figures));
    }

    private record Tag(String family, boolean control, boolean timing, String key, boolean twiceGate) {
    }

    private static Tag tag(ExtensionContext ctx) {
        Optional<Method> m = ctx.getTestMethod();
        V11 own = m.map(x -> x.getAnnotation(V11.class)).orElse(null);
        V11 cls = ctx.getRequiredTestClass().getAnnotation(V11.class);
        String family = own != null && !own.family().isEmpty() ? own.family() : cls == null ? "unknown" : cls.family();
        boolean timing = (own != null && own.timing()) || (own == null || own.family().isEmpty()) && cls != null && cls.timing();
        String key = own != null && !own.key().isEmpty() ? own.key() : m.map(Method::getName).orElse(ctx.getDisplayName());
        return new Tag(family, own != null && own.control(), timing, key, own != null && own.twiceGate());
    }

    private void add(ExtensionContext ctx, LeakageV11.Outcome outcome, String detail, boolean oneSided) {
        current = ctx.getRequiredTestClass();
        Tag t = tag(ctx);
        String d = detail == null ? "" : detail.length() > 4000 ? detail.substring(0, 4000) + "…" : detail;
        PROBES.computeIfAbsent(ctx.getRequiredTestClass(), k -> new CopyOnWriteArrayList<>()).add(new LeakageV11.Probe(t.family(),
                t.timing() ? LeakageV11.Kind.TIMING : LeakageV11.Kind.LEAKAGE, ctx.getRequiredTestClass().getSimpleName() + "." + ctx.getDisplayName(),
                t.key(), outcome, d, oneSided, t.twiceGate()));
    }

    @Override
    public void testSuccessful(ExtensionContext ctx) {
        add(ctx, tag(ctx).control() ? LeakageV11.Outcome.CONTROL_FIRED : LeakageV11.Outcome.CLEAN, "", false);
    }

    @Override
    public void testFailed(ExtensionContext ctx, Throwable cause) {
        boolean assertion = cause instanceof AssertionError;
        LeakageV11.Outcome o = !assertion ? LeakageV11.Outcome.ERROR : tag(ctx).control() ? LeakageV11.Outcome.CONTROL_SILENT : LeakageV11.Outcome.FINDING;
        add(ctx, o, cause.getClass().getSimpleName() + ": " + cause.getMessage(), false);
    }

    @Override
    public void testAborted(ExtensionContext ctx, Throwable cause) {
        if (cause instanceof V11Shared s) {
            // only a timing probe may refuse to judge (S13 review item 6): any other probe that aborts so could not run
            if (tag(ctx).timing()) {
                add(ctx, LeakageV11.Outcome.SHARED, s.getMessage(), s.oneSided());
            } else {
                add(ctx, LeakageV11.Outcome.ERROR, "A probe that is not a timing probe refused to judge: " + s.getMessage(), false);
            }
            return;
        }
        add(ctx, LeakageV11.Outcome.SKIPPED, String.valueOf(cause.getMessage()), false);
    }

    @Override
    public void testDisabled(ExtensionContext ctx, Optional<String> reason) {
        add(ctx, LeakageV11.Outcome.SKIPPED, reason.orElse("disabled"), false);
    }

    /** A world that could not be built: the class's probes never ran, which the result must say. */
    @Override
    public void handleBeforeAllMethodExecutionException(ExtensionContext ctx, Throwable cause) throws Throwable {
        V11 cls = ctx.getRequiredTestClass().getAnnotation(V11.class);
        // no test database (SearchDb.create, LlmTestDb.create assume it): skipped, not an error (review L9)
        LeakageV11.Outcome o = cause instanceof org.opentest4j.TestAbortedException ? LeakageV11.Outcome.SKIPPED : LeakageV11.Outcome.ERROR;
        PROBES.computeIfAbsent(ctx.getRequiredTestClass(), k -> new CopyOnWriteArrayList<>()).add(new LeakageV11.Probe(cls == null ? "unknown" : cls.family(),
                LeakageV11.Kind.LEAKAGE, ctx.getRequiredTestClass().getSimpleName() + " world", o, String.valueOf(cause)));
        throw cause;
    }

    @Override
    public void beforeAll(ExtensionContext ctx) {
        current = ctx.getRequiredTestClass();
    }

    @Override
    public void afterAll(ExtensionContext ctx) {
        Class<?> c = ctx.getRequiredTestClass();
        LeakageV11.writePart(LeakageV11.dir(), c.getSimpleName(), PROBES.getOrDefault(c, List.of()), new ArrayList<>(RESIDUALS.getOrDefault(c, List.of())),
                new ArrayList<>(MEASURED.getOrDefault(c, List.of())));
        LeakageV11.join(LeakageV11.dir());
        if (LeakageV12.active()) {
            // a v12 run (leakage-v12.sh): v12 is v11 plus the pilot family, so the same part goes into v12's result, joined again
            LeakageV12.writePart(LeakageV12.dir(), c.getSimpleName(), PROBES.getOrDefault(c, List.of()), new ArrayList<>(RESIDUALS.getOrDefault(c, List.of())),
                    new ArrayList<>(MEASURED.getOrDefault(c, List.of())));
            LeakageV12.join(LeakageV12.dir());
        }
        current = null;
    }
}
