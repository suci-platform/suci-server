// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Marks a server test that touches the lake. The class also runs with an Iceberg lake ({@code *IcebergTest}, which extends it and adds
 * {@link OnlyMarked}): the same method, one copy of the test, so the two formats cannot drift apart.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface LakeParity {

    /** Enables only the marked methods; the rest of the class is the Delta run's. */
    class OnlyMarked implements ExecutionCondition {
        @Override
        public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
            return context.getTestMethod().isEmpty() || context.getTestMethod().get().isAnnotationPresent(LakeParity.class)
                    ? ConditionEvaluationResult.enabled("lake test") : ConditionEvaluationResult.disabled("not a lake test: the Delta run covers it");
        }
    }
}
