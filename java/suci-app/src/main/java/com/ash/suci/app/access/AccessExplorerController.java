// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.access;

import com.ash.suci.app.access.AccessExplorer.Explained;
import com.ash.suci.app.access.AccessExplorer.Who;
import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.Derivation;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgEditions;
import com.ash.suci.persistence.PgStacks;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The Access Explorer (Sprint 11), now or at {@code validAt} as known at {@code knownAt}:
 * <ul>
 * <li>{@code GET /api/v1/access/why?principal=&node=|edition=&permission=}: whether they may, and each line that says so.</li>
 * <li>{@code GET /api/v1/access/who?node=&permission=[&group=]}: who may; {@code group} opens a group into its members.</li>
 * <li>{@code GET /api/v1/access/what[?principal=]&permission=[&under=]}: the subtrees they may reach, and those denied.</li>
 * </ul>
 * Needs {@code access.explain} over the node; anyone may ask {@code what} about themselves. A node the caller cannot see answers as one that
 * does not exist, and is left out of every list without a word. Each call is one privileged line of the audit log.
 */
@RestController
public class AccessExplorerController {

    static final String EXPLAIN = "access.explain";
    static final int PAGE = 100, MOST = 1000;
    /** Lines given per principal and node: enough to explain; {@code moreChains} says there are others. */
    static final int CHAINS = 50;

    private final AccessExplorer explorer;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAudit audit;
    private final PgStacks stacks;
    private final PgEditions editions;

    public AccessExplorerController(AccessExplorer explorer, Authority authority, Entitlements entitlements, PgAudit audit, PgStacks stacks,
            PgEditions editions) {
        this.explorer = explorer;
        this.authority = authority;
        this.entitlements = entitlements;
        this.audit = audit;
        this.stacks = stacks;
        this.editions = editions;
    }

    // every parameter is optional to Spring, so that a call without one is refused here, where it is audited

