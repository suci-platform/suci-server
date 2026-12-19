// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.llm.LlmGateway.Residency;
import com.ash.suci.llm.LlmGateway.Result;
import com.ash.suci.llm.LlmGateway.Status;
import com.ash.suci.llm.provider.StubProvider;
import com.ash.suci.llm.spi.Completion;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.llm.store.LlmBudgets;
import com.ash.suci.llm.store.LlmPolicies;
import com.ash.suci.persistence.PgDirectory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * 50 concurrent calls through three gateways, each with its own connection pool (three nodes on one PostgreSQL), against one budget with
 * room for a few: the budget is never overspent, nothing stays reserved, and no provider is called without a reservation.
 */
class BudgetConcurrencyTest {

    @Test
    void fiftyCallsOnThreeNodesNeverOverspend() throws Exception {
        try (LlmTestDb db = LlmTestDb.create()) {
            CallNumber wing = CallNumber.parse("ou=Shared,o=Bank");
            new PgDirectory(db.ds).add(wing, NodeType.WING, "Shared");
            Jdbc.tx(db.ds, c -> {
                LlmPolicies.set(c, wing, new LlmPolicies.Policy(true, Residency.LOCAL, false, false), "test", null);
                LlmBudgets.set(c, wing, "DAY", 20_000L, null, null, false, "test", null);
                return null;
            });
            List<UUID> cards = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                cards.add(db.card(wing));
            }
            AtomicLong spent = new AtomicLong();
            List<StubProvider> stubs = new ArrayList<>();
            List<Gateway> nodes = new ArrayList<>();
            for (int n = 0; n < 3; n++) {
                // the answer uses every token the reservation allowed for output, the worst case for the budget
                StubProvider s = new StubProvider("local", Residency.LOCAL, req -> {
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    int in = req.system().length() + req.user().length();
                    spent.addAndGet(in + 256L);
                    return new Completion("{\"items\":[]}", in, 256, null, false);
                });
                stubs.add(s);
                nodes.add(GatewayTest.gateway(db.pool(6), Map.of(), s));
            }
            CallNumber[] volumes = new CallNumber[cards.size()];
            for (int i = 0; i < cards.size(); i++) {
                volumes[i] = db.volumeOf(cards.get(i));
            }
            ExecutorService pool = Executors.newFixedThreadPool(50);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Result>> results = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                int k = i;
                results.add(pool.submit(() -> {
                    go.await();
                    return nodes.get(k % 3).extract(new LlmGateway.Request(cards.get(k), volumes[k], "tester", Prompt.FACTS,
                            "Passage " + k + ": a limit of EUR 1,000.", Prompt.FACTS_SCHEMA));
                }));
            }
            go.countDown();
            int ok = 0, over = 0;
            for (Future<Result> f : results) {
                Status s = f.get().status();
                if (s == Status.OK) {
                    ok++;
                } else if (s == Status.OVER_BUDGET) {
                    over++;
                }
            }
            pool.shutdown();
            assertEquals(50, ok + over, "every call either ran or was refused for budget");
            assertTrue(ok >= 1 && over >= 1, "the budget had room for some only: ok " + ok + ", over " + over);
            long calls = stubs.stream().mapToLong(StubProvider::calls).sum();
            assertEquals(ok, calls, "no provider call without a reservation");
            String budget = db.one("SELECT budget_id FROM llm_budgets WHERE scope_path = '" + wing.ltree() + "' AND tx_to IS NULL");
            long used = Long.parseLong(db.one("SELECT used_tokens FROM llm_budget_usage WHERE budget_id = '" + budget + "'"));
            assertEquals(spent.get(), used, "the ledger settled what the providers used");
            assertTrue(used <= 20_000, "never overspent: " + used);
            assertEquals("0", db.one("SELECT reserved_tokens FROM llm_budget_usage WHERE budget_id = '" + budget + "'"));
            assertEquals(String.valueOf(ok), db.one("SELECT count(*) FROM llm_ledger WHERE kind = 'SETTLE' AND budget_id = '" + budget + "'"));
        }
    }
}
