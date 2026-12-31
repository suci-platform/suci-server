// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.stacks;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.RolesController;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.editions.EditionService;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.DirectoryException;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.keys.EncryptionMode;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.persistence.PgLakeProtection;
import com.ash.suci.persistence.PgStacks;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The Stacks (F-API-01): browse the tree, create nodes, move and rename them. Documents go into a Volume through the Receiving Dock
 * ({@code POST /api/v1/acquisitions}). A person sees a node where they hold a role at, above or below it; nowhere else does it exist for
 * them. Creating and moving need directory.manage at the parent (both parents, for a move).
 */
@RestController
public class StacksController {

    private final PgStacks stacks;
    private final PgDirectory directory;
    private final PgEditionKeys keys;
    private final PgLakeProtection protections;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAudit audit;

    private final long maxUploadBytes;

    public StacksController(PgStacks stacks, PgDirectory directory, PgEditionKeys keys, EditionService editions, Authority authority,
            Entitlements entitlements, PgAudit audit, com.ash.suci.app.editions.EditionSettings settings) {
        this.maxUploadBytes = settings.maxBytes();
        this.stacks = stacks;
        this.directory = directory;
        this.keys = keys;
        this.protections = editions.protections();
        this.authority = authority;
        this.entitlements = entitlements;
        this.audit = audit;
    }

