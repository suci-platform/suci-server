// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier3;

import com.ash.suci.app.editions.EditionService;
import com.ash.suci.app.models.ModelRuns;
import com.ash.suci.core.keys.EditionKeys;
import com.ash.suci.dock.extract.DocumentText;
import com.ash.suci.dock.graph.EditionGraphBuilder;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.TransactionalGraphWriter;
import com.ash.suci.llm.Gateway;
import com.ash.suci.llm.LlmGateway;
import com.ash.suci.llm.LlmGateway.Status;
import com.ash.suci.llm.Prompt;
import com.ash.suci.llm.Sealer;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.persistence.PgEditions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tier 3 over one Edition, for the on-demand door and the after-publish job alike. The text is cut into passages at paragraph breaks
 * ({@code suci.llm.passage-chars} at most, {@code max-passages} of them); each passage goes through the gateway with the Edition's
 * sensitive texts (its Tier 1 identifiers and Tier 2 PERSON mentions) for redaction and, for an ENVELOPE Edition, its key's sealer.
 *
 * <p>A run stops at the first refusal that holds for the whole Edition (POLICY, OVER_BUDGET) or provider failure, and then writes nothing.
 * A run that finishes appends one new generation, never replacing rows: {@code extractions} (tier 3, kind FACT), {@code facts} (tier 3,
 * extractor the call id) and the quantities in the slice {@code urn:kg:tier3/<cardId>}. A run whose every answer was replayed from the
 * record adds nothing, since its generation is already written.
 */
public final class Tier3Runner {

    /** What a run did. {@code results} is null when there is nothing to write. */
    public record Outcome(Status status, Optional<Instant> retryAt, String reason, int generation, int passages, boolean truncated, int calls,
            int replayed, int items, int dropped, int invalid, PgDock.Results results) {
    }

    static final String SUCI = "urn:suci:vocab:", PROV = "http://www.w3.org/ns/prov#", QUDT = "http://qudt.org/schema/qudt/";
    static final String XSD = "http://www.w3.org/2001/XMLSchema#";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern SPAN = Pattern.compile("char=(\\d+),(\\d+)");

    private final Gateway gateway;
    private final PgDock dock;
    private final DocumentText texts;
    private final EditionKeys keys;
    private final Supplier<TransactionalGraphWriter> writer;
    private final CardLanguages cardLanguages;
    private final boolean detect;

    /** {@code suci.llm.language.detect}: whether a document that states no language may be found English by {@link com.ash.suci.dock.chunk.LanguageCheck}. */
    public static final String DETECT = "suci.llm.language.detect";

    /** The languages an APPROVED {@code LLM} card lists (S13): its model's name and lower-case two-letter codes. */
    public record Languages(String model, List<String> codes) {
        public Languages {
            codes = List.copyOf(codes);
        }
    }

    /** The languages of the APPROVED card for a model digest, or empty when no card limits them. */
    @FunctionalInterface
    public interface CardLanguages {
        Optional<Languages> of(String modelDigest);
    }

    /** What every language hold's sentence starts with: how the after-publish job tells it from the policy's refusal. */
    public static final String LANGUAGE_HOLD = "Tier 3 was not run on this passage: ";

    public Tier3Runner(Gateway gateway, PgDock dock, DocumentText texts, EditionKeys keys, Supplier<TransactionalGraphWriter> writer) {
        this(gateway, dock, texts, keys, writer, digest -> Optional.empty());
    }

    public Tier3Runner(Gateway gateway, PgDock dock, DocumentText texts, EditionKeys keys, Supplier<TransactionalGraphWriter> writer,
            CardLanguages cardLanguages) {
        this(gateway, dock, texts, keys, writer, cardLanguages, true);
    }

    public Tier3Runner(Gateway gateway, PgDock dock, DocumentText texts, EditionKeys keys, Supplier<TransactionalGraphWriter> writer,
            CardLanguages cardLanguages, boolean detect) {
        this.detect = detect;
        this.gateway = gateway;
        this.dock = dock;
        this.texts = texts;
        this.keys = keys;
        this.writer = writer;
        this.cardLanguages = cardLanguages;
    }

    public Gateway gateway() {
        return gateway;
    }

