// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.change;

import com.ash.suci.core.CallNumber;
import com.ash.suci.llm.Hashes;
import com.ash.suci.llm.LlmGateway.Purpose;
import com.ash.suci.llm.LlmGateway.Residency;
import com.ash.suci.llm.store.LlmPolicies;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** The payloads of the two change kinds, read strictly: an unknown field or a wrong type is refused in one sentence. */
public final class Payloads {

    private static final ObjectMapper JSON = new ObjectMapper();

    private Payloads() {
    }

    /**
     * {@code llm.policy.set}: {@code {"node", "purpose", "enabled", "maxResidency", "locked", "queueAfterPublish"}}. {@code purpose} (S14) is
     * EXTRACT when absent; turning the Librarian on is {@code "purpose": "ANSWER"} and the same four eyes.
     */
    public record PolicySet(CallNumber node, LlmPolicies.Policy policy, Purpose purpose) {
        public PolicySet {
            purpose = purpose == null ? Purpose.EXTRACT : purpose;
        }

        public PolicySet(CallNumber node, LlmPolicies.Policy policy) {
            this(node, policy, Purpose.EXTRACT);
        }

        /** Canonical; an EXTRACT payload has no purpose field, so it reads and hashes as before S14. */
        public String json() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("node", node.toString());
            if (purpose != Purpose.EXTRACT) {
                m.put("purpose", purpose.name());
            }
            m.put("enabled", policy.enabled());
            m.put("maxResidency", policy.maxResidency().wire());
            m.put("locked", policy.locked());
            m.put("queueAfterPublish", policy.queueAfterPublish());
            return Hashes.canonical(m);
        }
    }

    /**
     * {@code llm.budget.set}: {@code {"node", "purpose", "period", "maxTokens", "maxCost", "currency", "remove"}}; purpose as for policies.
     * {@code node} null (absent) is the installation's Librarian budget at the root (S14, Fable's ruling 2): ANSWER only.
     */
    public record BudgetSet(CallNumber node, String period, Long maxTokens, BigDecimal maxCost, String currency, boolean remove, Purpose purpose) {
        public BudgetSet(CallNumber node, String period, Long maxTokens, BigDecimal maxCost, String currency, boolean remove) {
            this(node, period, maxTokens, maxCost, currency, remove, Purpose.EXTRACT);
        }

        public BudgetSet {
            purpose = purpose == null ? Purpose.EXTRACT : purpose;
            if (node == null && purpose != Purpose.ANSWER) {
                throw new IllegalArgumentException("A language-model policy or budget is set at a Directory node, named by its Call Number.");
            }
            if (node != null && purpose == Purpose.ANSWER && !remove) {
                // §2 has the installation's row only; an ask would charge one on the Shelf's home path and a replay would not (Fable L11)
                throw new IllegalArgumentException("The Librarian's budget is for the whole installation: leave out node until per-Shelf budgets exist.");
            }
            if (!"DAY".equals(period) && !"MONTH".equals(period)) {
                throw new IllegalArgumentException("A budget's period is DAY or MONTH.");
            }
            if (!remove) {
                if (maxTokens == null && maxCost == null) {
                    throw new IllegalArgumentException("A budget limits tokens, cost or both.");
                }
                if (maxTokens != null && maxTokens <= 0 || maxCost != null && maxCost.signum() <= 0) {
                    throw new IllegalArgumentException("A budget's limits are positive.");
                }
                if ((maxCost == null) != (currency == null) || currency != null && !currency.matches("[A-Z]{3}")) {
                    throw new IllegalArgumentException("A cost limit comes with its ISO 4217 currency, and only then.");
                }
            }
        }

        public String json() {
            Map<String, Object> m = new LinkedHashMap<>();
            if (node != null) {
                m.put("node", node.toString());
            }
            if (purpose != Purpose.EXTRACT) {
                m.put("purpose", purpose.name());
            }
            m.put("period", period);
            m.put("maxTokens", maxTokens);
            m.put("maxCost", maxCost == null ? null : maxCost.toPlainString());
            m.put("currency", currency);
            m.put("remove", remove);
            return Hashes.canonical(m);
        }
    }

    public static PolicySet policy(String json) {
        JsonNode n = object(json, Set.of("node", "purpose", "enabled", "maxResidency", "locked", "queueAfterPublish"));
        CallNumber node = node(n);
        Purpose purpose = purpose(n);
        boolean enabled = bool(n, "enabled", false);
        boolean locked = bool(n, "locked", false);
        boolean queue = bool(n, "queueAfterPublish", false);
        Residency r;
        try {
            r = Residency.of(text(n, "maxResidency", "local"));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("maxResidency is local, bank-cloud or external.");
        }
        if (locked && (enabled || queue)) {
            throw new IllegalArgumentException("A locked policy keeps Tier 3 off, so it is neither enabled nor queued.");
        }
        if (queue && !enabled) {
            throw new IllegalArgumentException("The after-publish queue runs only where Tier 3 is enabled.");
        }
        if (purpose == Purpose.ANSWER && (r != Residency.LOCAL || queue)) {
            throw new IllegalArgumentException("The Librarian uses only a local model and has no after-publish queue.");
        }
        return new PolicySet(node, new LlmPolicies.Policy(enabled, r, locked, queue), purpose);
    }

    public static BudgetSet budget(String json) {
        JsonNode n = object(json, Set.of("node", "purpose", "period", "maxTokens", "maxCost", "currency", "remove"));
        Purpose purpose = purpose(n);
        // the Librarian's installation budget names no node; every other budget names one (the same sentence as a bad node)
        CallNumber node = purpose == Purpose.ANSWER && !n.hasNonNull("node") ? null : node(n);
        Long tokens = null;
        if (n.hasNonNull("maxTokens")) {
            if (!n.get("maxTokens").canConvertToExactIntegral() || !n.get("maxTokens").canConvertToLong()) {
                throw new IllegalArgumentException("maxTokens is a whole number.");
            }
            tokens = n.get("maxTokens").asLong();
        }
        BigDecimal cost = null;
        if (n.hasNonNull("maxCost")) {
            JsonNode c = n.get("maxCost");
            try {
                cost = c.isNumber() ? c.decimalValue() : new BigDecimal(c.asText());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("maxCost is a number.");
            }
        }
        return new BudgetSet(node, text(n, "period", null), tokens, cost, text(n, "currency", null), bool(n, "remove", false), purpose);
    }

    private static JsonNode object(String json, Set<String> fields) {
        JsonNode n;
        try {
            n = JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("The change is a JSON object.");
        }
        if (n == null || !n.isObject()) {
            throw new IllegalArgumentException("The change is a JSON object.");
        }
        for (var it = n.fieldNames(); it.hasNext(); ) {
            String f = it.next();
            if (!fields.contains(f)) {
                throw new IllegalArgumentException("The change has a field it does not know: " + f + ".");
            }
        }
        return n;
    }

    private static CallNumber node(JsonNode n) {
        String t = text(n, "node", null);
        try {
            if (t != null && !t.isBlank()) {
                return CallNumber.parse(t.strip());
            }
        } catch (RuntimeException e) {
            // the same sentence as no node at all
        }
        throw new IllegalArgumentException("A language-model policy or budget is set at a Directory node, named by its Call Number.");
    }

    private static Purpose purpose(JsonNode n) {
        String p = text(n, "purpose", "EXTRACT");
        return switch (p) {
            case "EXTRACT" -> Purpose.EXTRACT;
            case "ANSWER" -> Purpose.ANSWER;
            default -> throw new IllegalArgumentException("purpose is EXTRACT or ANSWER.");
        };
    }

    private static boolean bool(JsonNode n, String f, boolean dflt) {
        JsonNode v = n.get(f);
        if (v == null || v.isNull()) {
            return dflt;
        }
        if (!v.isBoolean()) {
            throw new IllegalArgumentException(f + " is true or false.");
        }
        return v.asBoolean();
    }

    private static String text(JsonNode n, String f, String dflt) {
        JsonNode v = n.get(f);
        if (v == null || v.isNull()) {
            return dflt;
        }
        if (!v.isTextual()) {
            throw new IllegalArgumentException(f + " is text.");
        }
        return v.asText();
    }
}
