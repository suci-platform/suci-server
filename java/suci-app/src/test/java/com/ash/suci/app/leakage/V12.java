// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A leakage v12 probe of the {@code pilot} family (S18 §7) (on a test method) or the family of every probe in a class (on the class). A method's own family wins. {@code control}
 * marks a planted-leak control: its passing means the leak was found. {@code timing} marks a probe of kind TIMING. {@code key} names the probe
 * in LIMITS ({@code leakage-v12:<key>}, S16 ruling 6) and in {@code LeakageV12.CONTROLS}. {@code twiceGate} marks the planted shift of twice the gate.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
@Inherited
public @interface V12 {
    String family() default "";

    boolean control() default false;

    boolean timing() default false;

    String key() default "";

    boolean twiceGate() default false;
}
