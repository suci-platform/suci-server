// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.embed.hosted.HostedIdentity;
import com.ash.suci.llm.LlmGateway;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * {@code embed.policy.set} (S15 §2): a subtree's embedding policy, when it widens (a further residency than the one in force there, or a lock
 * lifted). Proposed by someone holding {@code llm.manage} at the node, as {@code llm.policy.set} is, and applied when a second person approves.
 * Narrowing applies at once without a change ({@link EmbedPolicies#set}, through {@link EmbedPoliciesController}). The basis is the policy set at
 * the node and the one in force there, so an approval over a policy that moved since the proposal is refused as stale.
 *
 * <p>Payload: {@code {"node": "<Call Number>", "maxResidency": "local|bank-cloud|external", "locked": false}}.
 */
@Component
public class EmbedPolicyChange implements ChangeHandler {

    public static final String KIND = "embed.policy.set";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> FIELDS = Set.of("node", "maxResidency", "locked");

    /** A payload read. */
    public record PolicyAt(CallNumber node, EmbedPolicies.Policy policy) {
    }

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public String proposePermission() {
        return LlmGateway.MANAGE;
    }

    @Override
    public CallNumber scope(String payloadJson) {
        return read(payloadJson).node();
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        read(payloadJson);
        return Optional.empty();
    }

    @Override
    public Description describe(Connection c, String payloadJson) throws SQLException {
        PolicyAt p = read(payloadJson);
        EmbedPolicies.Effective now = EmbedPolicies.effective(c, p.node());
        Map<String, Object> before = new LinkedHashMap<>(), after = new LinkedHashMap<>();
        before.put("maxResidency", now.furthest());
        before.put("from", now.from().orElse(null));
        before.put("lockedAt", now.lockedAt().orElse(null));
        after.put("maxResidency", p.policy().maxResidency());
        after.put("locked", p.policy().locked());
        after.put("from", p.node().toString());
        // review L7: lifting a lock also lets the wider policies below it come into force; the summary says how many, and how far the furthest goes
        Optional<EmbedPolicies.Policy> own = EmbedPolicies.own(c, p.node(), false);
        String lift = "";
        if (own.isPresent() && own.get().locked() && !p.policy().locked()) {
            EmbedPolicies.Below below = EmbedPolicies.below(c, p.node());
            after.put("lockLifted", true);
            after.put("policiesBelow", below.count());
            after.put("furthestBelow", below.furthest());
            lift = ", lifting its lock" + (below.count() == 0 ? "" : " so that " + below.count() + " policies below it come into force, the furthest up to "
                    + below.furthest());
        }
        return new Description("Let the passages under " + p.node() + " be embedded up to " + p.policy().maxResidency() + lift
                + (p.policy().locked() ? ", locked for everything below" : "") + "; sealed and personal-data passages still stay local.",
                write(Map.of("before", before, "after", after)));
    }

    @Override
    public String basis(Connection c, String payloadJson) throws SQLException {
        PolicyAt p = read(payloadJson);
        EmbedPolicies.Effective now = EmbedPolicies.effective(c, p.node());
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("own", EmbedPolicies.own(c, p.node(), false).map(x -> x.maxResidency() + (x.locked() ? "+locked" : "")).orElse(null));
        b.put("furthest", now.furthest());
        b.put("from", now.from().orElse(null));
        b.put("lockedAt", now.lockedAt().orElse(null));
        return HostedIdentity.sha256(HostedIdentity.canonical(write(b)));
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        PolicyAt p = read(payloadJson);
        ChangeHandler.Applying applying = ChangeHandler.applying(c);
        // set_by is who proposed it, as embed_models.added_by (review L16); the approver is on the change
        EmbedPolicies.set(c, p.node(), p.policy(), applying.proposer(), applying.changeId());
    }

    /** The payload of a policy at a node. */
    public static String payload(CallNumber node, EmbedPolicies.Policy policy) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("node", node.toString());
        m.put("maxResidency", policy.maxResidency());
        m.put("locked", policy.locked());
        return write(m);
    }

    /** Reads a payload, or refuses it in one sentence (IllegalArgumentException). */
    public static PolicyAt read(String payloadJson) {
        JsonNode n;
        try {
            n = JSON.readTree(payloadJson);
        } catch (JsonProcessingException e) {
            n = null;
        }
        if (n == null || !n.isObject() || !n.path("node").isTextual() || !n.path("maxResidency").isTextual()
                || n.has("locked") && !n.get("locked").isBoolean()) {
            throw new IllegalArgumentException("An embedding policy names a node, a maxResidency and whether it is locked.");
        }
        for (var it = n.fieldNames(); it.hasNext();) {
            String f = it.next();
            if (!FIELDS.contains(f)) {
                throw new IllegalArgumentException("An embedding policy has no field " + f + ".");
            }
        }
        CallNumber node;
        try {
            node = CallNumber.parse(n.get("node").asText().strip());
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("node is a Call Number, such as ou=Risk,o=Bank.");
        }
        try {
            return new PolicyAt(node, new EmbedPolicies.Policy(n.get("maxResidency").asText(), n.path("locked").asBoolean(false)));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("maxResidency is local, bank-cloud or external.");
        }
    }

    private static String write(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
