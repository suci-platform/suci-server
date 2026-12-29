// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm;

import com.ash.suci.core.CallNumber;
import com.ash.suci.llm.check.OutputCheck;
import com.ash.suci.llm.check.Redaction;
import com.ash.suci.llm.provider.Resilient;
import com.ash.suci.llm.spi.Completion;
import com.ash.suci.llm.spi.CompletionRequest;
import com.ash.suci.llm.spi.LlmProvider;
import com.ash.suci.llm.spi.ProviderException;
import com.ash.suci.llm.spi.ProviderInfo;
import com.ash.suci.llm.store.LlmBudgets;
import com.ash.suci.llm.store.LlmCalls;
import com.ash.suci.llm.store.LlmPolicies;
import com.ash.suci.llm.store.LlmPrompts;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The Tier 3 gateway over the database's policies, budgets, prompts and evidence (see {@link LlmGateway} for the order of its steps).
 * Log lines name the call, its status and its provider, never a passage, a prompt or an answer.
 */
public final class Gateway implements LlmGateway {

    private static final Logger LOG = LoggerFactory.getLogger(Gateway.class);
    /** The seed sent to providers that take one: fixed, so a re-run asks exactly the same question. */
    public static final long SEED = 0L;

    /** One provider the gateway may use, with its settings (prices, limits) and its retry wrapper. */
    public record Route(LlmSettings.Provider config, Resilient resilient) {
        public ProviderInfo info() {
            return resilient.provider().info();
        }
    }

    private final DataSource ds;
    private final LlmSettings settings;
    private final List<Route> routes;
    private final LlmPolicies policies;
    private final LlmBudgets budgets;
    private final LlmCalls calls;
    private final LlmPrompts prompts;

    private final ModelCards cards;

    public Gateway(DataSource ds, LlmSettings settings, List<Route> routes) {
        this(ds, settings, routes, ModelCards.NONE);
    }

    public Gateway(DataSource ds, LlmSettings settings, List<Route> routes, ModelCards cards) {
        this.cards = cards;
        this.ds = ds;
        this.settings = settings;
        this.routes = List.copyOf(routes);
        this.policies = new LlmPolicies(ds);
        this.budgets = new LlmBudgets(ds);
        this.calls = new LlmCalls(ds);
        this.prompts = new LlmPrompts(ds);
    }

    /** Routes for the configured providers, built in order of preference; {@code build} makes each provider from its settings. */
    public static List<Route> routes(LlmSettings s, java.util.function.Function<LlmSettings.Provider, LlmProvider> build, Resilient.Sleeper sleeper) {
        List<Route> out = new ArrayList<>();
        for (LlmSettings.Provider p : s.providers()) {
            out.add(new Route(p, new Resilient(build.apply(p), p.concurrency(), s.attempts(), s.backoff(), s.requestTimeout(), s.breakerFailures(),
                    s.breakerOpen(), sleeper, null)));
        }
        return out;
    }

    public LlmSettings settings() {
        return settings;
    }

    public List<Route> routes() {
        return routes;
    }

    public LlmPolicies policies() {
        return policies;
    }

    public LlmBudgets budgets() {
        return budgets;
    }

    public LlmCalls calls() {
        return calls;
    }

    public LlmPrompts prompts() {
        return prompts;
    }

    public DataSource dataSource() {
        return ds;
    }

    @Override
    public boolean enabledFor(CallNumber at) {
        LlmPolicies.Effective e = policies.effective(at);
        return e.enabled() && route(e.policy().maxResidency()).isPresent();
    }

    /** The first provider, in order of preference, that a passage of residency {@code allowed} may go to. */
    Optional<Route> route(Residency allowed) {
        return routes.stream().filter(r -> r.info().residency().ordinal() <= allowed.ordinal()).findFirst();
    }

