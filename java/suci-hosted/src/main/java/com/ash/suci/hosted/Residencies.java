// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.hosted;

import java.util.List;

/**
 * How far a text travels when it is sent to a model, nearest first: {@code local} (this installation's own model or model server),
 * {@code bank-cloud} (the bank's tenancy), {@code external}. The same classes as Tier 3's ({@code LlmGateway.Residency}) and the schema's
 * {@code max_residency}; residency is what configuration says, never something Sūci measures.
 */
public final class Residencies {

    public static final String LOCAL = "local";
    public static final String BANK_CLOUD = "bank-cloud";
    public static final String EXTERNAL = "external";
    /** Every class, nearest first. */
    public static final List<String> ALL = List.of(LOCAL, BANK_CLOUD, EXTERNAL);

    private Residencies() {
    }

    /** The class named, or IllegalArgumentException with one sentence. */
    public static String of(String wire) {
        if (wire == null || !ALL.contains(wire)) {
            throw new IllegalArgumentException("There is no residency class " + wire + ": it is local, bank-cloud or external.");
        }
        return wire;
    }

    /** 0 for local, 1 for bank-cloud, 2 for external. */
    public static int rank(String residency) {
        return ALL.indexOf(of(residency));
    }

    /** Whether a text of residency {@code residency} stays within {@code furthest}. */
    public static boolean within(String residency, String furthest) {
        return rank(residency) <= rank(furthest);
    }
}
