// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed.hosted;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;

/**
 * A name can hide a changed model (design §2). So when a hosted model is proposed its vectors of eight fixed public sentences are stored beside
 * it ({@code embed_models.canary}) and shown to the checker; the embedder embeds them again at start, every 24 hours and before each re-embed,
 * and stops if any cosine is under {@link #LEAST}. The sentences are embedded as passages (with the passage prefix), one request.
 *
 * <p>Hosted vectors are not bit-stable from one call to the next, so this is a tolerance, not an equality: the bit-identical claim is the
 * in-server path's only.
 */
public final class Canary {

    /** Public sentences in the languages of the installations Sūci is built for; never changed, since every stored canary was taken over them. */
    public static final List<String> SENTENCES = List.of(
            "The capital requirement is a minimum ratio of capital to risk-weighted assets.",
            "Le ratio de liquidité à court terme doit rester supérieur à cent pour cent.",
            "Die Bank meldet ihre Großkredite vierteljährlich an die Aufsichtsbehörde.",
            "El informe anual describe los riesgos operativos del grupo.",
            "Interest rates rose by a quarter of a percentage point in March.",
            "A cat sat on the warm windowsill and watched the rain.",
            "Water boils at one hundred degrees Celsius at sea level.",
            "Quarterly results are published on the investor relations page.");

    /** The least cosine between a stored canary vector and today's that keeps the embedder in use. */
    public static final double LEAST = 0.999;

    private static final ObjectMapper JSON = new ObjectMapper();

    private Canary() {
    }

    /** The stored canary: a JSON array of eight arrays of numbers, each of {@code dimensions} numbers. */
    public static List<float[]> parse(String json, int dimensions) {
        JsonNode n;
        try {
            n = json == null ? null : JSON.readTree(json);
        } catch (JsonProcessingException e) {
            n = null;
        }
        if (n == null || !n.isArray() || n.size() != SENTENCES.size()) {
            throw new IllegalArgumentException("A hosted model's canary is eight vectors.");
        }
        List<float[]> out = new ArrayList<>(n.size());
        for (JsonNode v : n) {
            if (!v.isArray() || v.size() != dimensions) {
                throw new IllegalArgumentException("A hosted model's canary vectors have the model's " + dimensions + " dimensions.");
            }
            float[] a = new float[dimensions];
            for (int i = 0; i < dimensions; i++) {
                if (!v.get(i).isNumber()) {
                    throw new IllegalArgumentException("A hosted model's canary vectors are numbers.");
                }
                a[i] = v.get(i).floatValue();
            }
            out.add(a);
        }
        return List.copyOf(out);
    }

    /** The canary as {@code embed_models.canary} stores it. */
    public static String json(List<float[]> vectors) {
        StringBuilder b = new StringBuilder("[");
        for (int k = 0; k < vectors.size(); k++) {
            b.append(k == 0 ? "[" : ",[");
            float[] v = vectors.get(k);
            for (int i = 0; i < v.length; i++) {
                b.append(i == 0 ? "" : ",").append(v[i]);
            }
            b.append(']');
        }
        return b.append(']').toString();
    }

    /** The least cosine between each stored vector and today's (eight pairs); -1 when the two are not the same shape. */
    public static double least(List<float[]> stored, List<float[]> today) {
        if (stored.size() != today.size()) {
            return -1;
        }
        double least = 1;
        for (int k = 0; k < stored.size(); k++) {
            float[] a = stored.get(k), b = today.get(k);
            if (a.length != b.length) {
                return -1;
            }
            double dot = 0, na = 0, nb = 0;
            for (int i = 0; i < a.length; i++) {
                dot += (double) a[i] * b[i];
                na += (double) a[i] * a[i];
                nb += (double) b[i] * b[i];
            }
            double cos = na == 0 || nb == 0 ? -1 : dot / Math.sqrt(na * nb);
            least = Math.min(least, Double.isNaN(cos) ? -1 : cos);
        }
        return least;
    }
}
