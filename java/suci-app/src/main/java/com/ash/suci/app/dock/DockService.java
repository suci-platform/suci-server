// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.dock;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.editions.EditionService;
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
 * <li>{@code resolve}: inherited ontologies and retention class (planned: Sprints 7 and 16);</li>
 * <li>{@code commit}: the Edition, sealed, signed and in the lake (on arrival);</li>
 * <li>{@code extract}: Tier 1, deterministic;</li>
 * <li>{@code validate}, {@code graph} (Sprint 8), {@code index} (Sprint 11): planned;</li>
 * <li>{@code publish}: the Edition's PUBLISHED event; the acquisition is done.</li>
 * </ol>
 */
public final class DockService {

    /** The saga's steps, in order, with the sprint that builds each one not built yet. */
    public static final Map<String, String> STEPS = steps();
    /** The steps this release runs after the commit, in order. */
    static final List<String> QUEUED = List.of("extract", "publish");
    private static final ObjectMapper JSON = new ObjectMapper();

    private static Map<String, String> steps() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("authorize", null);
        m.put("resolve", "S7");
        m.put("commit", null);
        m.put("extract", null);
        m.put("validate", "S8");
        m.put("graph", "S8");
        m.put("index", "S11");
        m.put("publish", null);
        return java.util.Collections.unmodifiableMap(m);
    }

    private final EditionService editions;
    private final PgDock dock;
    private final Tier1 tier1;
    private final String nodeId;
    private volatile Runnable nudge = () -> {
    };

    public DockService(EditionService editions, PgDock dock, Tier1 tier1, String nodeId) {
        this.editions = editions;
        this.dock = dock;
        this.tier1 = tier1;
        this.nodeId = nodeId;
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
        dock.started(acquisition, step, nodeId);
        return switch (step) {
            case "extract" -> extract(work, acquisition, card, next);
            case "publish" -> dock.finish(work, nodeId, acquisition, cardId, "publish", json(Map.of("event", "PUBLISHED")),
                    c -> PgDock.published(c, cardId, dock.acquisitionOf(cardId).map(PgDock.Acquisition::acquiredBy).orElse("dock"),
                            json(Map.of("acquisition", acquisition.toString()))), next);
            default -> throw new Permanent("unknown step " + step);
        };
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
        Tier1.Result r = tier1.extract(opened.content(), opened.contentType());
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
        detail.put("skipped", r.skipped());
        detail.put("warnings", r.warnings());
        detail.put("resultSha256", sha256(rows));                // FR-05: the same document always gives this same hash
        detail.put("millis", (System.nanoTime() - t0) / 1_000_000);
        return dock.finish(work, nodeId, acquisition, card.cardId(), "extract", json(detail), c -> PgDock.writeExtractions(c, card.cardId(), 1, rows), next);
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
            } else {
                st.put("state", "FAILED".equals(a.state()) ? "NOT_RUN" : "WAITING");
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
