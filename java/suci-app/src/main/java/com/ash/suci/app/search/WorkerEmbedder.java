// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.tier2.EmbedClient;
import com.ash.suci.app.tier2.Tier2Client;
import com.ash.suci.embed.Embedder;
import com.ash.suci.ml.v1.EmbedKind;
import com.ash.suci.ml.v1.EmbedResponse;
import com.ash.suci.ml.v1.Passage;
import com.ash.suci.ml.v1.RuntimeFacts;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Mode {@code worker}: the ML worker over gRPC ({@link EmbedClient}, unchanged, with its checks and refusals) behind the {@link Embedder} seam. */
public final class WorkerEmbedder implements Embedder {

    public static final String PATH = "worker";
    /** The worker's largest batch ({@code suci.search.embed.batch} at most). */
    public static final int MAX_BATCH = 256;

    private final EmbedClient client;
    private final Info info;

    /**
     * @param leavesHost whether the worker is on another host ({@link EmbedSettings#remote()}); it is this installation's own model server
     *                   either way, so its residency is local
     */
    public WorkerEmbedder(EmbedClient client, boolean leavesHost) {
        this.client = client;
        this.info = new Info(PATH, "local", MAX_BATCH, leavesHost);
    }

    @Override
    public Info info() {
        return info;
    }

    @Override
    public Answer embed(List<Text> texts, Kind kind, Pin pin) {
        String modelSha256 = pin.sha256();
        int dimensions = pin.dimensions();
        List<Passage> ps = new ArrayList<>(texts.size());
        for (Text t : texts) {
            ps.add(Passage.newBuilder().setId(t.id()).setText(t.text()).build());
        }
        EmbedResponse r;
        try {
            r = client.embed(ps, kind == Kind.QUERY ? EmbedKind.QUERY : EmbedKind.PASSAGE, modelSha256, dimensions);
        } catch (Tier2Client.Refused e) {
            throw new Refused(e.getMessage());
        } catch (Tier2Client.Unavailable e) {
            throw new Unavailable(e.getMessage(), e);
        }
        List<float[]> vectors = new ArrayList<>(r.getVectorsCount());
        for (var v : r.getVectorsList()) {
            float[] a = new float[v.getValuesCount()];
            for (int i = 0; i < a.length; i++) {
                a[i] = v.getValues(i);
            }
            vectors.add(a);
        }
        Embedder.check(vectors, texts.size(), dimensions, "the ML worker");
        RuntimeFacts f = r.getRuntime();
        Map<String, String> runtime = new TreeMap<>();
        runtime.put("tokenizerSha256", f.getTokenizerSha256());
        runtime.put("onnxruntime", f.getOnnxruntimeVersion());
        runtime.put("graphOptimization", f.getGraphOptimization());
        runtime.put("intraOpThreads", Integer.toString(f.getIntraOpThreads()));
        runtime.put("pooling", f.getDecoderVersion());
        runtime.put("cpuIsa", f.getCpuIsa());
        return new Answer(vectors, r.getTruncated(), 0, new Facts(PATH, f.getModelSha256(), runtime));
    }

    @Override
    public void close() {
        client.close();
    }
}
