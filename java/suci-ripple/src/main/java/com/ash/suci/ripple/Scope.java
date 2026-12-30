// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.CardScope;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Where a reader holds one permission now: subtrees allowed minus subtrees denied, as a test on a Call Number and as an SQL condition on an
 * ltree column. The API builds it from the reader's Library Card now (for an agent, already met with every person behind it); the ripple
 * never widens it.
 */
public interface Scope {

    /** True when the node is under an allowed subtree and under no denied one. */
    boolean covers(CallNumber node);

    /** The same test as SQL on an ltree column (the caller's own column name, never a request's). */
    String sql(String ltreeColumn);

    /** Everything (the development stand-in only). */
    Scope ALL = new Scope() {
        @Override
        public boolean covers(CallNumber node) {
            return true;
        }

        @Override
        public String sql(String ltreeColumn) {
            return "TRUE";
        }
    };

    /** Nothing at all. */
    Scope NONE = of(List.of(), List.of());

    /** These subtrees, minus these. */
    static Scope of(List<CallNumber> allowed, List<CallNumber> denied) {
        return new Subtrees(allowed, denied);
    }

    /** A Library Card's reach. */
    static Scope of(CardScope card) {
        return of(card.allowed(), card.denied());
    }

    /** Allowed subtrees minus denied ones. Immutable. */
    record Subtrees(List<CallNumber> allowed, List<CallNumber> denied) implements Scope {

        private static final Pattern LTREE = Pattern.compile("[A-Za-z0-9_\\-]+(\\.[A-Za-z0-9_\\-]+)*");

        public Subtrees {
            allowed = List.copyOf(allowed);
            denied = List.copyOf(denied);
        }

        @Override
        public boolean covers(CallNumber node) {
            return allowed.stream().anyMatch(a -> a.contains(node)) && denied.stream().noneMatch(d -> d.contains(node));
        }

        @Override
        public String sql(String ltreeColumn) {
            if (allowed.isEmpty()) {
                return "FALSE";
            }
            StringBuilder sb = new StringBuilder("(").append(ltreeColumn).append(" <@ ").append(array(allowed));
            if (!denied.isEmpty()) {
                sb.append(" AND NOT ").append(ltreeColumn).append(" <@ ").append(array(denied));
            }
            return sb.append(')').toString();
        }

        private static String array(List<CallNumber> nodes) {
            List<String> lits = new ArrayList<>();
            for (CallNumber n : nodes) {
                String path = n.ltree();
                if (!LTREE.matcher(path).matches()) {
                    throw new IllegalArgumentException("A scope holds Call Numbers only.");
                }
                lits.add("'" + path + "'::ltree");
            }
            return "ARRAY[" + String.join(", ", lits) + "]::ltree[]";
        }
    }
}
