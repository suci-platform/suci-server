// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import com.ash.suci.eval.leakage.LeakageV7;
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
 * Writes a leakage v7 test class's probes as one part of the v7 result ({@link LeakageV7}): each test is a probe of its {@link V7} family. A
 * test that passes found nothing (a control: found its planted leak); one that fails on an assertion found something (a control: was blind);
 * one aborted with {@link MachineShared} refused to judge on a loaded machine; one that fails otherwise could not run.
 */
public final class LeakageV7Recorder implements TestWatcher, BeforeAllCallback, AfterAllCallback, LifecycleMethodExecutionExceptionHandler {

    private static final Map<Class<?>, List<LeakageV7.Probe>> PROBES = new ConcurrentHashMap<>();
    private static final Map<Class<?>, List<LeakageV7.Residual>> RESIDUALS = new ConcurrentHashMap<>();
    private static final Map<Class<?>, List<LeakageV7.Residual>> MEASURED = new ConcurrentHashMap<>();
    /** The class whose tests are running, for figures recorded from a static helper. */
    private static volatile Class<?> current;

    /** Records a residual the contract states, measured by the running test class. */
    public static void residual(String family, String name, String detail, Map<String, Object> figures) {
        RESIDUALS.computeIfAbsent(running(), k -> new CopyOnWriteArrayList<>()).add(new LeakageV7.Residual(family, name, detail, figures));
    }

    /** Records figures reported beside a gate (K-S D and p beside the paired shift), which neither pass nor fail the run. */
    public static void measured(String family, String name, String detail, Map<String, Object> figures) {
        MEASURED.computeIfAbsent(running(), k -> new CopyOnWriteArrayList<>()).add(new LeakageV7.Residual(family, name, detail, figures));
    }

    /**
     * The v7 class whose tests are running (S13 review item 7). The v7 classes run one at a time (they share this one field); figures recorded
     * while none is running would never be written, so they are refused.
     */
    private static Class<?> running() {
        Class<?> c = current;
        if (c == null) {
            throw new IllegalStateException("Leakage v7 figures were recorded while no v7 test class was running.");
        }
        return c;
    }

    private record Tag(String family, boolean control, boolean timing, boolean twiceGate) {
    }

    private static Tag tag(ExtensionContext ctx) {
        Optional<Method> m = ctx.getTestMethod();
        V7 own = m.map(x -> x.getAnnotation(V7.class)).orElse(null);
        V7 cls = ctx.getRequiredTestClass().getAnnotation(V7.class);
        String family = own != null && !own.family().isEmpty() ? own.family() : cls == null ? "unknown" : cls.family();
        boolean timing = (own != null && own.timing()) || (own == null || own.family().isEmpty()) && cls != null && cls.timing();
        return new Tag(family, own != null && own.control(), timing, own != null && own.twiceGate());
    }

    private void add(ExtensionContext ctx, LeakageV7.Outcome outcome, String detail) {
        add(ctx, outcome, detail, false);
    }

    private void add(ExtensionContext ctx, LeakageV7.Outcome outcome, String detail, boolean oneSided) {
        current = ctx.getRequiredTestClass();
        Tag t = tag(ctx);
        PROBES.computeIfAbsent(ctx.getRequiredTestClass(), k -> new CopyOnWriteArrayList<>()).add(new LeakageV7.Probe(t.family(),
                t.timing() ? LeakageV7.Kind.TIMING : LeakageV7.Kind.LEAKAGE, ctx.getRequiredTestClass().getSimpleName() + "." + ctx.getDisplayName(),
                outcome, detail, oneSided, t.twiceGate()));
    }

    @Override
    public void testSuccessful(ExtensionContext ctx) {
        add(ctx, tag(ctx).control() ? LeakageV7.Outcome.CONTROL_FIRED : LeakageV7.Outcome.CLEAN, "");
    }

    @Override
    public void testFailed(ExtensionContext ctx, Throwable cause) {
        boolean assertion = cause instanceof AssertionError;
        LeakageV7.Outcome o = !assertion ? LeakageV7.Outcome.ERROR : tag(ctx).control() ? LeakageV7.Outcome.CONTROL_SILENT : LeakageV7.Outcome.FINDING;
        String detail = cause.getClass().getSimpleName() + ": " + cause.getMessage();
        add(ctx, o, detail.length() > 4000 ? detail.substring(0, 4000) + "…" : detail);
    }

    @Override
    public void testAborted(ExtensionContext ctx, Throwable cause) {
        if (cause instanceof MachineShared m) {
            // S13 review item 6: only a timing probe may refuse to judge; any other that aborts so could not run
            add(ctx, tag(ctx).timing() ? LeakageV7.Outcome.SHARED : LeakageV7.Outcome.ERROR, String.valueOf(cause.getMessage()), m.oneSided());
            return;
        }
        add(ctx, LeakageV7.Outcome.SKIPPED, String.valueOf(cause.getMessage()));
    }

    @Override
    public void testDisabled(ExtensionContext ctx, Optional<String> reason) {
        add(ctx, LeakageV7.Outcome.SKIPPED, reason.orElse("disabled"));
    }

    /** A world that could not be built: the class's probes never ran, which the result must say. */
    @Override
    public void handleBeforeAllMethodExecutionException(ExtensionContext ctx, Throwable cause) throws Throwable {
        V7 cls = ctx.getRequiredTestClass().getAnnotation(V7.class);
        PROBES.computeIfAbsent(ctx.getRequiredTestClass(), k -> new CopyOnWriteArrayList<>()).add(new LeakageV7.Probe(cls == null ? "unknown" : cls.family(),
                LeakageV7.Kind.LEAKAGE, ctx.getRequiredTestClass().getSimpleName() + " world", LeakageV7.Outcome.ERROR, String.valueOf(cause)));
        throw cause;
    }

    @Override
    public void beforeAll(ExtensionContext ctx) {
        current = ctx.getRequiredTestClass();
    }

    @Override
    public void afterAll(ExtensionContext ctx) {
        Class<?> c = ctx.getRequiredTestClass();
        LeakageV7.writePart(LeakageV7.dir(), c.getSimpleName(), PROBES.getOrDefault(c, List.of()), new ArrayList<>(RESIDUALS.getOrDefault(c, List.of())),
                new ArrayList<>(MEASURED.getOrDefault(c, List.of())));
        LeakageV7.join(LeakageV7.dir());
        current = null;
    }
}
