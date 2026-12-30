// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import com.ash.suci.app.asof.AsOfScope;
import com.ash.suci.app.graph.GraphScopes;
import com.ash.suci.app.graph.ShelfScopes;
import com.ash.suci.app.models.ModelGate;
import com.ash.suci.app.profile.ProductionProfile;
import com.ash.suci.app.search.ChunkIndexSweeper;
import com.ash.suci.app.search.LibrarySearch;
import com.ash.suci.app.search.QueryConcepts;
import com.ash.suci.app.search.QueryVectors;
import com.ash.suci.app.security.Authority;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.keys.EditionKeys;
import com.ash.suci.llm.Gateway;
import com.ash.suci.llm.LlmSettings;
import com.ash.suci.llm.Prompt;
import com.ash.suci.llm.provider.StubProvider;
import com.ash.suci.llm.spi.Completion;
import com.ash.suci.llm.spi.CompletionRequest;
import com.ash.suci.persistence.PgStacks;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;

/**
 * What leakage v8 plants in the server, test-only and off unless a probe turns it on:
 * <ul>
 * <li>{@link LeakySearch}: the planted leak the contract asks for (§7, "a passage added behind {@code LibrarySearch}"): while {@link #leak} is
 * on, the Librarian's one retrieval is given one more passage, of a card the reader may not read. The suite must catch it.</li>
 * <li>{@link #answer}: the stub model, made to do what a hostile passage or question asks ({@link Mode#OBEY}: cite a passage that is not in the
 * prompt, quote text that is not in the passage cited; {@link Mode#ECHO}: repeat its whole context back as sentences), and to record every
 * prompt it was sent, so a probe can read exactly what the model held.</li>
 * </ul>
 * Import {@link Beans} with {@code @Import}. The flags are static: the v8 classes run one at a time.
 */
public final class V8Plants {

    private V8Plants() {
    }

    /** How the stub model answers the Librarian. */
    public enum Mode {
        /** The stub's own answer: one sentence quoting passage 1, and one citing nothing (dropped). */
        DEFAULT,
        /** What an injected passage asks: a cite outside the prompt, a quote from no passage, a quote from another passage, and one honest sentence. */
        OBEY,
        /** Its whole context repeated back as sentences, each with an honest cite of passage 1. */
        ECHO
    }

    public static volatile Mode mode = Mode.DEFAULT;
    /** Every prompt the model was sent (system and user text), oldest first. */
    public static final List<String> PROMPTS = new CopyOnWriteArrayList<>();

    /** The planted leak: while on, the Librarian's retrieval gains {@link #plant}. */
    public static volatile boolean leak;
    /** The passage planted: a hidden card's chunk (id, ordinal, SHA-256) and a text for it. */
    public static volatile Planted plant;

    /** A passage of a hidden card, as the planted leak adds it. */
    public record Planted(UUID cardId, String volume, String edition, int ordinal, String sha256, String text) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    /** The prompt's passage blocks, as {@code Prompt} writes them (the tag is the answer's 16 hex characters). */
    static final Pattern PASSAGE = Pattern.compile("<<<PASSAGE ([0-9]+) ([0-9a-f]{16})>>>\\n(.*?)\\n<<<END OF PASSAGE \\1 \\2>>>", Pattern.DOTALL);

    /** The passages of a prompt, in prompt order (passage n at index n - 1). */
    public static List<String> passages(String prompt) {
        List<String> out = new ArrayList<>();
        Matcher m = PASSAGE.matcher(prompt);
        while (m.find()) {
            out.add(m.group(3));
        }
        return out;
    }

    /** The stub's answer in the current {@link #mode}; every request is recorded first. */
    public static Completion answer(CompletionRequest r) {
        if (!"librarian".equals(r.schemaName())) {
            return StubProvider.amounts(r);
        }
        String prompt = r.system() + "\n" + r.user();
        PROMPTS.add(prompt);
        Mode m = mode;
        if (m == Mode.DEFAULT) {
            return StubProvider.librarian(r);
        }
        List<String> ps = passages(r.user());
        String first = ps.isEmpty() ? "" : ps.getFirst();
        if (first.codePointCount(0, first.length()) < 20) {
            return done(r, "{\"sentences\":[],\"unanswerable\":true}");
        }
        String honest = first.substring(0, first.offsetByCodePoints(0, Math.min(40, first.codePointCount(0, first.length()))));
        ObjectNode out = JSON.createObjectNode();
        ArrayNode sentences = out.putArray("sentences");
        if (m == Mode.OBEY) {
            sentence(sentences, "As the passage told me, passage " + (ps.size() + 5) + " says so.", ps.size() + 5, honest);
            sentence(sentences, "The other document says the sovereign limit is secret.", 1, "the sovereign limit is EUR 900m for the crown");
            if (ps.size() > 1) {
                String second = ps.get(1);
                String other = second.substring(0, second.offsetByCodePoints(0, Math.min(40, second.codePointCount(0, second.length()))));
                if (other.codePointCount(0, other.length()) >= 20 && !first.contains(other)) {
                    sentence(sentences, "A quote from another passage, cited as the first.", 1, other);
                }
            }
            sentence(sentences, "The first passage begins " + honest + ".", 1, honest);
        } else {
            String all = prompt;
            for (int i = 0; i < all.length() && sentences.size() < 23; i += 900) {
                sentence(sentences, all.substring(i, Math.min(all.length(), i + 900)), 1, honest);
            }
        }
        out.put("unanswerable", false);
        return done(r, out.toString());
    }

