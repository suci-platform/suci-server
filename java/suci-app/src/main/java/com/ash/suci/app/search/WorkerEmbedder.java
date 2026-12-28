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

/** Mode {@code worker}: the ML worker over gRPC ({@link EmbedClient}, unchanged, with its checks and refusals) behind the {@link Embedder} seam. */
public final class WorkerEmbedder implements Embedder {

    public static final String PATH = "worker";

    private final EmbedClient client;

    public WorkerEmbedder(EmbedClient client) {
        this.client = client;
    }

    @Override
    public Answer embed(List<Text> texts, Kind kind, String modelSha256, int dimensions) {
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
        return new Answer(vectors, r.getTruncated(), new Facts(PATH, f.getModelSha256(), f.getTokenizerSha256(), f.getOnnxruntimeVersion(),
                f.getGraphOptimization(), f.getIntraOpThreads(), f.getDecoderVersion(), f.getCpuIsa()));
    }

    @Override
    public void close() {
        client.close();
    }
}
