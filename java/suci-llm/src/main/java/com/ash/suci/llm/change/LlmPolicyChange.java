// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.change;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.llm.Hashes;
import com.ash.suci.llm.LlmGateway;
import com.ash.suci.llm.store.LlmPolicies;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * {@code llm.policy.set}: a subtree's Tier 3 policy. Only a change that widens it (Tier 3 on, a further residency, the after-publish queue
 * on, a lock lifted) comes here, proposed by someone holding llm.manage at the node and applied when a second person approves; narrowing
 * applies at once through {@link LlmPolicies#set} without a change. The basis is the policy set at the node and the one in force there, so
 * an approval over a policy that moved since the proposal is refused as stale.
 */
public final class LlmPolicyChange implements ChangeHandler {

    @Override
    public String kind() {
        return LlmGateway.POLICY_SET;
    }

    @Override
    public String proposePermission() {
        return LlmGateway.MANAGE;
    }

    @Override
    public CallNumber scope(String payloadJson) {
        return Payloads.policy(payloadJson).node();
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        Payloads.policy(payloadJson);
        return Optional.empty();
    }

    @Override
    public Description describe(Connection c, String payloadJson) throws SQLException {
        Payloads.PolicySet p = Payloads.policy(payloadJson);
        LlmPolicies.Effective now = LlmPolicies.effective(c, p.node(), p.purpose());
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("before", view(now.policy(), now.from().orElse(null)));
        diff.put("after", view(p.policy(), p.node().toString()));
        String what = p.purpose() == LlmGateway.Purpose.ANSWER ? "the Librarian's policy" : "the Tier 3 policy";
        return new Description("Set " + what + " at " + p.node() + ": " + (p.policy().enabled() ? "on, up to " + p.policy().maxResidency().wire() : "off")
                + (p.policy().queueAfterPublish() ? ", queued after publish" : "") + ".", Hashes.canonical(diff));
    }

    @Override
    public String basis(Connection c, String payloadJson) throws SQLException {
        Payloads.PolicySet p = Payloads.policy(payloadJson);
        LlmPolicies.Effective now = LlmPolicies.effective(c, p.node(), p.purpose());
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("own", LlmPolicies.own(c, p.node(), false, p.purpose()).map(x -> view(x, p.node().toString())).orElse(null));
        b.put("effective", view(now.policy(), now.from().orElse(null)));
        b.put("lockedAt", now.lockedAt().orElse(null));
        return Hashes.sha256(Hashes.canonical(b));
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        Payloads.PolicySet p = Payloads.policy(payloadJson);
        LlmPolicies.set(c, p.node(), p.policy(), approver, ChangeHandler.applying(c).changeId(), p.purpose());
    }

    static Map<String, Object> view(LlmPolicies.Policy p, String from) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", p.enabled());
        m.put("maxResidency", p.maxResidency().wire());
        m.put("locked", p.locked());
        m.put("queueAfterPublish", p.queueAfterPublish());
        m.put("from", from);
        return m;
    }
}
