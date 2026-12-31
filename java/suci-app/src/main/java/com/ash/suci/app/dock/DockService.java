// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.dock;

import com.ash.suci.app.models.ModelHeld;
import com.ash.suci.app.models.ModelRuns;
import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.editions.EditionService;
import com.ash.suci.app.tier2.Tier2Client;
import com.ash.suci.app.tier2.Tier2Step;
import com.ash.suci.dock.extract.DocumentText;
import com.ash.suci.dock.extract.Extract;
import com.ash.suci.dock.extract.Tier1;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.persistence.PgEditions;
import com.ash.suci.trust.sign.Canonical;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.Optional;
import java.util.UUID;

/**
 * The Receiving Dock saga (F-DOCK-01, §8.7). An acquisition is authorised and committed on arrival (the lake commit is the point of
 * truth); its later steps are queued work that any node does, each once. The steps, in order:
 * <ol>
 * <li>{@code authorize}: content.write at the Volume (on arrival);</li>
 * <li>{@code commit}: the Edition, sealed, signed and in the lake (on arrival);</li>
 * <li>{@code resolve}: the ontology bindings in force where the Edition lives, as of its {@code committed_at} (never "now");</li>
 * <li>{@code extract}: Tier 1, deterministic;</li>
 * <li>{@code extract2}: Tier 2 entity mentions (GLiNER); off unless turned on for the subtree, then it records that it was skipped;</li>
 * <li>{@code facts} (Sprint 10): quantities as data, a {@link DockStep} of its own; until one is registered it records that it was skipped;</li>
 * <li>{@code validate}: the front matter's data graph against the bound ontologies' SHACL shapes; an Edition that fails goes to the Hold
 * Shelf (the acquisition is HELD, the Edition QUARANTINED, nothing further is queued);</li>
 * <li>{@code graph}: the Edition graph with its provenance, through the graph store's transactional writer, in the step's own
 * transaction;</li>
 * <li>{@code route}: the Edition's slices of the Domain KGs that route an ontology it was validated against ({@code DomainRouter}), through
 * the graph store's transactional writer, in the step's own transaction as the graph step;</li>
 * <li>{@code index} (Sprint 11): planned;</li>
 * <li>{@code publish}: the Edition's PUBLISHED event (RELEASED, for one revalidated off the Hold Shelf); the acquisition is done. In the
 * same transaction it queues the after-publish jobs ({@link DockJob}) the Edition wants, which never hold publication back.</li>
 * </ol>
 *
 * <p>Steps and jobs in files of their own are registered at start ({@link #register}): a lane adds one without editing this class.
 */
public final class DockService {

    /** The saga's steps, in order, with the sprint that builds each one not built yet. */
    public static final Map<String, String> STEPS = steps();
    /** The steps this release runs after the commit, in order. */
    static final List<String> QUEUED = List.of("resolve", "extract", "extract2", "facts", "validate", "graph", "route", "index", "publish");
    /** The steps built into this class (the others are {@link DockStep}s). */
    private static final java.util.Set<String> BUILT_IN = java.util.Set.of("resolve", "extract", "extract2", "validate", "graph", "route", "publish");
    /** The built-in steps that do not need the gate. */
    private static final java.util.Set<String> NO_GATE = java.util.Set.of("extract", "extract2", "route", "publish");
    private static final ObjectMapper JSON = new ObjectMapper();