    @Override
    public Result extract(Request r) {
        Prompt prompt = prompts.newest(r.promptId()).orElseThrow(() -> new IllegalArgumentException("There is no prompt " + r.promptId() + "."));
        OutputCheck.schema(r.outputSchema());
        String schema = Hashes.canonical(r.outputSchema());
        String schemaSha = Hashes.sha256(schema);
        UUID callId = UUID.randomUUID();
        Sealer sealer = r.sealer();

        LlmPolicies.Effective policy = policies.effective(r.at());
        Residency allowed = policy.policy().maxResidency();
        if (sealer != null) {
            allowed = Residency.LOCAL;                       // ENVELOPE and personal-data Editions never leave the installation
        }
        Optional<Route> chosen = policy.enabled() ? route(allowed) : Optional.empty();
        if (chosen.isEmpty()) {
            String why = policy.enabled() ? "No provider configured may receive passages of this Edition." : "Tier 3 is off for this Edition's subtree.";
            String inputHash = sealer != null ? sealer.mac(utf8(r.passage())) : Hashes.sha256(r.passage());
            record(new LlmCalls.Row(callId, r.cardId(), r.principal(), "none", "none", null, prompt.id(), prompt.version(), prompt.sha256(), schemaSha,
                    inputHash, null, "{}", null, null, null, null, allowed.wire(), 1, Status.POLICY.name(), null, null, r.generation(), null, null, null,
                    null));
            return refusal(callId, Status.POLICY, Optional.empty(), r.generation(), why);
        }
        Route route = chosen.get();
        ProviderInfo info = route.info();
        LlmSettings.Provider cfg = route.config();
        ModelCards.Verdict verdict = cards.of(info.modelDigest());
        if (verdict.held() != null) {
            String inputHash = sealer != null ? sealer.mac(utf8(r.passage())) : Hashes.sha256(r.passage());
            record(new LlmCalls.Row(callId, r.cardId(), r.principal(), info.name(), info.model(), info.modelDigest(), prompt.id(), prompt.version(),
                    prompt.sha256(), schemaSha, inputHash, null, "{}", null, null, null, null, info.residency().wire(), 1, Status.POLICY.name(), null, null,
                    r.generation(), null, null, null, null));
            return refusal(callId, Status.POLICY, Optional.empty(), r.generation(), verdict.held());
        }
        UUID cardOfModel = verdict.cardId();

        Redaction redaction = info.residency() == Residency.LOCAL ? Redaction.none(r.passage()) : Redaction.of(r.passage(), r.sensitive());
        Prompt.Rendered rendered = prompt.render(redaction.text(), schema);
        int maxTokens = cfg.maxTokens();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("temperature", 0);
        params.put("seed", info.seeds() ? SEED : null);
        params.put("maxTokens", maxTokens);
        String paramsJson = Hashes.canonical(params);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("model", info.model());
        request.put("modelDigest", info.modelDigest());
        request.put("system", rendered.system());
        request.put("user", rendered.user());
        request.put("schema", schema);
        request.put("params", paramsJson);
        byte[] requestBytes = utf8(Hashes.canonical(request));
        String requestSha = sealer != null ? sealer.mac(requestBytes) : Hashes.sha256(requestBytes);
        // the input is the passage as the provider sees it: a change in what is redacted is a different question
        String inputHash = sealer != null ? sealer.mac(utf8(redaction.text())) : Hashes.sha256(redaction.text());
        String cacheKey = Hashes.sha256(r.cardId() + "\n" + info.modelDigest() + "\n" + prompt.sha256() + "\n" + schemaSha + "\n" + paramsJson + "\n" + inputHash);
        String promptText = rendered.system() + "\n\n" + rendered.user();

        Optional<LlmCalls.Recorded> recorded = calls.recorded(r.cardId(), cacheKey);
        if (recorded.isPresent()) {
            LlmCalls.Recorded rec = recorded.get();
            String answer = rec.responseEnc() != null ? new String(sealer.open(rec.responseEnc(), aad("response", rec.callId())), StandardCharsets.UTF_8)
                    : rec.responseText();
            OutputCheck.Checked checked = OutputCheck.check(answer, schema, r.passage(), redaction, r.lang());
            Status st = checked.invalid() ? Status.INVALID_OUTPUT : Status.OK;
            record(new LlmCalls.Row(callId, r.cardId(), r.principal(), info.name(), info.model(), info.modelDigest(), prompt.id(), prompt.version(),
                    prompt.sha256(), schemaSha, requestSha, Hashes.sha256(answer == null ? "" : answer), paramsJson, 0, 0, BigDecimal.ZERO, cfg.currency(),
                    info.residency().wire(), 1, st.name(), cacheKey, rec.callId(), rec.generation(), null, null, null, null).under(cardOfModel));
            LOG.debug("Tier 3 call {} replayed {} ({})", callId, rec.callId(), st);
            return new Result(callId, st, st == Status.OK ? OutputCheck.json(checked) : null, true, Optional.empty(), rec.generation(),
                    checked.reason());
        }

        long estimate = utf8(rendered.system()).length + utf8(rendered.user()).length + (long) maxTokens;   // a token is at least one byte
        BigDecimal estimateCost = cost(cfg, utf8(rendered.system()).length + utf8(rendered.user()).length, maxTokens);
        LlmBudgets.Reservation res = budgets.reserve(r.at(), estimate, cfg.priced() ? estimateCost : null, cfg.currency(), settings.reservation());
        if (!res.granted()) {
            Status st = res.currencyMismatch() ? Status.POLICY : Status.OVER_BUDGET;
            record(new LlmCalls.Row(callId, r.cardId(), r.principal(), info.name(), info.model(), info.modelDigest(), prompt.id(), prompt.version(),
                    prompt.sha256(), schemaSha, requestSha, null, paramsJson, null, null, null, null, info.residency().wire(), 1, st.name(), cacheKey, null,
                    r.generation(), null, null, null, null).under(cardOfModel));
            return refusal(callId, st, res.retryAt(), r.generation(), res.currencyMismatch()
                    ? "A cost budget over this Edition is in another currency than the provider's prices." : "A budget covering this Edition is spent.");
        }
        UUID reservation = res.reservationId().get();

        Resilient.Answer answer;
        try {
            answer = route.resilient().call(new CompletionRequest(rendered.system(), rendered.user(), "tier3", schema, 0.0, info.seeds() ? SEED : null,
                    maxTokens));
        } catch (Resilient.Failed f) {
            budgets.release(reservation, callId);
            Status st = f.last() != null && f.last().kind() == ProviderException.Kind.TIMEOUT ? Status.TIMEOUT : Status.PROVIDER_ERROR;
            record(evidence(callId, r, info, prompt, schemaSha, requestSha, null, paramsJson, null, null, null, cfg, Math.max(1, f.attempts()), st, cacheKey,
                    promptText, null, sealer).under(cardOfModel));
            LOG.warn("Tier 3 call {} to {}: {} after {} tries ({})", callId, info.name(), st, f.attempts(), f.getMessage());
            return refusal(callId, st, Optional.empty(), r.generation(), f.getMessage());
        } catch (RuntimeException e) {
            budgets.release(reservation, callId);
            throw e;
        }
        Completion c = answer.completion();
        int in = c.tokensIn() > 0 || c.tokensOut() > 0 ? c.tokensIn() : utf8(rendered.system()).length + utf8(rendered.user()).length;
        int out = c.tokensIn() > 0 || c.tokensOut() > 0 ? c.tokensOut() : utf8(c.text()).length;
        BigDecimal cost = cost(cfg, in, out);
        Status st;
        OutputCheck.Checked checked = null;
        String why = null;
        if (c.refused()) {
            st = Status.POLICY;
            why = "The model declined to answer.";
        } else {
            checked = OutputCheck.check(c.text(), schema, r.passage(), redaction, r.lang());
            st = checked.invalid() ? Status.INVALID_OUTPUT : Status.OK;
            why = checked.reason();
        }
        LlmCalls.Row row = evidence(callId, r, info, prompt, schemaSha, requestSha, Hashes.sha256(c.text()), paramsJson, in, out, cost, cfg, answer.attempts(),
                st, cacheKey, promptText, c.text(), sealer).under(cardOfModel);
        com.ash.suci.llm.store.Jdbc.tx(ds, conn -> {
            LlmBudgets.settle(conn, reservation, (long) in + out, cost, callId);
            LlmCalls.insert(conn, row);
            return null;
        });
        LOG.debug("Tier 3 call {} to {}: {}", callId, info.name(), st);
        return new Result(callId, st, st == Status.OK ? OutputCheck.json(checked) : null, false, Optional.empty(), r.generation(), why);
    }

