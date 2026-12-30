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

    /**
     * The first provider, in order of preference, that a passage of residency {@code allowed} may go to. A hosted provider (a cloud API, S15 §4)
     * never takes a passage that must stay local, whatever residency its configuration states.
     */
    Optional<Route> route(Residency allowed) {
        return routes.stream().filter(r -> r.info().residency().ordinal() <= allowed.ordinal())
                .filter(r -> allowed != Residency.LOCAL || !r.resilient().provider().hosted()).findFirst();
    }

    /**
     * The Librarian's provider (S14 owner decision 2, S15 owner decision 7): the first local provider that is not hosted. A provider that is not
     * local, or is a cloud API, serves EXTRACT only; this is code, and no policy reaches it.
     */
    Optional<Route> answerRoute() {
        return routes.stream().filter(r -> r.info().residency() == Residency.LOCAL && !r.resilient().provider().hosted()).findFirst();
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
        // review B2: the record says what was sent; a provider that takes no temperature sampled at its own default, recorded as null
        params.put("temperature", route.resilient().provider().samples() ? 0 : null);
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

    // ---- the Librarian (S14) -------------------------------------------------------------------------------------------------------------

    @Override
    public boolean answersAt(CallNumber at) {
        return policies.effective(at, Purpose.ANSWER).enabled() && answerRoute().isPresent();
    }

    /** The prompt of an answer call as it would be sent, with its hash and parameters; null when it cannot be built here. */
    private record AnswerPrompt(Route route, Prompt prompt, String schema, String schemaSha, Prompt.Rendered rendered, int maxTokens, String paramsJson,
            String requestSha, UUID card) {
    }

    /**
     * The checks before anything is sent, and the prompt: a local provider (owner decision 2, whatever any policy says), an APPROVED card with
     * usage ANSWER for its digest, an installation budget at the root (Fable's ruling 2), the template. A refusal is a sentence in
     * {@code refusal[0]}.
     */
    private AnswerPrompt prepare(AnswerRequest r, String[] refusal) {
        Optional<Route> chosen = answerRoute();
        if (chosen.isEmpty()) {
            refusal[0] = routes.isEmpty() ? "The Librarian has no local model on this node."
                    : "The Librarian answers only with a local model, and every model on this node is hosted or not local.";
            return null;
        }
        Route route = chosen.get();
        ProviderInfo info = route.info();
        Optional<UUID> card = cards.answerCard(info.modelDigest());
        if (card.isEmpty()) {
            refusal[0] = "No APPROVED model card lets the Librarian's model answer questions.";
            return null;
        }
        if (!com.ash.suci.llm.store.Jdbc.tx(ds, c -> LlmBudgets.installation(c, Purpose.ANSWER))) {
            refusal[0] = "The Librarian has no installation budget yet, so it does not answer.";
            return null;
        }
        Optional<Prompt> found = r.promptVersion() == null ? prompts.newest(r.promptId()) : prompts.version(r.promptId(), r.promptVersion());
        if (found.isEmpty()) {
            refusal[0] = "The Librarian's prompt is not installed on this node.";
            return null;
        }
        Prompt prompt = found.get();
        OutputCheck.schema(r.outputSchema());
        String schema = Hashes.canonical(r.outputSchema());
        String schemaSha = Hashes.sha256(schema);
        List<String> texts = r.passages().stream().map(AnswerPassage::text).toList();
        Prompt.Rendered rendered = prompt.renderAnswer(r.question(), texts, schema, Prompt.delimiterTag(r.answerId()));
        int maxTokens = Math.min(r.maxAnswerTokens(), route.config().maxTokens());
        Map<String, Object> params = new LinkedHashMap<>();
        // review B2: the record says what was sent; a provider that takes no temperature sampled at its own default, recorded as null
        params.put("temperature", route.resilient().provider().samples() ? 0 : null);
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
        byte[] bytes = utf8(Hashes.canonical(request));
        String requestSha = r.requestMac() != null ? r.requestMac().apply(bytes) : Hashes.sha256(bytes);
        return new AnswerPrompt(route, prompt, schema, schemaSha, rendered, maxTokens, paramsJson, requestSha, card.get());
    }

    /**
     * The hash {@link #answer} would record for this request ({@code request_sha256}), without sending anything or spending a budget; empty
     * when the request would be refused before sending. A replay compares it with the recorded hash first (S14 §3, Replay step 1).
     */
    public Optional<String> answerRequestSha256(AnswerRequest r) {
        AnswerPrompt ap = prepare(r, new String[1]);
        return ap == null ? Optional.empty() : Optional.of(ap.requestSha());
    }

    @Override
    public AnswerResult answer(AnswerRequest r) {
        String[] refusal = new String[1];
        AnswerPrompt ap = prepare(r, refusal);
        if (ap == null) {
            return AnswerResult.refused(null, Status.POLICY, Optional.empty(), refusal[0]);
        }
        Route route = ap.route();
        ProviderInfo info = route.info();
        LlmSettings.Provider cfg = route.config();
        Prompt prompt = ap.prompt();
        UUID callId = UUID.randomUUID();
        int promptBytes = utf8(ap.rendered().system()).length + utf8(ap.rendered().user()).length;
        long estimate = promptBytes + (long) ap.maxTokens();                // a token is at least one byte
        BigDecimal estimateCost = cost(cfg, promptBytes, ap.maxTokens());
        LlmBudgets.Reservation res = budgets.reserve(r.at(), estimate, cfg.priced() ? estimateCost : null, cfg.currency(), settings.reservation(),
                Purpose.ANSWER);
        if (!res.granted()) {
            Status st = res.currencyMismatch() ? Status.POLICY : Status.OVER_BUDGET;
            record(answerRow(callId, r, info, ap, null, null, null, null, cfg, 1, st));
            return answerResult(callId, st, null, ap, info, null, 0, 0, res.retryAt(), res.currencyMismatch()
                    ? "A Librarian budget is in another currency than the model's prices." : "The Librarian's budget is spent until it resets.");
        }
        UUID reservation = res.reservationId().get();
        CompletionRequest req = new CompletionRequest(ap.rendered().system(), ap.rendered().user(), "librarian", ap.schema(), 0.0,
                info.seeds() ? SEED : null, ap.maxTokens());
        // the wall time of the call: the provider's own retries and queue included; past it the call is abandoned and its budget given back
        java.util.concurrent.FutureTask<Resilient.Answer> task = new java.util.concurrent.FutureTask<>(() -> route.resilient().call(req));
        Thread.ofVirtual().name("suci-librarian-call").start(task);
        Resilient.Answer answer;
        try {
            answer = task.get(r.deadline().toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException | InterruptedException e) {
            task.cancel(true);
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            budgets.release(reservation, callId);
            record(answerRow(callId, r, info, ap, null, null, null, null, cfg, 1, Status.TIMEOUT));
            LOG.warn("Librarian call {} to {}: TIMEOUT after {} ms", callId, info.name(), r.deadline().toMillis());
            return answerResult(callId, Status.TIMEOUT, null, ap, info, null, 0, 0, Optional.empty(), "The Librarian's model did not answer in time.");
        } catch (java.util.concurrent.ExecutionException e) {
            budgets.release(reservation, callId);
            if (e.getCause() instanceof Resilient.Failed f) {
                Status st = f.last() != null && f.last().kind() == ProviderException.Kind.TIMEOUT ? Status.TIMEOUT : Status.PROVIDER_ERROR;
                record(answerRow(callId, r, info, ap, null, null, null, null, cfg, Math.max(1, f.attempts()), st));
                LOG.warn("Librarian call {} to {}: {} after {} tries ({})", callId, info.name(), st, f.attempts(), f.last() == null ? "no answer" : f.last().kind());
                return answerResult(callId, st, null, ap, info, null, 0, 0, Optional.empty(), "The Librarian's model could not answer.");
            }
            throw e.getCause() instanceof RuntimeException x ? x : new IllegalStateException("The Librarian's call failed.", e.getCause());
        }
        Completion c = answer.completion();
        int in = c.tokensIn() > 0 || c.tokensOut() > 0 ? c.tokensIn() : promptBytes;
        int out = c.tokensIn() > 0 || c.tokensOut() > 0 ? c.tokensOut() : utf8(c.text()).length;
        BigDecimal cost = cost(cfg, in, out);
        Status st;
        String why = null;
        if (c.refused()) {
            st = Status.POLICY;
            why = "The model declined to answer.";
        } else {
            OutputCheck.Document doc = OutputCheck.document(c.text(), ap.schema());
            st = doc.root() == null ? Status.INVALID_OUTPUT : Status.OK;
            why = doc.reason();
        }
        String responseSha = Hashes.sha256(c.text());
        LlmCalls.Row row = answerRow(callId, r, info, ap, responseSha, in, out, cost, cfg, answer.attempts(), st);
        com.ash.suci.llm.store.Jdbc.tx(ds, conn -> {
            LlmBudgets.settle(conn, reservation, (long) in + out, cost, callId);
            LlmCalls.insert(conn, row);
            return null;
        });
        LOG.debug("Librarian call {} to {}: {}", callId, info.name(), st);
        return answerResult(callId, st, st == Status.OK ? c.text() : null, ap, info, responseSha, in, out, Optional.empty(), why);
    }

    /** An answer call's evidence: hashes only, never a text in either form (the schema refuses text on a row with an answer). */
    private static LlmCalls.Row answerRow(UUID callId, AnswerRequest r, ProviderInfo info, AnswerPrompt ap, String responseSha, Integer in, Integer out,
            BigDecimal cost, LlmSettings.Provider cfg, int attempt, Status st) {
        return new LlmCalls.Row(callId, null, r.principal(), info.name(), info.model(), info.modelDigest(), ap.prompt().id(), ap.prompt().version(),
                ap.prompt().sha256(), ap.schemaSha(), ap.requestSha(), responseSha, ap.paramsJson(), in, out, cost, cost == null ? null : cfg.currency(),
                info.residency().wire(), attempt, st.name(), null, r.replayOf(), 1, null, null, null, null, ap.card(), r.answerId());
    }

    private static AnswerResult answerResult(UUID callId, Status st, String output, AnswerPrompt ap, ProviderInfo info, String responseSha, int in, int out,
            Optional<java.time.Instant> retryAt, String why) {
        return new AnswerResult(callId, st, output, ap.prompt().id(), ap.prompt().version(), ap.prompt().sha256(), ap.schemaSha(), info.model(),
                info.modelDigest(), ap.card(), ap.paramsJson(), ap.requestSha(), responseSha, in, out, retryAt, why);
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
