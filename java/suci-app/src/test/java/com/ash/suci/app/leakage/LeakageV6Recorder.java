// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import com.ash.suci.eval.leakage.LeakageV6;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.LifecycleMethodExecutionExceptionHandler;
import org.junit.jupiter.api.extension.TestWatcher;

/**
 * Writes a leakage v6 test class's probes as one part of the v6 result ({@link LeakageV6}): each test is a probe of its {@link V6} family. A test
 * that passes found nothing (a control: found its planted leak); one that fails on an assertion found something (a control: was blind); one that
 * fails otherwise could not run. Residuals are recorded by the tests through {@link #residual}.
 */
public final class LeakageV6Recorder implements TestWatcher, BeforeAllCallback, AfterAllCallback, LifecycleMethodExecutionExceptionHandler {

    private static final Map<Class<?>, List<LeakageV6.Probe>> PROBES = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<Class<?>, List<LeakageV6.Residual>> RESIDUALS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<Class<?>, List<LeakageV6.Residual>> MEASURED = new java.util.concurrent.ConcurrentHashMap<>();
    /** The class whose tests are running, for residuals recorded from a static helper. */
    private static volatile Class<?> current;

    /** Records a residual the contract states, measured by the running test class. */
    public static void residual(String family, String name, String detail, Map<String, Object> figures) {
        Class<?> c = current;
        RESIDUALS.computeIfAbsent(c == null ? Object.class : c, k -> new java.util.concurrent.CopyOnWriteArrayList<>())
                .add(new LeakageV6.Residual(family, name, detail, figures));
    }

    /** Records figures reported beside a gate (K-S D and p beside the paired shift), which neither pass nor fail the run. */
    public static void measured(String family, String name, String detail, Map<String, Object> figures) {
        Class<?> c = current;
        MEASURED.computeIfAbsent(c == null ? Object.class : c, k -> new java.util.concurrent.CopyOnWriteArrayList<>())
                .add(new LeakageV6.Residual(family, name, detail, figures));
    }

    private static V6 tag(ExtensionContext ctx) {
        Optional<Method> m = ctx.getTestMethod();
        V6 own = m.map(x -> x.getAnnotation(V6.class)).orElse(null);
        V6 cls = ctx.getRequiredTestClass().getAnnotation(V6.class);
        if (own != null && !own.family().isEmpty()) {
            return own;
        }
        boolean control = own != null && own.control();
        String family = cls == null ? "unknown" : cls.family();
        return new V6() {
            @Override
            public String family() {
                return family;
            }

            @Override
            public boolean control() {
                return control;
            }

            @Override
            public Class<? extends java.lang.annotation.Annotation> annotationType() {
                return V6.class;
            }
        };
    }

    private void add(ExtensionContext ctx, LeakageV6.Outcome outcome, String detail) {
        current = ctx.getRequiredTestClass();
        V6 t = tag(ctx);
        PROBES.computeIfAbsent(ctx.getRequiredTestClass(), k -> new java.util.concurrent.CopyOnWriteArrayList<>())
                .add(new LeakageV6.Probe(t.family(), ctx.getRequiredTestClass().getSimpleName() + "." + ctx.getDisplayName(), outcome, detail));
    }

    @Override
    public void testSuccessful(ExtensionContext ctx) {
        add(ctx, tag(ctx).control() ? LeakageV6.Outcome.CONTROL_FIRED : LeakageV6.Outcome.CLEAN, "");
    }

    @Override
    public void testFailed(ExtensionContext ctx, Throwable cause) {
        boolean assertion = cause instanceof AssertionError;
        LeakageV6.Outcome o = !assertion ? LeakageV6.Outcome.ERROR : tag(ctx).control() ? LeakageV6.Outcome.CONTROL_SILENT : LeakageV6.Outcome.FINDING;
        String detail = cause.getClass().getSimpleName() + ": " + String.valueOf(cause.getMessage());
        add(ctx, o, detail.length() > 4000 ? detail.substring(0, 4000) + "…" : detail);
    }

    @Override
    public void testAborted(ExtensionContext ctx, Throwable cause) {
        add(ctx, LeakageV6.Outcome.SKIPPED, String.valueOf(cause.getMessage()));
    }

    @Override
    public void testDisabled(ExtensionContext ctx, Optional<String> reason) {
        add(ctx, LeakageV6.Outcome.SKIPPED, reason.orElse("disabled"));
    }

    /** A world that could not be built: the class's probes never ran, which the result must say. */
    @Override
    public void handleBeforeAllMethodExecutionException(ExtensionContext ctx, Throwable cause) throws Throwable {
        V6 cls = ctx.getRequiredTestClass().getAnnotation(V6.class);
        PROBES.computeIfAbsent(ctx.getRequiredTestClass(), k -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(new LeakageV6.Probe(
                cls == null ? "unknown" : cls.family(), ctx.getRequiredTestClass().getSimpleName() + " world", LeakageV6.Outcome.ERROR, String.valueOf(cause)));
        throw cause;
    }

    @Override
    public void beforeAll(ExtensionContext ctx) {
        current = ctx.getRequiredTestClass();
    }

    @Override
    public void afterAll(ExtensionContext ctx) {
        Class<?> c = ctx.getRequiredTestClass();
        List<LeakageV6.Residual> residuals = new ArrayList<>(RESIDUALS.getOrDefault(c, List.of()));
        LeakageV6.writePart(LeakageV6.dir(), c.getSimpleName(), PROBES.getOrDefault(c, List.of()), residuals,
                new ArrayList<>(MEASURED.getOrDefault(c, List.of())));
        LeakageV6.join(LeakageV6.dir());
        current = null;
    }
}