    private static LlmCalls.Row evidence(UUID callId, Request r, ProviderInfo info, Prompt prompt, String schemaSha, String requestSha, String responseSha,
            String paramsJson, Integer in, Integer out, BigDecimal cost, LlmSettings.Provider cfg, int attempt, Status st, String cacheKey, String promptText,
            String responseText, Sealer sealer) {
        String pt = null, rt = null;
        byte[] pe = null, re = null;
        if (sealer != null) {
            pe = sealer.seal(utf8(promptText), aad("prompt", callId));
            re = responseText == null ? null : sealer.seal(utf8(responseText), aad("response", callId));
        } else {
            pt = promptText;
            rt = responseText;
        }
        return new LlmCalls.Row(callId, r.cardId(), r.principal(), info.name(), info.model(), info.modelDigest(), prompt.id(), prompt.version(),
                prompt.sha256(), schemaSha, requestSha, responseSha, paramsJson, in, out, cost, cost == null ? null : cfg.currency(), info.residency().wire(),
                attempt, st.name(), cacheKey, null, r.generation(), pt, rt, pe, re);
    }

    /** What sealed evidence is bound to: its call and its part, so a sealed text moved to another row does not open. */
    public static String aad(String part, UUID callId) {
        return "suci-llm/" + part + "/" + callId;
    }

    private static Result refusal(UUID callId, Status st, Optional<java.time.Instant> retryAt, int generation, String why) {
        return new Result(callId, st, null, false, retryAt, generation, why);
    }

    private void record(LlmCalls.Row row) {
        calls.insert(row);
    }

    static BigDecimal cost(LlmSettings.Provider p, long in, long out) {
        return p.costInPer1k().multiply(BigDecimal.valueOf(in)).add(p.costOutPer1k().multiply(BigDecimal.valueOf(out)))
                .divide(BigDecimal.valueOf(1000), 6, RoundingMode.UP);
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** Gives back expired reservations (the sweeper). */
    public int sweep() {
        return budgets.sweep();
    }

    /** How long a reservation lives before the sweeper may give it back. */
    public Duration reservationTtl() {
        return settings.reservation();
    }
}
