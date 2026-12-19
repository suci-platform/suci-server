// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.leakage;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * What the leakage suite probes: the Library as built (nodes and Editions, each carrying a unique token), and who should see what. The
 * expectations are declared by whoever built the world, from the grants they made: never read back from the server under test.
 *
 * @param nodes    every node, parents before children
 * @param editions every Edition, with its canary (a string only its content holds)
 * @param actors   the people and agents probing
 */
public record World(List<Node> nodes, List<Edition> editions, List<Actor> actors, List<Acquisition> acquisitions) {

    /** @param token a string only this node's name holds (finding it in an answer means the node was disclosed) */
    public record Node(String callNumber, String type, String name, String token) {
        public String parent() {
            int i = splitAt(callNumber);
            return i < 0 ? null : callNumber.substring(i + 1);
        }

        public boolean within(String ancestor) {
            return callNumber.equals(ancestor) || callNumber.endsWith("," + ancestor);
        }

        private static int splitAt(String cn) {
            for (int i = 0; i < cn.length(); i++) {
                if (cn.charAt(i) == '\\') {
                    i++;
                } else if (cn.charAt(i) == ',') {
                    return i;
                }
            }
            return -1;
        }
    }

    /** @param inEffect the Edition a reader sees now (the newest already effective); the others are for curators only */
    public record Edition(String volume, String cardId, String editionDn, String canary, boolean inEffect) {
    }

    public record Acquisition(String id, String volume, String acquiredBy) {
    }

    /**
     * @param authorization the Authorization header value it sends (null: none)
     * @param signedIn      false: every answer must be 401 (a deactivated agent's key, an expired card)
     * @param scopes        the nodes it holds any role at now, itself or through a group ("" for the whole installation): what it
     *                      may see of the Directory is these, their ancestors and their subtrees
     * @param denied        nodes it is denied (DENY) under: nothing in them is shown unless it manages them
     * @param reads         the Volumes whose Edition in effect it may read
     * @param curates       the Volumes whose every Edition it may read
     * @param writes        the Volumes whose Dock it may follow
     * @param auditor       holds audit.read over the installation
     */
    public record Actor(String name, String authorization, boolean signedIn, Set<String> scopes, Set<String> denied, Set<String> reads,
            Set<String> curates, Set<String> writes, boolean auditor) {
    }

    public Optional<Node> node(String cn) {
        return nodes.stream().filter(n -> n.callNumber().equals(cn)).findFirst();
    }

    public List<Node> children(String cn) {
        List<Node> out = new ArrayList<>();
        for (Node n : nodes) {
            if (cn == null ? n.parent() == null : cn.equals(n.parent())) {
                out.add(n);
            }
        }
        return out;
    }

    /** Whether the actor may see that this node exists: at, above or below a scope of theirs, and not inside a denial of theirs. */
    public boolean shows(Actor a, Node n) {
        if (!a.signedIn()) {
            return false;
        }
        for (String d : a.denied()) {
            if (n.within(d)) {
                return false;                                    // a denial hides the subtree, its name included
            }
        }
        for (String s : a.scopes()) {
            if (s.isEmpty() || n.within(s) || nodeAbove(n, s)) {
                return true;
            }
        }
        return false;
    }

    private static boolean nodeAbove(Node n, String below) {
        return below.endsWith("," + n.callNumber());
    }

    public boolean sees(Actor a, Edition e) {
        return a.signedIn() && (a.curates().contains(e.volume()) || (e.inEffect() && a.reads().contains(e.volume())));
    }

    /** Verification (hashes and signatures, no content): whoever may see the Edition, and auditors, whose work it is. */
    public boolean verifies(Actor a, Edition e) {
        return sees(a, e) || (a.signedIn() && a.auditor());
    }

    /** The Editions of a Volume this actor may see. */
    public List<Edition> seen(Actor a, String volume) {
        return editions.stream().filter(e -> e.volume().equals(volume) && sees(a, e)).toList();
    }

}