    @GetMapping("/api/v1/access/why")
    public Map<String, Object> why(@RequestParam(name = "principal", required = false) String principal,
            @RequestParam(name = "node", required = false) String node, @RequestParam(name = "edition", required = false) String edition,
            @RequestParam(name = "permission", required = false) String permissionText, @RequestParam(name = "validAt", required = false) String validAt,
            @RequestParam(name = "knownAt", required = false) String knownAt, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String asker = entitlements.requireUser(p);
        return audited(asker, "access.why", new String[] {"principal", principal, "node", node, "edition", edition, "permission", permissionText,
                "validAt", validAt, "knownAt", knownAt}, () -> {
            Permission permission = permission(permissionText);
            AsOf asOf = asOf(validAt, knownAt);
            required("principal", principal);
            if (blank(node) == blank(edition)) {
                throw bad("The request names either a node or an edition.");
            }
            PgEditions.Card card = blank(edition) ? null : edition(asker, edition);
            CallNumber at = card == null ? node(asker, "node", node) : card.volume();
            Explained e = explorer.explain(principal(principal, asOf), permission, asOf);
            Map<String, Object> out = head(permission, asOf);
            out.put("principal", e.who().id());
            out.put("principalActive", e.who().active());
            out.put("node", at.toString());
            out.put("decision", e.scope().covers(at) ? "ALLOWED" : "DENIED");
            Set<CallNumber> seen = seen(asker, List.of(e), List.of(at));
            why(out, e.own(), at, seen);
            if (e.behind().agent()) {
                List<Map<String, Object>> people = new ArrayList<>();
                e.people().forEach((person, theirs) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("principal", person);
                    m.put("decision", theirs.scope().covers(at) ? "ALLOWED" : "DENIED");
                    why(m, theirs, at, seen);
                    people.add(m);
                });
                out.put("agent", agent(e, people));
            }
            if (card != null) {
                out.put("edition", Map.of("card", card.cardId().toString(), "state", explorer.editionState(card, asOf)));
            }
            return out;
        });
    }

    @GetMapping("/api/v1/access/who")
    public Map<String, Object> who(@RequestParam(name = "node", required = false) String node,
            @RequestParam(name = "permission", required = false) String permissionText, @RequestParam(name = "group", required = false) String group,
            @RequestParam(name = "after", required = false) String after, @RequestParam(name = "limit", required = false) String limitText,
            @RequestParam(name = "validAt", required = false) String validAt, @RequestParam(name = "knownAt", required = false) String knownAt,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String asker = entitlements.requireUser(p);
        return audited(asker, "access.who", new String[] {"node", node, "permission", permissionText, "group", group, "after", after,
                "validAt", validAt, "knownAt", knownAt}, () -> {
            Permission permission = permission(permissionText);
            AsOf asOf = asOf(validAt, knownAt);
            int limit = limit(limitText);
            CallNumber at = node(asker, "node", node);
            AccessExplorer.Page page = explorer.holders(at, permission, asOf, blank(group) ? null : group, blank(after) ? null : after, limit, MOST);
            Set<CallNumber> seen = seen(asker, page.holders(), List.of(at));
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Explained e : page.holders()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("principal", e.who().id());
                m.put("name", e.who().name());
                m.put("kind", e.who().kind());
                m.put("active", e.who().active());
                m.put("expandable", e.who().group());
                chains(m, Explained.at(e.own(), at, Effect.ALLOW), seen);
                if (e.behind().agent()) {
                    m.put("agent", agent(e, null));
                }
                rows.add(m);
            }
            Map<String, Object> out = head(permission, asOf);
            out.put("node", at.toString());
            if (!blank(group)) {
                out.put("group", group);
            }
            out.put("holders", rows);
            out.put("next", page.next());
            return out;
        });
    }

    @GetMapping("/api/v1/access/what")
    public Map<String, Object> what(@RequestParam(name = "principal", required = false) String principal,
            @RequestParam(name = "permission", required = false) String permissionText, @RequestParam(name = "under", required = false) String underText,
            @RequestParam(name = "after", required = false) String after, @RequestParam(name = "limit", required = false) String limitText,
            @RequestParam(name = "validAt", required = false) String validAt, @RequestParam(name = "knownAt", required = false) String knownAt,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String asker = entitlements.requireUser(p);
        return audited(asker, "access.what", new String[] {"principal", principal, "permission", permissionText, "under", underText, "after", after,
                "validAt", validAt, "knownAt", knownAt}, () -> {
            Permission permission = permission(permissionText);
            AsOf asOf = asOf(validAt, knownAt);
            int limit = limit(limitText);
            CallNumber from = blank(after) ? null : callNumber("after", after);
            boolean self = blank(principal) || principal.equals(asker);
            CallNumber under = blank(underText) ? null : self ? seenNode(asker, callNumber("under", underText)) : node(asker, "under", underText);
            if (!self && under == null && !authority.holds(asker, EXPLAIN, null)) {
                throw new SuciException(ErrorCode.FORBIDDEN, "Asking about someone else without a node (under) needs " + EXPLAIN + " over the installation.");
            }
            Explained e = explorer.explain(principal(self ? asker : principal, asOf), permission, asOf);
            SubtreeScope scope = under == null ? e.scope() : e.scope().under(under);
            List<CallNumber> denied = new ArrayList<>(scope.denied());
            if (under != null && scope.allowed().isEmpty() && !Explained.at(e.own(), under, Effect.DENY).isEmpty()) {
                denied.add(under);                       // denied from above: the scope is empty, and this says why
            }
            // what the asker cannot see is dropped before the page is cut, so neither a short page nor "next" tells of it
            Set<CallNumber> listed = new LinkedHashSet<>(scope.allowed());
            listed.addAll(denied);
            Set<CallNumber> seen = seen(asker, List.of(e), listed);
            List<CallNumber> nodes = listed.stream().filter(seen::contains).filter(n -> from == null || n.ltree().compareTo(from.ltree()) > 0)
                    .sorted((a, b) -> a.ltree().compareTo(b.ltree())).toList();
            List<CallNumber> page = nodes.subList(0, Math.min(limit, nodes.size()));
            Map<String, Object> out = head(permission, asOf);
            out.put("principal", e.who().id());
            out.put("principalActive", e.who().active());
            if (under != null) {
                out.put("under", under.toString());
            }
            out.put("allowed", subtrees(page.stream().filter(scope.allowed()::contains).toList(), Effect.ALLOW, e, seen, self));
            out.put("denied", subtrees(page.stream().filter(denied::contains).toList(), Effect.DENY, e, seen, self));
            if (e.behind().agent()) {
                out.put("agent", agent(e, null));
            }
            out.put("next", page.size() < nodes.size() ? page.getLast().toString() : null);
            return out;
        });
    }

    // ----------------------------------------------------------------------------------------------------------------------- the answer

    private static Map<String, Object> head(Permission permission, AsOf asOf) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("permission", permission.name());
        out.put("validAt", asOf.validAt().toString());
        out.put("knownAt", asOf.knownAt().toString());
        return out;
    }

    /** The lines that bear on the node, DENYs first (one is enough to refuse), and the first DENY as {@code deniedBy}. */
    private static void why(Map<String, Object> out, Derivation d, CallNumber node, Set<CallNumber> seen) {
        List<Derivation.Line> lines = new ArrayList<>(Explained.at(d, node, Effect.DENY));
        lines.addAll(Explained.at(d, node, Effect.ALLOW));
        chains(out, lines, seen);
        out.put("deniedBy", lines.stream().filter(l -> l.effect() == Effect.DENY && seen.contains(l.at())).findFirst()
                .map(AccessExplorerController::chain).orElse(null));
    }

    private static void chains(Map<String, Object> out, List<Derivation.Line> lines, Set<CallNumber> seen) {
        List<Derivation.Line> shown = lines.stream().filter(l -> seen.contains(l.at())).toList();
        out.put("chains", shown.stream().limit(CHAINS).map(AccessExplorerController::chain).toList());
        if (shown.size() > CHAINS) {
            out.put("moreChains", true);
        }
    }

    private static Map<String, Object> chain(Derivation.Line l) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("via", l.via().name());
        m.put("groupPath", l.groupPath());
        m.put(l.via() == Derivation.Via.ROLE ? "assignmentId" : "aclEventId", l.id().toString());
        if (l.via() == Derivation.Via.ROLE) {
            m.put("role", l.role());
            m.put("installation", l.installation());
        }
        m.put("atNode", l.at().toString());
        m.put("effect", l.effect().name());
        m.put("permission", l.permission());
        m.put("purpose", l.purpose());
        m.put("validFrom", text(l.validFrom()));
        m.put("validTo", text(l.validTo()));
        m.put("txFrom", text(l.txFrom()));
        m.put("txTo", text(l.txTo()));
        m.put("grantedBy", l.grantedBy());
        m.put("changeId", l.changeId() == null ? null : l.changeId().toString());
        return m;
    }

    private static List<Map<String, Object>> subtrees(List<CallNumber> nodes, Effect effect, Explained e, Set<CallNumber> seen, boolean self) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (CallNumber n : nodes) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("node", n.toString());
            chains(m, Explained.at(e.own(), n, effect), seen);
            // an agent asking about itself learns what it may do, not the groups and grants of the people behind it
            if (!self && !e.people().isEmpty()) {
                List<Map<String, Object>> people = new ArrayList<>();
                e.people().forEach((person, theirs) -> {
                    Map<String, Object> x = new LinkedHashMap<>();
                    x.put("principal", person);
                    chains(x, Explained.at(theirs, n, effect), seen);
                    people.add(x);
                });
                m.put("people", people);
            }
            out.add(m);
        }
        return out;
    }

    /** An agent's side of the answer: who is behind it, whether all are active, and (for why) what each of them may do. */
    private static Map<String, Object> agent(Explained e, List<Map<String, Object>> intersection) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sponsor", e.behind().people().size() == 1 ? e.behind().people().getFirst() : null);
        m.put("people", e.behind().people());
        m.put("allActive", e.behind().allActive());
        if (intersection != null) {
            m.put("intersection", intersection);
        }
        return m;
    }

    /** Of the nodes listed and those of every line above them, the ones the asker may see: only these are ever named. */
    private Set<CallNumber> seen(String asker, List<Explained> answers, Collection<CallNumber> listed) {
        Set<CallNumber> named = new LinkedHashSet<>(listed);
        for (Explained e : answers) {
            Stream.concat(Stream.of(e.own()), e.people().values().stream()).flatMap(d -> d.lines().stream()).map(Derivation.Line::at)
                    .filter(at -> !named.contains(at) && listed.stream().anyMatch(at::contains)).forEach(named::add);
        }
        return authority.reachable(asker, List.copyOf(named));
    }

    // ------------------------------------------------------------------------------------------------------------------------ the guard

    /** The node, if the asker sees it and holds access.explain over it. */
    private CallNumber node(String asker, String name, String text) {
        CallNumber at = seenNode(asker, callNumber(name, text));
        if (!authority.holds(asker, EXPLAIN, at)) {
            throw new SuciException(ErrorCode.FORBIDDEN, "Explaining access needs " + EXPLAIN + " over " + at + ".");
        }
        return at;
    }

    private CallNumber seenNode(String asker, CallNumber at) {
        // both are asked every time: a hidden node takes the same work as one that does not exist
        boolean seen = authority.reachable(asker, List.of(at)).contains(at);
        if (!stacks.exists(at) || !seen) {
            throw new SuciException(ErrorCode.NOT_FOUND, "There is no node " + at + ".");
        }
        return at;
    }

    /** An Edition of a document the asker may explain. Otherwise 404, never 403: seeing the document does not say which Editions it has. */
    private PgEditions.Card edition(String asker, String text) {
        Optional<PgEditions.Card> card;
        try {
            card = editions.card(UUID.fromString(text.strip()));
        } catch (IllegalArgumentException e) {
            card = Optional.empty();
        }
        return card.filter(x -> authority.reachable(asker, List.of(x.volume())).contains(x.volume()) && authority.holds(asker, EXPLAIN, x.volume()))
                .orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, "There is no such Edition."));
    }

    /** Asked only after the guard, so nobody learns who is a principal from an answer they may not have. */
    private Who principal(String id, AsOf asOf) {
        return explorer.principal(id, asOf).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, "There is no principal " + id + "."));
    }

    // --------------------------------------------------------------------------------------------------------------------------- audit

    /** Runs the call and writes its one line: ALLOWED, DENIED (403 and 404 alike) or FAILED. No answer leaves without it. */
    private Map<String, Object> audited(String asker, String action, String[] asked, Supplier<Map<String, Object>> call) {
        String target = target(asked);
        Map<String, Object> out;
        try {
            for (int i = 1; i < asked.length; i += 2) {
                if (asked[i] != null && asked[i].chars().anyMatch(Character::isISOControl)) {
                    throw bad("The parameter " + asked[i - 1] + " holds a control character.");
                }
            }
            out = call.get();
        } catch (RuntimeException e) {
            boolean refused = e instanceof SuciException s && (s.errorCode() == ErrorCode.NOT_FOUND || s.errorCode() == ErrorCode.FORBIDDEN);
            audit.record(asker, action, target, refused ? "DENIED" : "FAILED", true);
            throw e;
        }
        audit.record(asker, action, target, "ALLOWED", true);
        return out;
    }

    /** What was asked, as the asker wrote it, on one line of bounded length. */
    private static String target(String[] asked) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < asked.length; i += 2) {
            if (!blank(asked[i + 1])) {
                String v = asked[i + 1].replaceAll("\\p{Cntrl}", "?");
                s.append(s.isEmpty() ? "" : " ").append(asked[i]).append('=').append(v.length() > 400 ? v.substring(0, 400) + "..." : v);
            }
        }
        return s.toString();
    }

    // -------------------------------------------------------------------------------------------------------------------- parameters

    private static Permission permission(String text) {
        required("permission", text);
        try {
            return Permission.valueOf(text.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw bad("The permission is READ, WRITE, CURATE or ADMIN.");
        }
    }

    private static AsOf asOf(String validAt, String knownAt) {
        Instant now = Instant.now();
        AsOf out = new AsOf(instant("validAt", validAt, now), instant("knownAt", knownAt, now));
        if (out.knownAt().isAfter(now)) {
            throw bad("knownAt may not be later than now.");
        }
        return out;
    }

    private static Instant instant(String name, String text, Instant otherwise) {
        if (blank(text)) {
            return otherwise;
        }
        try {
            Instant t = Instant.parse(text.strip());
            if (t.isAfter(Instant.parse("1900-01-01T00:00:00Z")) && t.isBefore(Instant.parse("9999-01-01T00:00:00Z"))) {
                return t;
            }
        } catch (DateTimeParseException e) {
            // refused below, with the same sentence
        }
        throw bad("The time " + name + " is an ISO-8601 instant, such as 2027-01-01T00:00:00Z.");
    }

    private static int limit(String text) {
        if (blank(text)) {
            return PAGE;
        }
        try {
            int n = Integer.parseInt(text.strip());
            if (n >= 1 && n <= MOST) {
                return n;
            }
        } catch (NumberFormatException e) {
            // refused below, with the same sentence
        }
        throw bad("The limit is a number from 1 to " + MOST + ".");
    }

    private static CallNumber callNumber(String name, String text) {
        required(name, text);
        try {
            return CallNumber.parse(text.strip());
        } catch (RuntimeException e) {
            throw bad("The parameter " + name + " is a Call Number, such as ou=Risk,o=Bank.");
        }
    }

    private static void required(String name, String text) {
        if (blank(text)) {
            throw bad("The request gives " + name + ".");
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String text(Instant t) {
        return t == null ? null : t.toString();
    }

    private static SuciException bad(String message) {
        return new SuciException(ErrorCode.BAD_REQUEST, message);
    }
}
