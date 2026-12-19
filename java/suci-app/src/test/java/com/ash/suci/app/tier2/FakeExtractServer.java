// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import com.ash.suci.ml.v1.EntitiesRequest;
import com.ash.suci.ml.v1.EntitiesResponse;
import com.ash.suci.ml.v1.Entity;
import com.ash.suci.ml.v1.ExtractGrpc;
import com.ash.suci.ml.v1.InfoRequest;
import com.ash.suci.ml.v1.InfoResponse;
import com.ash.suci.ml.v1.PassageEntities;
import com.ash.suci.ml.v1.RuntimeFacts;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A deterministic stand-in for the ML worker's Extract service, on a loopback port: it finds the phrases of a small gazetteer (longest first,
 * no overlap), in code points as the contract says, and can be told to fail its next calls or to be slow. For tests only.
 */
final class FakeExtractServer implements AutoCloseable {

    static final String MODEL = "a".repeat(64), TOKENIZER = "b".repeat(64);

    final Map<String, String> gazetteer = new TreeMap<>();
    final AtomicInteger calls = new AtomicInteger(), infos = new AtomicInteger(), inFlight = new AtomicInteger(), maxInFlight = new AtomicInteger();
    final AtomicInteger failNext = new AtomicInteger();
    volatile long delayMillis;
    volatile int maxTokens = 384;
    volatile String model = MODEL;
    final List<Integer> passageWords = new java.util.concurrent.CopyOnWriteArrayList<>();
    private Server server;

    FakeExtractServer() {
        gazetteer.put("Deutsche Bank AG", "organisation");
        gazetteer.put("Frankfurt", "location");
        gazetteer.put("Müller", "person");
        gazetteer.put("Zoë Ångström", "person");
        gazetteer.put("Canada", "location");
    }

    FakeExtractServer start(int port) throws java.io.IOException {
        server = NettyServerBuilder.forAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(), port)).addService(new Service()).build().start();
        return this;
    }

    int port() {
        return server.getPort();
    }

    void stop() throws InterruptedException {
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Override
    public void close() throws InterruptedException {
        stop();
    }

    private RuntimeFacts facts(List<String> labels) {
        return RuntimeFacts.newBuilder().setModelId("fake-gliner").setModelSha256(model).setTokenizerSha256(TOKENIZER).setOnnxruntimeVersion("1.test")
                .setDecoderVersion("1").setGraphOptimization("all").setLabelsSha256(String.join("\n", labels)).build();
    }

    private final class Service extends ExtractGrpc.ExtractImplBase {
        @Override
        public void info(InfoRequest request, StreamObserver<InfoResponse> out) {
            infos.incrementAndGet();
            if (failNext.get() > 0 && failNext.decrementAndGet() >= 0) {
                out.onError(Status.UNAVAILABLE.withDescription("restarting").asRuntimeException());
                return;
            }
            out.onNext(InfoResponse.newBuilder().setRuntime(facts(List.of())).setMaxTokens(maxTokens).build());
            out.onCompleted();
        }

        @Override
        public void entities(EntitiesRequest req, StreamObserver<EntitiesResponse> out) {
            calls.incrementAndGet();
            int now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            try {
                if (delayMillis > 0) {
                    Thread.sleep(delayMillis);
                }
                if (failNext.get() > 0 && failNext.decrementAndGet() >= 0) {
                    out.onError(Status.UNAVAILABLE.withDescription("restarting").asRuntimeException());
                    return;
                }
                if (!req.getModelSha256().isEmpty() && !req.getModelSha256().equals(model)) {
                    out.onError(Status.FAILED_PRECONDITION.withDescription("model " + model + " is not the pinned model").asRuntimeException());
                    return;
                }
                EntitiesResponse.Builder r = EntitiesResponse.newBuilder().setModel("fake-gliner").setRuntime(facts(req.getLabelsList()));
                for (var p : req.getPassagesList()) {
                    passageWords.add(Windows.words(p.getText()));
                    r.addResults(PassageEntities.newBuilder().setId(p.getId()).addAllEntities(find(p.getText(), req)));
                }
                out.onNext(r.build());
                out.onCompleted();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                out.onError(Status.CANCELLED.asRuntimeException());
            } finally {
                inFlight.decrementAndGet();
            }
        }
    }

    private List<Entity> find(String text, EntitiesRequest req) {
        List<String> phrases = new ArrayList<>(gazetteer.keySet());
        phrases.sort(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()));
        boolean[] taken = new boolean[text.length()];
        List<Entity> out = new ArrayList<>();
        for (String phrase : phrases) {
            String label = gazetteer.get(phrase);
            if (!req.getLabelsList().contains(label)) {
                continue;
            }
            float score = 0.75f + (phrase.length() % 20) / 100f;
            if (req.getThreshold() > 0 && score < req.getThreshold()) {
                continue;
            }
            for (int at = text.indexOf(phrase); at >= 0; at = text.indexOf(phrase, at + 1)) {
                boolean free = true;
                for (int k = at; k < at + phrase.length(); k++) {
                    free &= !taken[k];
                }
                if (!free) {
                    continue;
                }
                java.util.Arrays.fill(taken, at, at + phrase.length(), true);
                int start = text.codePointCount(0, at);
                out.add(Entity.newBuilder().setStart(start).setEnd(start + phrase.codePointCount(0, phrase.length())).setLabel(label).setScore(score)
                        .setText(phrase).build());
            }
        }
        out.sort(Comparator.comparingInt(Entity::getStart).thenComparingInt(Entity::getEnd).thenComparing(Entity::getLabel));
        return out;
    }
}