    private static Map<String, String> steps() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("authorize", null);
        m.put("commit", null);
        m.put("resolve", null);
        m.put("extract", null);
        m.put("extract2", null);
        m.put("facts", null);
        m.put("validate", null);
        m.put("graph", null);
        m.put("route", null);
        m.put("index", null);
        m.put("publish", null);
        return java.util.Collections.unmodifiableMap(m);
    }

    private final EditionService editions;
    private final PgDock dock;
    private final DocumentText texts;
    private final Tier1 tier1;
    private final String nodeId;
    private volatile Runnable nudge = () -> {
    };
    private volatile Gate gate;
    private volatile Tier2Step tier2;
    private volatile ReviewGate reviewGate;
    private final Map<String, DockStep> steps = new java.util.concurrent.ConcurrentHashMap<>(Map.of("facts", stub("facts"), "index", stub("index")));
    private final Map<String, DockJob> jobs = new java.util.concurrent.ConcurrentHashMap<>(Map.of(
            DockJob.LAKE_TABLES, unwanted(DockJob.LAKE_TABLES), DockJob.EXTRACT3, unwanted(DockJob.EXTRACT3)));

    public DockService(EditionService editions, PgDock dock, DocumentText texts, Tier1 tier1, String nodeId) {
        this.editions = editions;
        this.dock = dock;
        this.texts = texts;
        this.tier1 = tier1;
        this.nodeId = nodeId;
    }

    private volatile com.ash.suci.app.domain.DomainRouter router;

    /** Wired at start (DomainConfiguration): the route step waits for it. */
    public void router(com.ash.suci.app.domain.DomainRouter router) {
        this.router = router;
    }

    /** Wired at start (GateConfiguration): the resolve, validate and graph steps wait for it. */
    public void gate(Gate gate) {
        this.gate = gate;
    }

    /** Wired at start (WorkflowConfiguration): the graph step waits for it, so no graph, route, index or vector is written for an Edition that owes a review. */
    public void reviewGate(ReviewGate reviewGate) {
        this.reviewGate = reviewGate;
    }

    public Gate gate() {
        return gate;
    }

    /** Wired at start (Tier2Configuration) when a subtree turns Tier 2 on; until then, and elsewhere, the extract2 step is skipped. */
    public void tier2(Tier2Step step) {
        this.tier2 = step;
    }

    /**
     * Registers steps and jobs built in files of their own (at start, before the workers run). A step must be one the saga names and not
     * one built into this class; registering one replaces its stub. A job replaces the stub of its kind, or adds a kind.
     */
    public void register(java.util.Collection<? extends DockStep> more, java.util.Collection<? extends DockJob> moreJobs) {
        for (DockStep st : more) {
            if (!QUEUED.contains(st.name()) || BUILT_IN.contains(st.name())) {
                throw new IllegalArgumentException("the saga has no step " + st.name() + " to be provided by a DockStep");
            }
            steps.put(st.name(), st);
        }
        for (DockJob j : moreJobs) {
            if (PgDock.KIND.equals(j.kind())) {
                throw new IllegalArgumentException("a job cannot be named " + PgDock.KIND);
            }
            jobs.put(j.kind(), j);
        }
    }

    /** The work_queue kinds this node's Dock workers claim: saga steps and every known job that is not a background one. */
    public List<String> kinds() {
        List<String> out = new ArrayList<>();
        out.add(PgDock.KIND);
        out.addAll(jobKinds(false));
        return out;
    }

    /** The kinds only this node's background workers claim. */
    List<String> backgroundKinds() {
        return jobKinds(true);
    }

    private List<String> jobKinds(boolean background) {
        return jobs.values().stream().filter(j -> j.background() == background).map(DockJob::kind).sorted().toList();
    }

    /** The step this node runs for {@code name} (a registered one, or the stub), if the saga names it as a DockStep. */
    Optional<DockStep> step(String name) {
        return Optional.ofNullable(steps.get(name));
    }

    /** A step the saga names but nobody built yet: recorded as skipped, so the saga's record shows every step. */
    static DockStep stub(String name) {
        return new DockStep() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public boolean run(Context ctx) {
                return ctx.skipped(name + " is not built on this node");
            }
        };
    }

    /** A job kind nobody built yet: no Edition wants it, so nothing is queued. */
    static DockJob unwanted(String kind) {
        return new DockJob() {
            @Override
            public String kind() {
                return kind;
            }

            @Override
            public boolean wanted(PgEditions.Card card) {
                return false;
            }

            @Override
            public void run(Context ctx) {
                throw ctx.permanent("The job " + kind + " is not built on this node.");
            }
        };
    }

    /** Work was queued outside a step (the Hold Shelf): this node's workers look at once. */
    public void wake() {
        nudge.run();
    }

    /** Called when this node queues work, so its own workers pick it up at once. */
    void onQueued(Runnable r) {
        this.nudge = r;
    }

    public String nodeId() {
        return nodeId;
    }

    public PgDock store() {
        return dock;
    }

    /** Authorised already by the caller: commits the Edition and starts its saga, both in one transaction. */
    public Acquired acquire(String who, PgEditions.Volume volume, EditionService.Upload upload) {
        return acquire(who, volume, upload, null);
    }

    /**
     * With the request's Idempotency-Key: when this person already made an acquisition with it (the first try's node died before it
     * could answer), that one is the answer; a second run racing the first fails on the key and answers with the first's.
     */
    public Acquired acquire(String who, PgEditions.Volume volume, EditionService.Upload upload, String idemKey) {
        if (idemKey != null) {
            Optional<Acquired> earlier = earlier(who, idemKey);
            if (earlier.isPresent()) {
                return earlier.get();
            }
        }
        try {
            return run(who, volume, upload, idemKey);
        } catch (RuntimeException e) {
            if (idemKey != null && isKeyClash(e)) {
                return earlier(who, idemKey).orElseThrow(() -> e);
            }
            throw e;
        }
    }

    private Optional<Acquired> earlier(String who, String idemKey) {
        return dock.byKey(who, idemKey).flatMap(ids -> editions.card(ids[1]).map(card -> new Acquired(ids[0], card, true)));
    }

    private static boolean isKeyClash(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().contains("acquisitions_acquired_by_idem_key_key")) {
                return true;
            }
        }
        return false;
    }

    private Acquired run(String who, PgEditions.Volume volume, EditionService.Upload upload, String idemKey) {
        UUID acquisition = UUID.randomUUID();
        PgEditions.Card card = editions.publish(who, volume, upload, (c, n) -> {
            Map<String, String> done = new LinkedHashMap<>();
            done.put("authorize", json(Map.of("by", who, "permission", "content.write", "at", volume.callNumber().toString())));
            Map<String, Object> commit = new TreeMap<>();
            commit.put("edition", n.editionDn());
            commit.put("lake", n.lakeSnapshotRef());
            commit.put("sha256", n.sha256());
            commit.put("protection", n.protection());
            commit.put("signingKey", n.signingKeyId());
            done.put("commit", json(commit));
            PgDock.start(c, acquisition, n.cardId(), volume.nodeId(), who, idemKey, nodeId, done, QUEUED.getFirst());
        });
        nudge.run();
        return new Acquired(acquisition, card, false);
    }

    /** {@code again}: the answer is an earlier acquisition made with the same Idempotency-Key. */
    public record Acquired(UUID acquisition, PgEditions.Card card, boolean again) {
    }

    /** Thrown by a step that must not be retried (the Edition fails its checks): the acquisition fails at once. */
    static final class Permanent extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Permanent(String message) {
            super(message);
        }
    }

    /** Does one claimed step; returns whether it did anything (false: it was done already). */
    boolean run(PgDock.Work work) {
        JsonNode p = parse(work.payloadJson());
        UUID acquisition = UUID.fromString(p.path("acquisition").asText());
        UUID cardId = UUID.fromString(p.path("card").asText());
        String step = p.path("step").asText();
        int at = QUEUED.indexOf(step);
        if (at < 0) {
            throw new Permanent("unknown step " + step);
        }
        String next = at + 1 < QUEUED.size() ? QUEUED.get(at + 1) : null;
        PgEditions.Card card = editions.card(cardId).orElseThrow(() -> new Permanent("no card " + cardId));
        Gate g = gate;
        DockStep provided = BUILT_IN.contains(step) ? null : steps.get(step);
        if (g == null && (provided != null ? provided.needsGate() : !NO_GATE.contains(step))) {
            throw new IllegalStateException("the Dock's gate is not wired yet");   // retried: wiring finishes as the node starts
        }
        dock.started(acquisition, step, nodeId);
        String acquiredBy = dock.acquisitionOf(cardId).map(PgDock.Acquisition::acquiredBy).orElse("dock");
        if (provided != null) {
            return provided.run(new StepContext(work, acquisition, card, acquiredBy, provided.needsGate() ? g : null, step, next));
        }
        return switch (step) {
            case "resolve" -> dock.finish(work, nodeId, acquisition, cardId, "resolve",
                    Gate.resolveDetail(g.resolve(card.volume(), card.committedAt())), c -> {
                    }, next);
            case "extract" -> extract(work, acquisition, card, next);
            case "extract2" -> extract2(work, acquisition, card, next);
            case "validate" -> validate(g, work, acquisition, card, next);
            case "graph" -> {
                ReviewGate review = this.reviewGate;
                if (review == null) {
                    throw new IllegalStateException("the Dock's review gate is not wired yet");   // retried, never passed by
                }
                if (review.hold(work, nodeId, acquisition, cardId, acquiredBy)) {
                    yield true;                                        // held with reason REVIEW: the last approval queues graph again
                }
                String validated = dock.stepDetail(cardId, "validate").orElseThrow(() -> new Permanent("the Edition was not validated"));
                var change = g.graph(card, acquiredBy, validated);
                var writer = g.writer();
                Map<String, Object> detail = new TreeMap<>();
                detail.put("graph", change.graph().value());
                detail.put("quads", change.quads().size());
                detail.put("graphSha256", com.ash.suci.dock.graph.EditionGraphBuilder.sha256(change.quads()));
                yield dock.finish(work, nodeId, acquisition, cardId, "graph", json(detail), c -> {
                    keyActive(c, card);
                    writer.apply(c, List.of(change));
                }, next);
            }
            case "route" -> {
                var router = this.router;
                if (g == null || router == null) {
                    throw new IllegalStateException("the Dock's router is not wired yet");   // retried: wiring finishes as the node starts
                }
                String validated = dock.stepDetail(cardId, "validate").orElseThrow(() -> new Permanent("the Edition was not validated"));
                var edition = g.graph(card, acquiredBy, validated);
                // the slices are cut from the Edition graph rebuilt here: it must be the one the graph step wrote, byte for byte
                String written = parse(dock.stepDetail(cardId, "graph").orElseThrow(() -> new Permanent("the Edition graph was not written")))
                        .path("graphSha256").asText();
                if (!written.equals(com.ash.suci.dock.graph.EditionGraphBuilder.sha256(edition.quads()))) {
                    throw new Permanent("the Edition graph rebuilt for routing differs from the one written");
                }
                var routed = router.route(card, validated, edition);
                var writer = g.writer();
                yield dock.finish(work, nodeId, acquisition, cardId, "route", routed.detailJson(), c -> {
                    keyActive(c, card);
                    writer.apply(c, routed.changes());
                }, next);
            }
            case "publish" -> {
                PgDock.Publication how = dock.publication(cardId);
                String event = how == PgDock.Publication.PUBLISH ? "PUBLISHED" : "RELEASED";
                Map<String, Object> detail = new TreeMap<>();
                detail.put("event", event);
                if (how == PgDock.Publication.NONE) {
                    detail.put("already", true);                          // a curator released it from the Hold Shelf
                }
                // a curator's release takes effect here, once the graph is written: the event names them and their hold
                java.util.Optional<String[]> curator = how == PgDock.Publication.RELEASE ? dock.releasedFromHold(cardId) : java.util.Optional.empty();
                Map<String, Object> evDetail = new TreeMap<>();
                evDetail.put("acquisition", acquisition.toString());
                curator.ifPresent(r -> {
                    evDetail.put("holdId", r[0]);
                    evDetail.put("resolution", "RELEASED");
                    detail.put("releasedBy", r[1]);
                });
                String ev = json(evDetail);
                String releaser = curator.map(r -> r[1]).orElse(acquiredBy);
                List<String> after = jobs.values().stream().filter(j -> j.wanted(card)).map(DockJob::kind).sorted().toList();
                if (!after.isEmpty()) {
                    detail.put("jobs", after);
                }
                yield dock.finish(work, nodeId, acquisition, cardId, "publish", json(detail), c -> {
                    switch (how) {
                        case PUBLISH -> PgDock.published(c, cardId, acquiredBy, ev);
                        case RELEASE -> PgDock.released(c, cardId, releaser, ev);
                        case NONE -> {
                        }
                    }
                    for (String kind : after) {
                        PgDock.enqueueJob(c, kind, cardId);
                    }
                }, next);
            }
            default -> throw new Permanent("unknown step " + step);
        };
    }

    /** Does one claimed after-publish job. */
    void runJob(PgDock.Work work) {
        JsonNode p = parse(work.payloadJson());
        UUID cardId = UUID.fromString(p.path("card").asText());
        DockJob job = jobs.get(work.kind());
        if (job == null) {
            throw new Permanent("there is no job " + work.kind() + " on this node");
        }
        PgEditions.Card card = editions.card(cardId).orElseThrow(() -> new Permanent("no card " + cardId));
        job.run(new DockJob.Context() {
            @Override
            public PgDock.Work work() {
                return work;
            }

            @Override
            public PgEditions.Card card() {
                return card;
            }

            @Override
            public String nodeId() {
                return nodeId;
            }

            @Override
            public EditionService.Opened open() {
                return opened(card);
            }

            @Override
            public void done(PgDock.Results results) {
                dock.jobDone(work, nodeId, c -> {
                    keyActive(c, card);
                    results.write(c);
                });
            }

            @Override
            public RuntimeException permanent(String message) {
                return new Permanent(message);
            }
        });
    }

    /** The Edition's content, every check again; a failed check or a shredded Edition fails the work for good. */
    private EditionService.Opened opened(PgEditions.Card card) {
        try {
            return editions.open(card);
        } catch (SuciException e) {
            if (e.errorCode() == ErrorCode.INTEGRITY || e.errorCode() == ErrorCode.GONE) {
                throw new Permanent(e.getMessage());
            }
            throw e;
        }
    }

    /** What a {@link DockStep} sees. */
    private final class StepContext implements DockStep.Context {
        private final PgDock.Work work;
        private final UUID acquisition;
        private final PgEditions.Card card;
        private final String acquiredBy;
        private final Gate gate;
        private final String step;
        private final String next;

        StepContext(PgDock.Work work, UUID acquisition, PgEditions.Card card, String acquiredBy, Gate gate, String step, String next) {
            this.work = work;
            this.acquisition = acquisition;
            this.card = card;
            this.acquiredBy = acquiredBy;
            this.gate = gate;
            this.step = step;
            this.next = next;
        }

        @Override
        public PgDock.Work work() {
            return work;
        }

        @Override
        public UUID acquisition() {
            return acquisition;
        }

        @Override
        public PgEditions.Card card() {
            return card;
        }

        @Override
        public String acquiredBy() {
            return acquiredBy;
        }

        @Override
        public String nodeId() {
            return nodeId;
        }

        @Override
        public Gate gate() {
            return gate;
        }

        @Override
        public EditionService.Opened open() {
            return opened(card);
        }

        @Override
        public Optional<String> detail(String earlier) {
            return dock.stepDetail(card.cardId(), earlier);
        }

        @Override
        public boolean finish(String detailJson, PgDock.Results results) {
            return dock.finish(work, nodeId, acquisition, card.cardId(), step, detailJson, c -> {
                keyActive(c, card);
                results.write(c);
            }, next);
        }

        @Override
        public boolean skipped(String why) {
            return DockService.this.skipped(work, acquisition, card.cardId(), step, why, next);
        }

        @Override
        public RuntimeException permanent(String message) {
            return new Permanent(message);
        }
    }

    /**
     * Refuses to write an Edition's extractions or graphs once its key is destroyed: a shred that committed while this step was running would otherwise
     * find no graph to drop and leave this one behind. The key row is held FOR SHARE until the step commits, and shredding takes it FOR
     * UPDATE first, so the two never interleave. An Edition with no key (protection NONE) cannot be shredded at all.
     */
    private static void keyActive(java.sql.Connection c, PgEditions.Card card) throws java.sql.SQLException {
        if (card.keyId() == null) {
            return;
        }
        try (var ps = c.prepareStatement("SELECT state FROM edition_keys WHERE key_id = ? FOR SHARE")) {
            ps.setString(1, card.keyId());
            try (var rs = ps.executeQuery()) {
                if (!rs.next() || !"ACTIVE".equals(rs.getString(1))) {
                    throw new Permanent("the Edition was shredded");
                }
            }
        }
    }

    /** A step that has nothing to do: it is still recorded, with why, so the saga's record shows every step. */
    private boolean skipped(PgDock.Work work, UUID acquisition, UUID cardId, String step, String why, String next) {
        return dock.finish(work, nodeId, acquisition, cardId, step, json(Map.of("skipped", why)), c -> {
        }, next);
    }

    /** Tier 2 (Sprint 9): off unless the Edition's subtree turns it on; then the step waits for the worker (retried), so publish waits too. */
    private boolean extract2(PgDock.Work work, UUID acquisition, PgEditions.Card card, String next) {
        Tier2Step t = tier2;
        if (t == null || !t.enabledFor(card.volume())) {
            return skipped(work, acquisition, card.cardId(), "extract2", "tier 2 is off", next);
        }
        EditionService.Opened opened;
        try {
            opened = editions.open(card);
        } catch (SuciException e) {
            if (e.errorCode() == ErrorCode.INTEGRITY || e.errorCode() == ErrorCode.GONE) {
                throw new Permanent(e.getMessage());
            }
            throw e;
        }
        Tier2Step.Done done;
        try {
            done = t.run(card, opened.content(), opened.contentType());
        } catch (Tier2Client.Refused e) {
            throw new Permanent(e.getMessage());
        }
        return dock.finish(work, nodeId, acquisition, card.cardId(), "extract2", done.detailJson(), c -> {
            keyActive(c, card);                                          // mentions are plaintext: never after a shred
            done.results().write(c);
        }, next);
    }

    private boolean validate(Gate g, PgDock.Work work, UUID acquisition, PgEditions.Card card, String next) {
        String resolved = dock.stepDetail(card.cardId(), "resolve").orElseThrow(() -> new Permanent("the bindings were not resolved"));
        Gate.Checked k = g.check(card, Gate.bindingsOf(resolved));
        if (k.passed()) {
            return dock.finish(work, nodeId, acquisition, card.cardId(), "validate", Gate.validateDetail(k), c -> {
            }, next);
        }
        dock.hold(work, nodeId, acquisition, card.cardId(), new PgDock.Hold(k.failure(), Gate.bindingsJson(k.bindings()), k.result().reportTtl(),
                k.result().reportSha256(), k.result().violations()));
        return true;
    }

    private boolean extract(PgDock.Work work, UUID acquisition, PgEditions.Card card, String next) {
        EditionService.Opened opened;
        try {
            opened = editions.open(card);                       // every check again: only a verified Edition is read
        } catch (SuciException e) {
            if (e.errorCode() == ErrorCode.INTEGRITY || e.errorCode() == ErrorCode.GONE) {
                throw new Permanent(e.getMessage());
            }
            throw e;
        }
        long t0 = System.nanoTime();
        DocumentText.Read read = texts.read(opened.content(), opened.contentType());
        Tier1.Result r = read.isSkipped() ? new Tier1.Result(List.of(), List.of(read.skipped())) : tier1.extract(read.text());
        List<String> warnings = new ArrayList<>(r.warnings());
        if (read.blankPages() > 0) {
            warnings.add(read.blankPages() + " of " + read.pageEnds().size() + " pages have no text layer");
        }
        List<PgDock.Extraction> rows = new ArrayList<>();
        Map<String, Integer> counts = new TreeMap<>();
        for (int i = 0; i < r.extracts().size(); i++) {
            Extract e = r.extracts().get(i);
            rows.add(new PgDock.Extraction(1, i, e.kind().name(), e.label(), json(e.value()), e.spanRef()));
            counts.merge(e.kind().name(), 1, Integer::sum);
        }
        Map<String, Object> detail = new TreeMap<>();
        detail.put("tier", 1);
        detail.put("found", counts);
        detail.put("skipped", read.isSkipped());
        detail.put("warnings", warnings);
        if (!read.pageEnds().isEmpty()) {
            detail.put("extractor", read.extractor());
            detail.put("pages", read.pages());
        }
        detail.put("resultSha256", sha256(rows));                // FR-05: the same document always gives this same hash
        detail.put("millis", (System.nanoTime() - t0) / 1_000_000);
        return dock.finish(work, nodeId, acquisition, card.cardId(), "extract", json(detail), c -> {
            keyActive(c, card);                                          // extracted text is plaintext: never after a shred
            PgDock.writeExtractions(c, card.cardId(), 1, rows);
            ModelRuns.recordRules(c, card.cardId(), Tier1.VERSION);
        }, next);
    }

    /** The acquisition as the API shows it: every step of the saga, done, waiting or planned. */
    public Map<String, Object> view(PgDock.Acquisition a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("acquisitionId", a.id());
        m.put("cardId", a.cardId());
        m.put("edition", a.editionDn());
        m.put("volume", a.volume().toString());
        m.put("acquiredBy", a.acquiredBy());
        m.put("state", a.state());
        m.put("createdAt", a.createdAt());
        m.put("finishedAt", a.finishedAt());
        m.put("error", a.error());
        List<Map<String, Object>> steps = new ArrayList<>();
        // a held run (no APPROVED model card) waits at its step; its one sentence is shown there
        String held = "RUNNING".equals(a.state()) ? dock.waitingFor(a.cardId(), ModelHeld.PREFIX).orElse(null) : null;
        for (var s : STEPS.entrySet()) {
            Map<String, Object> st = new LinkedHashMap<>();
            st.put("step", s.getKey());
            PgDock.Step done = a.steps().get(s.getKey());
            if (done != null) {
                st.put("state", "DONE");
                st.put("doneAt", done.doneAt());
                st.put("node", done.node());
                st.put("detail", parse(done.detailJson()));
            } else if (s.getValue() != null) {
                st.put("state", "PLANNED");
                st.put("planned", s.getValue());
            } else if ("HELD".equals(a.state()) && s.getKey().equals("validate")) {
                st.put("state", "HELD");                                  // on the Hold Shelf until a curator resolves it
            } else {
                st.put("state", "FAILED".equals(a.state()) ? "NOT_RUN" : "WAITING");
                if (held != null) {
                    st.put("reason", held);
                    held = null;
                }
            }
            steps.add(st);
        }
        m.put("steps", steps);
        m.put("stream", "/api/v1/acquisitions/" + a.id() + "/events");
        return m;
    }

    static String json(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static JsonNode parse(String s) {
        try {
            return JSON.readTree(s);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256(List<PgDock.Extraction> rows) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            for (PgDock.Extraction e : rows) {
                d.update(Canonical.json(Map.of("k", e.kind(), "l", e.label(), "v", e.valueJson(), "s", e.spanRef())).getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(d.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