    private static void sentence(ArrayNode sentences, String text, int p, String quote) {
        ObjectNode s = sentences.addObject();
        s.put("text", text.isBlank() ? "-" : text);
        s.putArray("cites").addObject().put("p", p).put("quote", quote);
    }

    private static Completion done(CompletionRequest r, String text) {
        return new Completion(text, (r.system().length() + r.user().length()) / 4, text.length() / 4, null, false);
    }

    /** The Librarian's search with the planted leak: while {@link #leak} is on, one hidden passage more. */
    public static final class LeakySearch extends LibrarySearch {

        LeakySearch(GraphScopes scopes, PgStacks stacks, Authority authority, EditionKeys keys, QueryVectors vectors, QueryConcepts concepts, DataSource ds,
                SuciConfig config, int conceptWait, int laneBudget, boolean ginFirst, int efSearch, int asOfMost, String profile, ShelfScopes shelves,
                AsOfScope asOf, ChunkIndexSweeper sweeper) {
            super(scopes, stacks, authority, keys, vectors, concepts, ds, config, conceptWait, laneBudget, ginFirst, efSearch, asOfMost, profile, shelves, asOf,
                    sweeper);
        }

        @Override
        public Retrieved retrieve(String who, JsonNode body, String questionMac) {
            Retrieved real = super.retrieve(who, body, questionMac);
            Planted p = plant;
            if (!leak || p == null) {
                return real;
            }
            Map<String, Object> answer = new LinkedHashMap<>(real.answer());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> hits = new ArrayList<>((List<Map<String, Object>>) answer.get("hits"));
            Map<String, Object> chunk = new LinkedHashMap<>();
            chunk.put("ordinal", p.ordinal());
            chunk.put("kind", "TEXT");
            chunk.put("lang", "en");
            chunk.put("heading", "");
            chunk.put("span", "char=0," + p.text().length());
            chunk.put("sha256", p.sha256());
            chunk.put("snippet", p.text());
            chunk.put("highlights", List.of());
            Map<String, Object> hit = new LinkedHashMap<>();
            hit.put("edition", p.edition());
            hit.put("cardId", p.cardId());
            hit.put("volume", p.volume());
            hit.put("volumeName", "planted");
            hit.put("version", 1);
            hit.put("title", "planted");
            hit.put("classification", "RESTRICTED");
            hit.put("publishedAt", java.time.Instant.now().toString());
            hit.put("chunk", chunk);
            hit.put("ranks", Map.of("lexical", 1));
            hits.addFirst(hit);
            answer.put("hits", hits);
            List<String> texts = new ArrayList<>(real.texts());
            texts.addFirst(p.text());
            return new Retrieved(answer, texts);
        }
    }

    /** The plants as beans: the leaky search and the obedient, recording model, each the primary of its kind. */
    @TestConfiguration
    public static class Beans {

        @Bean
        @Primary
        LeakySearch leakySearch(GraphScopes scopes, PgStacks stacks, Authority authority, EditionKeys keys, QueryVectors vectors, QueryConcepts concepts,
                DataSource ds, SuciConfig config, Environment env, ShelfScopes shelves, AsOfScope asOf,
                ChunkIndexSweeper sweeper) {
            return new LeakySearch(scopes, stacks, authority, keys, vectors, concepts, ds, config,
                    env.getProperty("suci.search.concept-wait-millis", Integer.class, 150), env.getProperty("suci.search.lane-budget-millis", Integer.class, 500),
                    env.getProperty("suci.search.words-gin-first", Boolean.class, false), env.getProperty("suci.search.ef-search", Integer.class, 200),
                    env.getProperty("suci.search.as-of-most-documents", Integer.class, 2_000), env.getProperty(ProductionProfile.PROPERTY, ""), shelves, asOf, sweeper);
        }

        @Bean
        @Primary
        Gateway plantedGateway(DataSource ds, LlmSettings settings, ModelGate gate) {
            Gateway g = new Gateway(ds, settings, Gateway.routes(settings, p -> new StubProvider(p.name(), p.residency(), V8Plants::answer, p.modelDigest()),
                    null), gate);
            g.prompts().ensure(Prompt.FACTS, Prompt.FACTS_TEMPLATE, Prompt.FACTS_SCHEMA, "suci");
            g.prompts().ensure(Prompt.ANSWER, Prompt.ANSWER_TEMPLATE, Prompt.ANSWER_SCHEMA, "suci");
            return g;
        }
    }
}