    /** Whether Tier 3 may run on this Edition now: its subtree's policy is on and a provider near enough is configured. */
    public boolean enabledFor(PgEditions.Card card) {
        var policy = gateway.policies().effective(card.volume());
        LlmGateway.Residency allowed = "ENVELOPE".equals(card.protection()) ? LlmGateway.Residency.LOCAL : policy.policy().maxResidency();
        return policy.enabled() && !gateway.settings().within(allowed).isEmpty();
    }

    /** Whether the after-publish job should run for this Edition. */
    public boolean queuedFor(PgEditions.Card card) {
        return enabledFor(card) && gateway.policies().effective(card.volume()).policy().queueAfterPublish();
    }

    public Outcome run(PgEditions.Card card, EditionService.Opened opened, String principal) {
        DocumentText.Read read = texts.read(opened.content(), opened.contentType());
        if (read.isSkipped()) {
            return new Outcome(Status.OK, Optional.empty(), "Tier 3 did not run: " + read.skipped() + ".", 0, 0, false, 0, 0, 0, 0, 0, null);
        }
        String text = read.text();
        Sealer sealer = "ENVELOPE".equals(card.protection()) ? Sealer.of(keys.open(card.keyId()).dataKey()) : null;
        List<String> sensitive = sensitive(card.cardId(), text);
        int generation = gateway.calls().nextGeneration(card.cardId());
        String lang = com.ash.suci.dock.chunk.Chunker.language(text);          // never guessed: unknown unless the front matter says (detection only releases the hold)
        List<int[]> passages = passages(text, gateway.settings().passageChars());
        boolean truncated = passages.size() > gateway.settings().maxPassages();
        if (truncated) {
            passages = passages.subList(0, gateway.settings().maxPassages());
        }
        List<int[]> cut = passages;
        Hold hold = languageHold(card, sealer != null, lang, () -> detectedEnglish(text, cut));
        String held = hold.sentence();
        if (held != null) {
            // before any call: a passage in a language the card does not list is never sent, never run and discarded
            return new Outcome(Status.POLICY, Optional.empty(), held, generation, passages.size(), truncated, 0, 0, 0, 0, 0, null);
        }
        List<Found> found = new ArrayList<>();
        int calls = 0, replayed = 0, dropped = 0, invalid = 0;
        boolean fresh = false;
        UUID lastCall = null;
        for (int[] p : passages) {
            String passage = text.substring(p[0], p[1]);
            if (passage.isBlank()) {
                continue;
            }
            LlmGateway.Result r = gateway.extract(new LlmGateway.Request(card.cardId(), card.volume(), principal, Prompt.FACTS, passage, Prompt.FACTS_SCHEMA,
                    sealer, sensitive, generation, lang));
            calls++;
            switch (r.status()) {
                case OK -> {
                    if (r.replayed()) {
                        replayed++;
                    } else {
                        fresh = true;
                        lastCall = r.callId();
                    }
                    JsonNode out = parse(r.outputJson());
                    dropped += out.path("dropped").asInt(0);
                    for (JsonNode item : out.path("items")) {
                        found.add(new Found(item, p[0], r.callId(), r.generation()));
                    }
                }
                case INVALID_OUTPUT -> invalid++;
                default -> {
                    return new Outcome(r.status(), r.retryAt(), r.reason(), generation, passages.size(), truncated, calls, replayed, 0, dropped, invalid, null);
                }
            }
        }
        PgDock.Results written = fresh ? results(card, found, generation, hold.detected()) : null;
        UUID ran = lastCall;
        PgDock.Results results = written == null ? null : c -> {
            written.write(c);
            ModelRuns.recordCall(c, card.cardId(), ran);
        };
        return new Outcome(Status.OK, Optional.empty(), null, generation, passages.size(), truncated, calls, replayed, found.size(), dropped, invalid, results);
    }

    private record Found(JsonNode item, int offset, UUID callId, int generation) {
    }

    /**
     * The language hold (S13, rule c): the provider this Edition's passages would go to, chosen as the gateway chooses it, and the languages of
     * its model's APPROVED card. A passage in a language the card does not list, or in no stated language (never guessed), is held with one
     * sentence; null when it may run, or when the gateway would refuse it anyway.
     */
    String languageHold(PgEditions.Card card, boolean sealed, String lang) {
        return languageHold(card, sealed, lang, () -> false).sentence();
    }