    /** A node and its children (none given: the Libraries). Paged by {@code after} (the last child's Call Number). */
    @GetMapping("/api/v1/stacks")
    public Map<String, Object> browse(@RequestParam(name = "under", required = false) String under, @RequestParam(name = "after", required = false) String after,
            @RequestParam(name = "limit", defaultValue = "200") int limit, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        int n = Math.max(1, Math.min(limit, 1000));
        CallNumber at = RolesController.scope(under);
        Map<String, Object> out = new LinkedHashMap<>();
        if (at != null) {
            PgStacks.Node node = stacks.node(at).filter(x -> visible(who, List.of(x)).contains(x.callNumber()))
                    .orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, "there is no node " + at));
            Map<String, Object> me = view(who, node);
            EncryptionMode enc = keys.modeAt(at);
            var lake = protections.at(at);
            me.put("protection", Map.of("encryption", enc.name(), "lake", lake.mode().name(), "retainDays", lake.retainDays() == null ? "" : lake.retainDays()));
            out.put("node", me);
        }
        Page page = visibleChildren((limit1, offset) -> stacks.children(at, after, limit1, offset), n, batch -> visible(who, batch));
        List<Map<String, Object>> list = new ArrayList<>();
        for (PgStacks.Node c : page.shown()) {
            list.add(view(who, c));
        }
        out.put("children", list);
        out.put("more", page.more());
        out.put("next", page.more() ? page.shown().getLast().callNumber().toString() : null);
        return out;
    }

    /** A page of visible children: up to {@code n}, and whether a further visible child exists. */
    record Page(List<PgStacks.Node> shown, boolean more) {
    }

    /** Reads {@code limit} children from the {@code offset}-th on, in the browse's one order. */
    @FunctionalInterface
    interface Batches {
        List<PgStacks.Node> read(int limit, int offset);
    }

    /**
     * Pages over the visible children only (leakage v11 ruling 6): batches of {@code n + 1} are read and filtered until {@code n} are shown
     * and one more visible child is seen, or the children run out. A hidden child is never counted, never ends a page and is never the
     * cursor, so a page says nothing of what a wall hides.
     */
    static Page visibleChildren(Batches batches, int n, java.util.function.Function<List<PgStacks.Node>, Set<CallNumber>> visible) {
        List<PgStacks.Node> shown = new ArrayList<>();
        int offset = 0;
        while (true) {
            List<PgStacks.Node> batch = batches.read(n + 1, offset);
            Set<CallNumber> seen = visible.apply(batch);
            for (PgStacks.Node c : batch) {
                if (seen.contains(c.callNumber())) {
                    if (shown.size() == n) {
                        return new Page(shown, true);
                    }
                    shown.add(c);
                }
            }
            if (batch.size() < n + 1) {
                return new Page(shown, false);
            }
            offset += batch.size();
        }
    }

    public record NewNode(String parent, String rdn, String type, String name) {
    }

    /** A new node: {@code rdn} is its own part of the Call Number ({@code ou=Credit}, {@code cn=Credit Policy}). */
    @PostMapping("/api/v1/stacks")
    public ResponseEntity<Map<String, Object>> create(@RequestBody NewNode req, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        NodeType type;
        try {
            type = NodeType.valueOf(req.type() == null ? "" : req.type().strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "type is LIBRARY, WING, STACK or VOLUME");
        }
        if (req.name() == null || req.name().isBlank() || req.name().length() > 200) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "give the node a name (up to 200 characters)");
        }
        CallNumber parent = RolesController.scope(req.parent());
        CallNumber cn;
        try {
            CallNumber own = CallNumber.parse(req.rdn() == null ? "" : req.rdn().strip());
            if (own.depth() != 1) {
                throw new SuciException(ErrorCode.BAD_REQUEST, "rdn is one part, such as ou=Credit: " + req.rdn());
            }
            cn = parent == null ? own : parent.child(own.rdns().getFirst().type(), own.rdns().getFirst().value());
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "rdn is one part, such as ou=Credit: " + req.rdn());
        }
        authority.require(who, "directory.manage", parent);
        if (stacks.nameUsedByEditions(cn)) {
            throw new SuciException(ErrorCode.CONFLICT, "Editions were once published as " + cn + "; that name is not given again");
        }
        try {
            directory.add(cn, type, req.name().strip());
        } catch (DirectoryException e) {
            audit.record(who, "directory.create", cn.toString(), "DENIED", false);
            throw new SuciException(e.getMessage().startsWith("already") ? ErrorCode.CONFLICT : ErrorCode.BAD_REQUEST, e.getMessage());
        }
        audit.record(who, "directory.create", type + " " + cn, "ALLOWED", privileged(who, cn));
        return ResponseEntity.status(HttpStatus.CREATED).body(view(who, stacks.node(cn).orElseThrow()));
    }

    public record Move(String node, String newParent, String rdn) {
    }

    /** Moves a node and its subtree under {@code newParent} (within the Library), optionally with a new {@code rdn}. */
    @PostMapping("/api/v1/stacks/move")
    public Map<String, Object> move(@RequestBody Move req, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber node = required(req.node(), "node");
        CallNumber parent = required(req.newParent(), "newParent");
        CallNumber.Rdn own = node.rdns().getFirst();
        if (req.rdn() != null && !req.rdn().isBlank()) {
            try {
                own = CallNumber.parse(req.rdn().strip()).rdns().getFirst();
            } catch (IllegalArgumentException e) {
                throw new SuciException(ErrorCode.BAD_REQUEST, "rdn is one part, such as ou=Credit: " + req.rdn());
            }
        }
        CallNumber to = parent.child(own.type(), own.value());
        if (node.parent() == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "a Library is not moved");
        }
        authority.require(who, "directory.manage", node.parent());
        authority.require(who, "directory.manage", parent);
        stacks.node(node).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, "there is no node " + node));
        if (stacks.leavesAWall(node, parent)) {
            // taking a node out of a wall loosens it, which needs a second person (wall.node.remove), never a move by one (S17 review L1w)
            audit.record(who, "directory.move", node + " -> " + to, "DENIED", false);
            throw new SuciException(ErrorCode.CONFLICT, "A move may not take a node out of an information wall; propose removing it from the wall first.");
        }
        if (stacks.editionsUnder(node)) {
            // what was published stays as protected as it was: a move never loosens encryption or write protection over Editions
            EncryptionMode before = keys.modeAt(node);
            EncryptionMode after = keys.ownMode(node).orElseGet(() -> keys.modeAt(parent));
            if (after.looserThan(before)) {
                refuse(who, node, to, "it would loosen encryption from " + before + " to " + after);
            }
            var lakeBefore = protections.at(node);
            var lakeAfter = combine(protections.at(parent), protections.own(node));
            if (lakeAfter.looserThan(lakeBefore)) {
                refuse(who, node, to, "it would loosen write protection from " + PgLakeProtection.describe(lakeBefore) + " to "
                        + PgLakeProtection.describe(lakeAfter));
            }
        }
        PgStacks.Moved moved;
        try {
            moved = stacks.move(node, to, who);
        } catch (PgStacks.Refused e) {
            audit.record(who, "directory.move", node + " -> " + to, "DENIED", false);
            throw new SuciException(e.getMessage().startsWith("there is no node") ? ErrorCode.NOT_FOUND
                    : e.getMessage().startsWith("there is a node") || e.getMessage().startsWith("Editions were") || e.getMessage().startsWith("the move would")
                            ? ErrorCode.CONFLICT : ErrorCode.BAD_REQUEST, e.getMessage());
        }
        audit.record(who, "directory.move", node + " -> " + to + " (" + moved.nodes() + " nodes, " + moved.roles() + " roles)", "ALLOWED", privileged(who, to));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("moveId", moved.moveId());
        out.put("from", node.toString());
        out.put("to", to.toString());
        out.put("nodesMoved", moved.nodes());
        out.put("rolesMoved", moved.roles());
        out.put("node", view(who, stacks.node(to).orElseThrow()));
        return out;
    }

    public record Rename(String node, String name) {
    }

    @PatchMapping("/api/v1/stacks")
    public Map<String, Object> rename(@RequestBody Rename req, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber node = required(req.node(), "node");
        if (req.name() == null || req.name().isBlank() || req.name().length() > 200) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "give the node a name (up to 200 characters)");
        }
        authority.require(who, "directory.manage", node);
        try {
            stacks.rename(node, req.name().strip());
        } catch (PgStacks.Refused e) {
            throw new SuciException(ErrorCode.NOT_FOUND, e.getMessage());
        }
        audit.record(who, "directory.rename", node + " \"" + req.name().strip() + "\"", "ALLOWED", privileged(who, node));
        return view(who, stacks.node(node).orElseThrow());
    }

    private void refuse(String who, CallNumber node, CallNumber to, String why) {
        audit.record(who, "directory.move", node + " -> " + to, "DENIED", false);
        throw new SuciException(ErrorCode.CONFLICT, "Editions under " + node + " cannot move to " + to + ": " + why);
    }

    private static PgLakeProtection.Policy combine(PgLakeProtection.Policy above, PgLakeProtection.Policy own) {
        if (own == null || own.mode() != PgLakeProtection.Mode.OBJECT_LOCK) {
            return above;
        }
        if (above.mode() != PgLakeProtection.Mode.OBJECT_LOCK) {
            return own;
        }
        return new PgLakeProtection.Policy(PgLakeProtection.Mode.OBJECT_LOCK, Math.max(above.retainDays(), own.retainDays()), above.requiredAt());
    }

    private boolean privileged(String who, CallNumber at) {
        return authority.rolesAt(who, at).contains("system-admin");
    }

    /** Of these nodes, those the person may see: a role at, above or below each (an agent: where the people behind it may too). */
    private Set<CallNumber> visible(String who, List<PgStacks.Node> nodes) {
        return authority.reachable(who, nodes.stream().map(PgStacks.Node::callNumber).toList());
    }

    private Map<String, Object> view(String who, PgStacks.Node n) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("nodeId", n.id() == null ? null : n.id().toString());               // for links by id, such as a Volume's owner (S16)
        m.put("callNumber", n.callNumber().toString());
        m.put("name", n.name());
        m.put("type", n.type().name());
        m.put("createdAt", n.createdAt());
        m.put("children", authority.reachableChildren(who, n.callNumber(), n.children()));          // never counts a hidden node
        m.put("mayHold", java.util.Arrays.stream(NodeType.values()).filter(t -> t.mayBeUnder(n.type())).map(Enum::name).toList());
        boolean read = authority.holds(who, "content.read", n.callNumber());
        boolean curate = authority.holds(who, "content.curate", n.callNumber());
        if (n.type() == NodeType.VOLUME && curate) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("count", n.editions());
            e.put("latestVersion", n.latestVersion());
            e.put("latestAt", n.latestAt());
            m.put("editions", e);
        } else if (n.type() == NodeType.VOLUME && read) {
            // a reader sees the Edition in effect and nothing of the others: not how many there are, nor that a newer one is scheduled
            var inEffect = stacks.readerEdition(n.id());
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("count", inEffect.isPresent() ? 1 : 0);
            e.put("latestVersion", inEffect.map(x -> x[0]).orElse(null));
            e.put("latestAt", inEffect.map(x -> x[1]).orElse(null));
            m.put("editions", e);
        }
        Map<String, Object> you = new LinkedHashMap<>();
        you.put("read", read);
        you.put("write", authority.holds(who, "content.write", n.callNumber()));
        you.put("curate", curate);
        if (n.type() == NodeType.VOLUME && (boolean) you.get("write")) {
            m.put("maxUploadBytes", maxUploadBytes);                    // what this server accepts: the console says so before an upload
        }
        you.put("manage", authority.holds(who, "directory.manage", n.callNumber()));
        m.put("you", you);
        return m;
    }

    private static CallNumber required(String text, String what) {
        CallNumber cn = RolesController.scope(text);
        if (cn == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "give " + what + " as a Call Number");
        }
        return cn;
    }
}
