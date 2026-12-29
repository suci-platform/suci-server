// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.exam;

import com.ash.suci.core.CallNumber;
import java.time.Duration;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * The Library Exam's settings (S12, section 3).
 *
 * <pre>
 * suci.exam.library: o=Library Exam          # the exam Library: the corpus is acquired here and nowhere else
 * suci.exam.principal: suci-exam             # the SERVICE principal the exam reads as: READ on the exam Library only
 * suci.exam.blind-principal: suci-exam-blind # a SERVICE principal with no READ in the exam Library: every question is also asked as it
 * suci.exam.workers: 4                       # the second worker count of the determinism runs (the first is 1)
 * suci.exam.poll-seconds: 5                  # how often a node looks for queued runs
 * suci.exam.prepare-minutes: 15              # how long acquiring the corpus into the exam Library may take
 * </pre>
 */
@Component
public class ExamSettings {

    private final CallNumber library;
    private final String principal, blind;
    private final int workers;
    private final Duration prepare;

    public ExamSettings(Environment env) {
        this.library = CallNumber.parse(env.getProperty("suci.exam.library", "o=Library Exam"));
        if (library.parent() != null) {
            throw new IllegalStateException("suci.exam.library is a Library: a Call Number with one part, such as o=Library Exam.");
        }
        this.principal = env.getProperty("suci.exam.principal", "suci-exam");
        this.blind = env.getProperty("suci.exam.blind-principal", "suci-exam-blind");
        this.workers = Math.max(2, env.getProperty("suci.exam.workers", Integer.class, 4));
        this.prepare = Duration.ofMinutes(Math.max(1, env.getProperty("suci.exam.prepare-minutes", Integer.class, 15)));
    }

    public CallNumber library() {
        return library;
    }

    public String principal() {
        return principal;
    }

    public String blind() {
        return blind;
    }

    public int workers() {
        return workers;
    }

    public Duration prepare() {
        return prepare;
    }
}
