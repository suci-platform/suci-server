// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * How a blank node's label is stored: behind the first 64 bits of its graph's hash, so {@code _:b0} in two graphs are two terms. The
 * transactional writer and the bulk loader both store labels through here, so data written either way is the same data.
 */
public final class BlankNodes {

    private BlankNodes() {
    }

    /** The prefix every stored blank-node label of this graph carries. */
    public static String prefix(String graphIri) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(graphIri.getBytes(StandardCharsets.UTF_8));
            return "g" + HexFormat.of().formatHex(d, 0, 8) + "_";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from this Java runtime", e);
        }
    }

    /** The stored label, given the graph's {@link #prefix}; a label that already carries it (read back from this store) is kept. */
    public static String scoped(String prefix, String label) {
        return label.startsWith(prefix) ? label : prefix + label;
    }
}
