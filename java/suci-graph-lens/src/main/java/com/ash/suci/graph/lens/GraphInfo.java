// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.lens;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.spi.GraphScope;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * What the scope needs of one graph, as {@code rdf_graphs} holds it: its place ({@code ltree_path} as labels; null when it is placed
 * nowhere, and then no subtree reads it), tier, Domain KG and card. The tests below are {@code ScopeSql}'s, in Java.
 *
 * @param cardNo the card's {@code card_no}, or -1 for a graph tied to no card
 * @param kgIri  the Domain KG's IRI, or null
 */
record GraphInfo(long graphId, String iri, GraphTier tier, int cardNo, String kgIri, String[] path) {

    /** Graphs in snapshot order: by place, label by label (a subtree is then one run), then by id; unplaced graphs last. */
    static final Comparator<GraphInfo> ORDER = (a, b) -> {
        int c = comparePaths(a.path, b.path);
        return c != 0 ? c : Long.compare(a.graphId, b.graphId);
    };

    static int comparePaths(String[] a, String[] b) {
        if (a == null || b == null) {
            return a == b ? 0 : a == null ? 1 : -1;
        }
        return Arrays.compare(a, b, GraphInfo::compareLabels);
    }

    private static int compareLabels(String a, String b) {
        return Arrays.compareUnsigned(a.getBytes(java.nio.charset.StandardCharsets.UTF_8), b.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    static String[] labels(String ltree) {
        return ltree == null ? null : ltree.split("\\.");
    }

    static String[] labels(CallNumber n) {
        return labels(n.ltree());
    }

    /** {@code path <@ under}: the graph is placed at {@code under} or below it. */
    boolean under(String[] node) {
        if (path == null || path.length < node.length) {
            return false;
        }
        for (int k = 0; k < node.length; k++) {
            if (!path[k].equals(node[k])) {
                return false;
            }
        }
        return true;
    }

    /** The subtrees of the rule: under an allowed node and under no denied one. */
    boolean placed(List<String[]> allowed, List<String[]> denied) {
        boolean in = false;
        for (String[] a : allowed) {
            if (under(a)) {
                in = true;
                break;
            }
        }
        if (!in) {
            return false;
        }
        for (String[] d : denied) {
            if (under(d)) {
                return false;
            }
        }
        return true;
    }

    /** The tier and Domain KG selectors ({@code ScopeSql.selectors}). */
    boolean selected(Set<GraphTier> tiers, Set<String> kgs) {
        if (!tiers.contains(tier)) {
            return false;
        }
        if (tier != GraphTier.DOMAIN) {
            return true;
        }
        if (kgs == null) {
            return kgIri != null;
        }
        if (kgIri != null) {
            return kgs.contains(kgIri);
        }
        for (String b : GraphScope.Rule.Subtrees.BUILT_IN) {
            if (kgs.contains(b) && iri.startsWith(b + "/")) {
                return true;
            }
        }
        return false;
    }

    /** Graphs tied to no card are always published; the others while their card is the Edition readers see now. */
    boolean publishedIn(org.roaringbitmap.buffer.ImmutableRoaringBitmap visible) {
        if (cardNo < 0) {
            return tier != GraphTier.EDITION;
        }
        return visible.contains(cardNo);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof GraphInfo g && g.graphId == graphId && g.iri.equals(iri) && g.tier == tier && g.cardNo == cardNo
                && java.util.Objects.equals(g.kgIri, kgIri) && Arrays.equals(g.path, path);
    }

    @Override
    public int hashCode() {
        return Long.hashCode(graphId);
    }
}
