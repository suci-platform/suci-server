// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.extract;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Aho-Corasick: every dictionary term in one pass over the text, however many terms (linear in the text plus the matches). Matching is
 * case-insensitive and whole-word (a term inside a longer word is not a match); where terms overlap, the longest one starting first wins,
 * so "counterparty credit risk" is found rather than "credit risk" inside it. Immutable once built; safe to share between threads.
 */
public final class AhoCorasick {

    /** A term found: which dictionary entry, where. */
    public record Match(int entry, int start, int end) {
    }

    private static final class Node {
        final Map<Character, Node> next = new HashMap<>();
        Node fail;
        int entry = -1;              // the dictionary entry ending here
        int length;
        Node output;                 // the nearest node on the fail chain that ends an entry
    }

    private final Node root = new Node();

    public AhoCorasick(List<String> terms) {
        for (int i = 0; i < terms.size(); i++) {
            String t = norm(terms.get(i));
            if (t.isEmpty()) {
                continue;
            }
            Node n = root;
            for (char c : t.toCharArray()) {
                n = n.next.computeIfAbsent(c, k -> new Node());
            }
            if (n.entry < 0) {
                n.entry = i;
                n.length = t.length();
            }
        }
        ArrayDeque<Node> queue = new ArrayDeque<>();
        for (Node child : root.next.values()) {
            child.fail = root;
            queue.add(child);
        }
        while (!queue.isEmpty()) {
            Node n = queue.poll();
            for (Map.Entry<Character, Node> e : n.next.entrySet()) {
                Node child = e.getValue();
                Node f = n.fail;
                while (f != null && !f.next.containsKey(e.getKey())) {
                    f = f.fail;
                }
                child.fail = f == null ? root : f.next.get(e.getKey());
                child.output = child.fail.entry >= 0 ? child.fail : child.fail.output;
                queue.add(child);
            }
        }
    }

    /** Whole-word matches, longest first where they overlap, in text order. */
    public List<Match> find(String text) {
        List<Match> all = new ArrayList<>();
        Node n = root;
        for (int i = 0; i < text.length(); i++) {
            char c = Character.toLowerCase(text.charAt(i));
            while (n != root && !n.next.containsKey(c)) {
                n = n.fail;
            }
            n = n.next.getOrDefault(c, root);
            for (Node o = n.entry >= 0 ? n : n.output; o != null; o = o.output) {
                int start = i - o.length + 1;
                if (boundary(text, start - 1) && boundary(text, i + 1)) {
                    all.add(new Match(o.entry, start, i + 1));
                }
            }
        }
        all.sort((a, b) -> a.start() != b.start() ? Integer.compare(a.start(), b.start()) : Integer.compare(b.end(), a.end()));
        List<Match> kept = new ArrayList<>();
        int reach = -1;
        for (Match m : all) {
            if (m.start() >= reach) {
                kept.add(m);
                reach = m.end();
            }
        }
        return kept;
    }

    private static boolean boundary(String text, int i) {
        return i < 0 || i >= text.length() || !Character.isLetterOrDigit(text.charAt(i));
    }

    private static String norm(String s) {
        return s == null ? "" : s.strip().toLowerCase();
    }
}