    /** A hold's sentence (null: it may run), and whether the detector released it, which the evidence records. */
    record Hold(String sentence, boolean detected) {
    }

    /**
     * As above; for a document that states no language, {@code detected} (only asked then, and only when {@code suci.llm.language.detect} is on)
     * may release the hold for a card that lists English. A stated language always wins. The gateway is still told {@code und}.
     */
    Hold languageHold(PgEditions.Card card, boolean sealed, String lang, java.util.function.BooleanSupplier detected) {
        var policy = gateway.policies().effective(card.volume());
        if (!policy.enabled()) {
            return new Hold(null, false);
        }
        LlmGateway.Residency allowed = sealed ? LlmGateway.Residency.LOCAL : policy.policy().maxResidency();
        Optional<Gateway.Route> route = gateway.routes().stream().filter(r -> r.info().residency().ordinal() <= allowed.ordinal()).findFirst();
        if (route.isEmpty()) {
            return new Hold(null, false);
        }
        Optional<Languages> limits = cardLanguages.of(route.get().info().modelDigest());
        if (limits.isEmpty() || limits.get().codes().contains(lang)) {
            return new Hold(null, false);
        }
        boolean unstated = lang == null || lang.isBlank() || lang.equals("und");
        if (unstated && detect && limits.get().codes().contains("en") && detected.getAsBoolean()) {
            return new Hold(null, true);
        }
        return new Hold(languageSentence(limits.get(), lang), false);
    }

    /** Every passage English by {@link com.ash.suci.dock.chunk.LanguageCheck}: a short one by the whole document's verdict. One that is not holds all. */
    static boolean detectedEnglish(String text, List<int[]> passages) {
        var document = com.ash.suci.dock.chunk.LanguageCheck.ofDocument(text);
        int body = com.ash.suci.dock.chunk.Chunker.bodyStart(text);     // the front matter's keys are English whatever the body's language
        for (int[] p : passages) {
            if (p[1] <= body) {
                continue;
            }
            String passage = text.substring(Math.max(p[0], body), p[1]);
            if (!passage.isBlank() && !com.ash.suci.dock.chunk.LanguageCheck.english(passage, document)) {
                return false;
            }
        }
        return true;
    }

    static String languageSentence(Languages limits, String lang) {
        List<String> names = limits.codes().stream().map(Tier3Runner::languageName).toList();
        String approved = names.size() == 1 ? names.getFirst()
                : String.join(", ", names.subList(0, names.size() - 1)) + " and " + names.getLast();
        String which = lang == null || lang.isBlank() || lang.equals("und") ? "this document does not state its language"
                : "this passage is in " + languageName(lang);
        // the card names the model folder (phi-4-mini-instruct-q4km); the sentence names the model, without its quantisation
        String model = limits.model().replaceFirst("-(q\\d\\w*|bf16|f16|f32)$", "");
        return LANGUAGE_HOLD + "the language model " + model + " is approved for " + approved + " only, and " + which + ".";
    }

