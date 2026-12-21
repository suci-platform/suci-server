// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.ml.v1.EmbedGrpc;
import com.ash.suci.ml.v1.EmbedRequest;
import com.ash.suci.ml.v1.EmbedResponse;
import com.ash.suci.ml.v1.RuntimeFacts;
import com.ash.suci.ml.v1.Vector;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;

/** A deterministic stand-in for the ML worker's Embed service, on a loopback port: a text's hash says which axis its vector lies on. For tests only. */
final class FakeEmbedServer implements AutoCloseable {

    static final String MODEL = "ca456c06b3a9505ddfd9131408916dd79290368331e7d76bb621f1cba6bc8665";

    final List<EmbedRequest> asked = new CopyOnWriteArrayList<>();
    volatile boolean down;
    /** Run in each call before it is answered. */
    volatile Runnable before = () -> {
    };
    /** Spoils the answer. */
    volatile UnaryOperator<EmbedResponse> answer = r -> r;
    private final Server server;

    FakeEmbedServer() throws java.io.IOException {
        server = NettyServerBuilder.forAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).addService(new EmbedGrpc.EmbedImplBase() {
            @Override
            public void texts(EmbedRequest req, StreamObserver<EmbedResponse> out) {
                asked.add(req);
                before.run();
                if (down) {
                    out.onError(Status.UNAVAILABLE.asRuntimeException());
                    return;
                }
                if (!req.getModelSha256().equals(MODEL)) {
                    out.onError(Status.FAILED_PRECONDITION.withDescription("another model").asRuntimeException());
                    return;
                }
                EmbedResponse.Builder r = EmbedResponse.newBuilder().setModel("fake-e5").setDimension(384).setRuntime(RuntimeFacts.newBuilder()
                        .setModelSha256(MODEL).setTokenizerSha256("b".repeat(64)).setOnnxruntimeVersion("1.test").setCpuIsa("avx2"));
                for (var p : req.getPassagesList()) {
                    r.addIds(p.getId()).addVectors(axis(Math.floorMod(p.getText().hashCode(), 384)));
                }
                out.onNext(answer.apply(r.build()));
                out.onCompleted();
            }
        }).build().start();
    }

    static Vector axis(int n) {
        Vector.Builder v = Vector.newBuilder();
        for (int i = 0; i < 384; i++) {
            v.addValues(i == n ? 1f : 0f);
        }
        return v.build();
    }

    String endpoint() {
        return "127.0.0.1:" + server.getPort();
    }

    @Override
    public void close() throws InterruptedException {
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }
}
