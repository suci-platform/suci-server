// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import com.ash.suci.eval.leakage.LeakageV10;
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
 * Writes a leakage v10 test class's probes as one part of the v10 result ({@link LeakageV10}): each test is a probe of its {@link V10} family. A
 * test that passes found nothing (a control: found its planted leak); one that fails on an assertion found something (a control: was blind);
 * a timing probe aborted with {@link V10Shared} refused to judge on a loaded machine (SHARED, one-sided or not); anything else that fails or
 * aborts could not run (ERROR or SKIPPED). The v10 classes run one at a time: figures recorded while no class is running are refused.
 */
public final class LeakageV10Recorder implements TestWatcher, BeforeAllCallback, AfterAllCallback, LifecycleMethodExecutionExceptionHandler {

    private static final Map<Class<?>, List<LeakageV10.Probe>> PROBES = new ConcurrentHashMap<>();
    private static final Map<Class<?>, List<LeakageV10.Residual>> RESIDUALS = new ConcurrentHashMap<>();
    private static final Map<Class<?>, List<LeakageV10.Residual>> MEASURED = new ConcurrentHashMap<>();
    /** The class whose tests are running, for figures recorded from a static helper. */
    private static volatile Class<?> current;

    private static Class<?> running() {
        Class<?> c = current;
        if (c == null) {
            throw new IllegalStateException("Leakage v10 figures were recorded while no v10 test class was running.");
        }
        return c;
    }

    /** Whether a v10 test class is running (the gate's own unit tests run outside one and record nothing). */
    public static boolean active() {
        return current != null;
    }

    /** Records a residual the contract states, measured by the running test class. */
    public static void residual(String family, String name, String detail, Map<String, Object> figures) {
        RESIDUALS.computeIfAbsent(running(), k -> new CopyOnWriteArrayList<>()).add(new LeakageV10.Residual(family, name, detail, figures));
    }

    /** Records figures reported beside a gate, which neither pass nor fail the run. */
    public static void measured(String family, String name, String detail, Map<String, Object> figures) {
        MEASURED.computeIfAbsent(running(), k -> new CopyOnWriteArrayList<>()).add(new LeakageV10.Residual(family, name, detail, figures));
    }

    private record Tag(String family, boolean control, boolean timing, String key, boolean twiceGate) {
    }

    private static Tag tag(ExtensionContext ctx) {
        Optional<Method> m = ctx.getTestMethod();
        V10 own = m.map(x -> x.getAnnotation(V10.class)).orElse(null);
        V10 cls = ctx.getRequiredTestClass().getAnnotation(V10.class);
        String family = own != null && !own.family().isEmpty() ? own.family() : cls == null ? "unknown" : cls.family();
        boolean timing = (own != null && own.timing()) || (own == null || own.family().isEmpty()) && cls != null && cls.timing();
        String key = own != null && !own.key().isEmpty() ? own.key() : m.map(Method::getName).orElse(ctx.getDisplayName());
        return new Tag(family, own != null && own.control(), timing, key, own != null && own.twiceGate());
    }

    private void add(ExtensionContext ctx, LeakageV10.Outcome outcome, String detail, boolean oneSided) {
        current = ctx.getRequiredTestClass();
        Tag t = tag(ctx);
        String d = detail == null ? "" : detail.length() > 4000 ? detail.substring(0, 4000) + "…" : detail;
        PROBES.computeIfAbsent(ctx.getRequiredTestClass(), k -> new CopyOnWriteArrayList<>()).add(new LeakageV10.Probe(t.family(),
                t.timing() ? LeakageV10.Kind.TIMING : LeakageV10.Kind.LEAKAGE, ctx.getRequiredTestClass().getSimpleName() + "." + ctx.getDisplayName(),
                t.key(), outcome, d, oneSided, t.twiceGate()));
    }

    @Override
    public void testSuccessful(ExtensionContext ctx) {
        add(ctx, tag(ctx).control() ? LeakageV10.Outcome.CONTROL_FIRED : LeakageV10.Outcome.CLEAN, "", false);
    }

    @Override
    public void testFailed(ExtensionContext ctx, Throwable cause) {
        boolean assertion = cause instanceof AssertionError;
        LeakageV10.Outcome o = !assertion ? LeakageV10.Outcome.ERROR : tag(ctx).control() ? LeakageV10.Outcome.CONTROL_SILENT : LeakageV10.Outcome.FINDING;
        add(ctx, o, cause.getClass().getSimpleName() + ": " + cause.getMessage(), false);
    }

    @Override
    public void testAborted(ExtensionContext ctx, Throwable cause) {
        if (cause instanceof V10Shared s) {
            // only a timing probe may refuse to judge (S13 review item 6): any other probe that aborts so could not run
            if (tag(ctx).timing()) {
                add(ctx, LeakageV10.Outcome.SHARED, s.getMessage(), s.oneSided());
            } else {
                add(ctx, LeakageV10.Outcome.ERROR, "A probe that is not a timing probe refused to judge: " + s.getMessage(), false);
            }
            return;
        }
        add(ctx, LeakageV10.Outcome.SKIPPED, String.valueOf(cause.getMessage()), false);
    }

    @Override
    public void testDisabled(ExtensionContext ctx, Optional<String> reason) {
        add(ctx, LeakageV10.Outcome.SKIPPED, reason.orElse("disabled"), false);
    }

    /** A world that could not be built: the class's probes never ran, which the result must say. */
    @Override
    public void handleBeforeAllMethodExecutionException(ExtensionContext ctx, Throwable cause) throws Throwable {
        V10 cls = ctx.getRequiredTestClass().getAnnotation(V10.class);
        // no test database (SearchDb.create, LlmTestDb.create assume it): skipped, not an error (review L9)
        LeakageV10.Outcome o = cause instanceof org.opentest4j.TestAbortedException ? LeakageV10.Outcome.SKIPPED : LeakageV10.Outcome.ERROR;
        PROBES.computeIfAbsent(ctx.getRequiredTestClass(), k -> new CopyOnWriteArrayList<>()).add(new LeakageV10.Probe(cls == null ? "unknown" : cls.family(),
                LeakageV10.Kind.LEAKAGE, ctx.getRequiredTestClass().getSimpleName() + " world", o, String.valueOf(cause)));
        throw cause;
    }

    @Override
    public void beforeAll(ExtensionContext ctx) {
        current = ctx.getRequiredTestClass();
    }

    @Override
    public void afterAll(ExtensionContext ctx) {
        Class<?> c = ctx.getRequiredTestClass();
        LeakageV10.writePart(LeakageV10.dir(), c.getSimpleName(), PROBES.getOrDefault(c, List.of()), new ArrayList<>(RESIDUALS.getOrDefault(c, List.of())),
                new ArrayList<>(MEASURED.getOrDefault(c, List.of())));
        LeakageV10.join(LeakageV10.dir());
        current = null;
    }
}