    private static String languageName(String code) {
        String name = Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH);
        return name.isBlank() || name.equalsIgnoreCase(code) ? code : name;
    }

    /** The texts a provider that is not local must not see: Tier 1 identifiers and Tier 2 PERSON mentions, as the document writes them. */
    private List<String> sensitive(UUID cardId, String text) {
        List<String> out = new ArrayList<>();
        for (PgDock.Extraction e : dock.extractions(cardId)) {
            boolean id = e.tier() == 1 && "IDENTIFIER".equals(e.kind());
            boolean person = e.tier() == 2 && "ENTITY".equals(e.kind()) && e.label().toLowerCase(Locale.ROOT).startsWith("person");
            if (!id && !person) {
                continue;
            }
            Matcher m = SPAN.matcher(e.spanRef() == null ? "" : e.spanRef());
            if (m.matches()) {
                int a = Integer.parseInt(m.group(1)), b = Integer.parseInt(m.group(2));
                if (a >= 0 && b > a && b <= text.length()) {
                    out.add(text.substring(a, b));
                }
            }
        }
        return out;
    }

    /** Passages of at most {@code max} characters, cut after a blank line where one is near, then after a line break, then anywhere. */
    static List<int[]> passages(String text, int max) {
        List<int[]> out = new ArrayList<>();
        int at = 0;
        while (at < text.length()) {
            int end = Math.min(text.length(), at + max);
            if (end < text.length()) {
                int cut = text.lastIndexOf("\n\n", end);
                if (cut <= at + max / 4) {
                    cut = text.lastIndexOf('\n', end);
                }
                if (cut > at + max / 4) {
                    end = cut + 1;
                }
                if (Character.isHighSurrogate(text.charAt(end - 1))) {
                    end--;                                        // never split a character
                }
            }
            out.add(new int[] {at, end});
            at = end;
        }
        return out;
    }

    /** The rows and the slice of one new generation, written in the caller's transaction. */
    private PgDock.Results results(PgEditions.Card card, List<Found> found, int generation, boolean detected) {
        return c -> {
            int ext = next(c, "extractions", card.cardId()), fact = next(c, "facts", card.cardId());
            Term.Iri g = new Term.Iri("urn:kg:tier3/" + card.cardId());
            List<Quad> quads = new ArrayList<>();
            try (PreparedStatement pe = c.prepareStatement("INSERT INTO extractions (card_id, tier, ordinal, kind, label, value, span_ref) "
                    + "VALUES (?, 3, ?, 'FACT', ?, ?::jsonb, ?)");
                 PreparedStatement pf = c.prepareStatement("INSERT INTO facts (card_id, tier, ordinal, kind, concept_iri, op, value, value_hi, value_text, "
                         + "value_date, unit_ucum, currency, as_of, as_of_basis, span_ref, extractor) VALUES (?, 3, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                for (Found f : found) {
                    Fact x = Fact.of(f);
                    String span = "char=" + (f.offset() + f.item().path("start").asInt()) + "," + (f.offset() + f.item().path("end").asInt());
                    Map<String, Object> value = new LinkedHashMap<>();
                    value.put("text", x.text());
                    value.put("op", x.op());
                    if (x.hi() != null) {
                        value.put("textHi", x.hiText());
                    }
                    value.put("unit", x.unit());
                    value.put("currency", x.currency());
                    value.put("concept", x.concept());
                    value.put("asOf", x.asOf() == null ? null : x.asOf().toString());
                    value.put("callId", f.callId().toString());
                    if (detected) {
                        value.put("langSource", "detected");       // the hold was released by the detector, not by the front matter
                        value.put("langDetector", com.ash.suci.dock.chunk.LanguageCheck.VERSION);
                    }
                    value.put("generation", generation);
                    pe.setObject(1, card.cardId());
                    pe.setInt(2, ext++);
                    pe.setString(3, x.kind());
                    pe.setString(4, JSON.writeValueAsString(value));
                    pe.setString(5, span);
                    pe.addBatch();
                    int ord = fact++;
                    pf.setObject(1, card.cardId());
                    pf.setInt(2, ord);
                    pf.setString(3, x.kind());
                    pf.setString(4, x.conceptIri());
                    pf.setString(5, x.op());
                    pf.setBigDecimal(6, x.value());
                    pf.setBigDecimal(7, x.hi());
                    pf.setString(8, x.text());
                    pf.setObject(9, x.date());
                    pf.setString(10, x.unit());
                    pf.setString(11, x.currency());
                    pf.setObject(12, x.asOf());
                    pf.setString(13, x.asOf() == null ? null : "DOCUMENT");
                    pf.setString(14, span);
                    pf.setString(15, f.callId().toString());
                    pf.addBatch();
                    Term.Iri q = new Term.Iri(card.editionGraphUri() + "#t3-" + generation + "-" + ord);
                    quads.add(new Quad(g, q, new Term.Iri(EditionGraphBuilder.RDF_TYPE), new Term.Iri(SUCI + "Quantity")));
                    quads.add(new Quad(g, q, new Term.Iri(SUCI + "kind"), Term.Literal.of(x.kind())));
                    quads.add(new Quad(g, q, new Term.Iri(SUCI + "valueText"), Term.Literal.of(x.text())));
                    if (x.value() != null) {
                        quads.add(new Quad(g, q, new Term.Iri(QUDT + "numericValue"), new Term.Literal(x.value().toPlainString(), new Term.Iri(XSD + "decimal"), null)));
                    }
                    quads.add(new Quad(g, q, new Term.Iri(SUCI + "op"), Term.Literal.of(x.op())));
                    if (x.unit() != null) {
                        quads.add(new Quad(g, q, new Term.Iri(SUCI + "unitUcum"), Term.Literal.of(x.unit())));
                    }
                    if (x.currency() != null) {
                        quads.add(new Quad(g, q, new Term.Iri(SUCI + "currency"), Term.Literal.of(x.currency())));
                    }
                    quads.add(new Quad(g, q, new Term.Iri(SUCI + "span"), Term.Literal.of(span)));
                    quads.add(new Quad(g, q, new Term.Iri(SUCI + "generation"), new Term.Literal(String.valueOf(generation), new Term.Iri(XSD + "integer"), null)));
                    quads.add(new Quad(g, q, new Term.Iri(PROV + "wasGeneratedBy"), new Term.Iri("urn:suci:llm-call:" + f.callId())));
                }
                pe.executeBatch();
                pf.executeBatch();
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
            if (quads.isEmpty()) {
                return;
            }
            List<Quad> sorted = EditionGraphBuilder.sorted(quads);
            List<String> bad = Tier3Shape.violations(sorted);
            if (!bad.isEmpty()) {
                throw new IllegalStateException("The Tier 3 quantities do not conform to suci:Tier3QuantityShape: " + bad.getFirst());
            }
            GraphChange change = exists(c, g.value()) ? new GraphChange.AddQuads("tier3:" + card.cardId() + ":" + generation, sorted)
                    : new GraphChange.CreateGraph("tier3:" + card.cardId(), g, GraphTier.DOMAIN, sorted);
            writer.get().apply(c, List.of(change));
        };
    }

    private static int next(Connection c, String table, UUID card) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE(max(ordinal), -1) + 1 FROM " + table + " WHERE card_id = ? AND tier = 3")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static boolean exists(Connection c, String iri) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM rdf_graphs WHERE iri = ? AND dropped_at IS NULL")) {
            ps.setString(1, iri);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** One grounded item as a facts row: a number only when the text reads as one, never converted; a unit or a currency, never both. */
    record Fact(String kind, String text, BigDecimal value, String hiText, BigDecimal hi, String op, String unit, String currency, String concept,
            String conceptIri, LocalDate date, LocalDate asOf) {

        static Fact of(Found f) {
            JsonNode i = f.item();
            String kind = i.path("kind").asText();
            String text = i.path("value").asText();
            String op = i.path("op").isTextual() ? i.get("op").asText() : "=";
            String hiText = i.path("valueHi").isTextual() ? i.get("valueHi").asText() : null;
            BigDecimal hi = hiText == null ? null : number(hiText);
            if (!"between".equals(op) || hi == null) {
                hi = null;
                hiText = null;
                if ("between".equals(op)) {
                    op = "=";                                     // a range without its upper end is kept as what it says it is at least
                }
            }
            String currency = i.path("currency").isTextual() ? i.get("currency").asText() : null;
            String unit = currency == null && i.path("unit").isTextual() ? i.get("unit").asText() : null;
            String concept = i.path("concept").isTextual() ? i.get("concept").asText() : null;
            String conceptIri = concept != null && concept.matches("(https?|urn):[^\\s<>\"]+") ? concept : null;
            LocalDate date = "DATE".equals(kind) ? date(text) : null;
            LocalDate asOf = i.path("asOf").isTextual() ? date(i.get("asOf").asText()) : null;
            return new Fact(kind, text, "DATE".equals(kind) ? null : number(text), hiText, hi, op, unit, currency, concept, conceptIri, date, asOf);
        }

        static BigDecimal number(String text) {
            String t = text.strip().replaceAll("(?<=\\d)[,\u00a0\u202f ](?=\\d{3}(\\D|$))", "").replace("%", "").strip();
            if (!t.matches("[-+]?[0-9]+(\\.[0-9]+)?")) {
                return null;
            }
            try {
                return new BigDecimal(t);
            } catch (NumberFormatException e) {
                return null;
            }
        }

        static LocalDate date(String text) {
            try {
                return text.matches("\\d{4}-\\d{2}-\\d{2}") ? LocalDate.parse(text) : null;
            } catch (RuntimeException e) {
                return null;
            }
        }
    }

    private static JsonNode parse(String json) {
        try {
            return JSON.readTree(json == null ? "{}" : json);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("the gateway's output is JSON", e);
        }
    }
}
