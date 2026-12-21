// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import com.ash.suci.ml.v1.EmbedGrpc;
import com.ash.suci.ml.v1.EmbedKind;
import com.ash.suci.ml.v1.EmbedRequest;
import com.ash.suci.ml.v1.EmbedResponse;
import com.ash.suci.ml.v1.Passage;
import com.ash.suci.ml.v1.Vector;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * The gRPC client of the ML worker's {@code Embed} service, with {@link Tier2Client}'s rules for deadlines, tries and refusals. The model is
 * always pinned, and an answer that is not one unit vector of the right size for each text, from that model, is refused: it is never stored.
 */
public final class EmbedClient implements AutoCloseable {

    private final EmbedGrpc.EmbedBlockingStub stub;
    private final WorkerCalls calls;
    private final Duration deadline;

    /** To {@code endpoint} ({@code host:port}), in plain text. */
    public EmbedClient(String endpoint, int concurrency, Duration deadline, int attempts, Duration backoff) {
        var channel = NettyChannelBuilder.forTarget(endpoint).usePlaintext().build();
        this.stub = EmbedGrpc.newBlockingStub(channel);
        this.calls = new WorkerCalls(channel, concurrency, attempts, backoff);
        this.deadline = deadline;
    }

    /** The vector of each text, in order. The worker adds the model's own prefix for {@code kind}. */
    public EmbedResponse embed(List<Passage> texts, EmbedKind kind, String modelSha256, int dimensions) {
        EmbedRequest req = EmbedRequest.newBuilder().addAllPassages(texts).setKind(kind).setModelSha256(modelSha256).build();
        EmbedResponse r = calls.call(() -> stub.withDeadlineAfter(deadline.toMillis(), TimeUnit.MILLISECONDS).texts(req));
        if (!r.getRuntime().getModelSha256().equals(modelSha256)) {
            throw new Tier2Client.Refused("the ML worker answered from a model that is not the pinned one");
        }
        if (r.getVectorsCount() != texts.size() || !r.getIdsList().equals(texts.stream().map(Passage::getId).toList())) {
            throw new Tier2Client.Refused("the ML worker did not answer the passages it was asked for");
        }
        for (Vector v : r.getVectorsList()) {
            double square = 0;
            for (float x : v.getValuesList()) {
                square += (double) x * x;
            }
            if (v.getValuesCount() != dimensions || !(Math.abs(square - 1) < 0.01)) {         // written so that NaN is refused too
                throw new Tier2Client.Refused("the ML worker answered with a vector that is not of length one in " + dimensions + " dimensions");
            }
        }
        return r;
    }

    @Override
    public void close() {
        calls.close();
    }
}
