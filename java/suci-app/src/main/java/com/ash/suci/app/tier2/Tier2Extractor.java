// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import com.ash.suci.dock.graph.EditionGraphBuilder;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.ml.v1.Entity;
import com.ash.suci.ml.v1.EntitiesResponse;
import com.ash.suci.ml.v1.InfoResponse;
import com.ash.suci.ml.v1.Passage;
import com.ash.suci.ml.v1.RuntimeFacts;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.trust.sign.Canonical;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * What Tier 2 finds in one document: windows (Java), the worker's entities with code-point offsets turned into Java offsets, the rows of
 * {@code extractions}, and the mention quads of the card's slice. Everything is a function of the text, the labels, the threshold and the
 * runtime the worker names, so a rerun, a restarted worker or another node gives the same rows and the same slice (the fingerprint says
 * which runtime that was).
 */
public final class Tier2Extractor {

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.WRITE_BIGDECIMAL_AS_PLAIN);
    static final String SUCI = "urn:suci:vocab:";
    static final String PROV = "http://www.w3.org/ns/prov#";
    private static final Term.Iri TYPE = new Term.Iri(EditionGraphBuilder.RDF_TYPE);

    /** What one document gave. {@code runtime}: the worker's facts, as the fingerprint's inputs. */
    public record Result(List<PgDock.Extraction> rows, List<Quad> quads, String graph, String fingerprint, Map<String, Object> runtime,
            String resultSha256, String sliceSha256, int windows, Map<String, Integer> found, String modelSha256, String lockSha256) {
    }

    private final Tier2Client client;
    private final Tier2Settings settings;

    /** Sees what the worker runs before it sees a word of the document: the model gate (throws to hold the run). */
    private final Consumer<InfoResponse> gate;

    public Tier2Extractor(Tier2Client client, Tier2Settings settings) {
        this(client, settings, info -> {
        });
    }

    public Tier2Extractor(Tier2Client client, Tier2Settings settings, Consumer<InfoResponse> gate) {
        this.client = client;
        this.settings = settings;
        this.gate = gate;
    }

    public Result extract(String text, UUID cardId, String editionIri) {
        InfoResponse info = client.info();
        RuntimeFacts facts = info.getRuntime();
        String pin = settings.modelSha256();
        if (!pin.isEmpty() && !pin.equals(facts.getModelSha256())) {
            throw new Tier2Client.Refused("the ML worker runs model " + facts.getModelSha256() + ", not the pinned " + pin);
        }
        if (info.getMaxTokens() < settings.windowWords()) {
            throw new Tier2Client.Refused("the ML worker takes windows of " + info.getMaxTokens() + " words; this server cuts " + settings.windowWords());
        }
        gate.accept(info);
        Map<String, Object> runtime = new TreeMap<>();
        runtime.put("model", facts.getModelId());
        runtime.put("modelSha256", facts.getModelSha256());
        runtime.put("tokenizerSha256", facts.getTokenizerSha256());
        runtime.put("onnxruntime", facts.getOnnxruntimeVersion());
        runtime.put("decoder", facts.getDecoderVersion());
        runtime.put("graphOptimization", facts.getGraphOptimization());
        String fingerprint = fingerprint(runtime);

        List<Windows.Window> windows = Windows.cut(text, settings.windowWords());
        List<Found> found = new ArrayList<>();
        for (int from = 0; from < windows.size(); from += settings.batch()) {
            List<Windows.Window> batch = windows.subList(from, Math.min(windows.size(), from + settings.batch()));
            List<Passage> passages = new ArrayList<>();
            for (int i = 0; i < batch.size(); i++) {
                passages.add(Passage.newBuilder().setId(String.valueOf(from + i)).setText(batch.get(i).text()).build());
            }
            EntitiesResponse r = client.entities(passages, settings.labels(), settings.threshold(), pin);
            if (!r.getRuntime().getModelSha256().equals(facts.getModelSha256()) || !r.getRuntime().getTokenizerSha256().equals(facts.getTokenizerSha256())) {
                throw new Tier2Client.Unavailable("the ML worker changed its model while a document was being read", null);
            }
            for (int i = 0; i < batch.size(); i++) {
                for (Entity e : r.getResults(i).getEntitiesList()) {
                    found.add(found(batch.get(i), e));
                }
            }
        }
        found.sort(Comparator.comparingInt(Found::start).thenComparingInt(Found::end).thenComparing(Found::label));

        List<PgDock.Extraction> rows = new ArrayList<>();
        List<Quad> quads = new ArrayList<>();
        Map<String, Integer> counts = new TreeMap<>();
        String graph = "urn:kg:mentions/" + cardId;
        Term.Iri g = new Term.Iri(graph);
        Term.Iri activity = new Term.Iri("urn:suci:software:tier2/" + fingerprint);
        for (int i = 0; i < found.size(); i++) {
            Found f = found.get(i);
            String span = "char=" + f.start() + "," + f.end();
            Map<String, Object> value = new TreeMap<>();
            value.put("text", f.text());
            value.put("score", f.score());
            rows.add(new PgDock.Extraction(2, i, "ENTITY", f.label(), write(value), span));
            counts.merge(f.label(), 1, Integer::sum);
            Term.Iri m = new Term.Iri(editionIri + "#m" + i);
            quads.add(new Quad(g, m, TYPE, new Term.Iri(SUCI + "Mention")));
            quads.add(new Quad(g, m, new Term.Iri(SUCI + "label"), Term.Literal.of(f.label())));
            quads.add(new Quad(g, m, new Term.Iri(SUCI + "text"), Term.Literal.of(f.text())));
            quads.add(new Quad(g, m, new Term.Iri(SUCI + "span"), Term.Literal.of(span)));
            quads.add(new Quad(g, m, new Term.Iri(SUCI + "score"), new Term.Literal(f.score().toPlainString(),
                    new Term.Iri("http://www.w3.org/2001/XMLSchema#decimal"), null)));
            quads.add(new Quad(g, m, new Term.Iri(PROV + "wasGeneratedBy"), activity));
        }
        List<Quad> sorted = EditionGraphBuilder.sorted(quads);
        List<String> bad = MentionShape.violations(sorted);
        if (!bad.isEmpty()) {
            throw new IllegalStateException("the mentions do not conform to suci:MentionShape: " + bad.getFirst());
        }
        return new Result(rows, sorted, graph, fingerprint, runtime, sha256(rows), EditionGraphBuilder.sha256(sorted), windows.size(), counts,
                facts.getModelSha256(), info.getModelsLockSha256());
    }

    private record Found(int start, int end, String label, BigDecimal score, String text) {
    }

    private Found found(Windows.Window w, Entity e) {
        String t = w.text();
        int cps = t.codePointCount(0, t.length());
        if (e.getStart() < 0 || e.getEnd() <= e.getStart() || e.getEnd() > cps) {
            throw new Tier2Client.Refused("the ML worker named a span outside its passage: " + e.getStart() + ".." + e.getEnd());
        }
        if (!settings.labels().contains(e.getLabel())) {
            throw new Tier2Client.Refused("the ML worker answered with a label that was not asked for: " + e.getLabel());
        }
        int a = t.offsetByCodePoints(0, e.getStart());
        int b = t.offsetByCodePoints(a, e.getEnd() - e.getStart());
        BigDecimal score = BigDecimal.valueOf(Math.round(e.getScore() * 10_000d), 4);
        return new Found(w.start() + a, w.start() + b, e.getLabel(), score, t.substring(a, b));
    }

    private String fingerprint(Map<String, Object> runtime) {
        Map<String, Object> f = new TreeMap<>(runtime);
        f.put("labels", String.join("\n", settings.labels()));
        f.put("threshold", BigDecimal.valueOf(settings.threshold()).stripTrailingZeros().toPlainString());
        f.put("chunker", Windows.VERSION + "/" + settings.windowWords());
        return hex(Canonical.json(f).getBytes(StandardCharsets.UTF_8));
    }

    /** Over the rows, as Tier 1's hash is: the same document, labels and runtime always give this same value. */
    static String sha256(List<PgDock.Extraction> rows) {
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

    private static String hex(byte[] b) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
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
