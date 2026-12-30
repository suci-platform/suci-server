// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.change;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.llm.Hashes;
import com.ash.suci.llm.LlmGateway;
import com.ash.suci.llm.store.LlmBudgets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@code llm.budget.set}: the budget of one period (DAY or MONTH) at a node, or its removal. Proposed by someone holding llm.manage there,
 * applied when a second person approves. The basis is the node's budgets in force.
 */
public final class LlmBudgetChange implements ChangeHandler {

    @Override
    public String kind() {
        return LlmGateway.BUDGET_SET;
    }

    @Override
    public String proposePermission() {
        return LlmGateway.MANAGE;
    }

    @Override
    public CallNumber scope(String payloadJson) {
        return Payloads.budget(payloadJson).node();
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        Payloads.budget(payloadJson);
        return Optional.empty();
    }

    @Override
    public Description describe(Connection c, String payloadJson) throws SQLException {
        Payloads.BudgetSet p = Payloads.budget(payloadJson);
        List<LlmBudgets.Budget> now = LlmBudgets.at(c, p.node(), p.purpose()).stream().filter(b -> b.period().equals(p.period())).toList();
        if (p.remove() && now.isEmpty()) {
            throw new IllegalArgumentException("There is no " + p.period() + (p.purpose() == LlmGateway.Purpose.ANSWER ? " Librarian" : "")
                    + " budget " + where(p) + " to remove.");
        }
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("before", now.isEmpty() ? null : view(now.getFirst()));
        diff.put("after", p.remove() ? null : Map.of("period", p.period(), "maxTokens", String.valueOf(p.maxTokens()),
                "maxCost", p.maxCost() == null ? "null" : p.maxCost().toPlainString(), "currency", String.valueOf(p.currency())));
        String what = p.purpose() == LlmGateway.Purpose.ANSWER ? " Librarian budget " : " language-model budget ";
        return new Description((p.remove() ? "Remove" : "Set") + " the " + p.period() + what + where(p) + ".",
                Hashes.canonical(diff));
    }

    @Override
    public String basis(Connection c, String payloadJson) throws SQLException {
        Payloads.BudgetSet p = Payloads.budget(payloadJson);
        return Hashes.sha256(Hashes.canonical(LlmBudgets.at(c, p.node(), p.purpose()).stream().map(LlmBudgetChange::view).toList()));
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        Payloads.BudgetSet p = Payloads.budget(payloadJson);
        LlmBudgets.set(c, p.node(), p.period(), p.maxTokens(), p.maxCost(), p.currency(), p.remove(), approver, ChangeHandler.applying(c).changeId(),
                p.purpose());
    }

    /** Where the budget is: at its node, or for the whole installation (the Librarian's root budget, no node). */
    private static String where(Payloads.BudgetSet p) {
        return p.node() == null ? "for the whole installation" : "at " + p.node();
    }

    private static Map<String, Object> view(LlmBudgets.Budget b) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("budgetId", b.budgetId().toString());
        m.put("period", b.period());
        m.put("maxTokens", b.maxTokens());
        m.put("maxCost", b.maxCost() == null ? null : b.maxCost().toPlainString());
        m.put("currency", b.currency());
        return m;
    }
}
