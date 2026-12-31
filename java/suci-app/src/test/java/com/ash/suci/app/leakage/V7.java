// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A leakage v7 probe (on a test method) or the family of every probe in a class (on the class). A method's own family wins. {@code control}
 * marks a planted-leak control: its passing means the leak was found. {@code timing} marks a probe of kind TIMING.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
@Inherited
public @interface V7 {
    String family() default "";

    boolean control() default false;

    boolean timing() default false;

    /** The planted shift of twice the gate (S13 review item 3): the control a SHARED run needs found in the same run. */
    boolean twiceGate() default false;
}
