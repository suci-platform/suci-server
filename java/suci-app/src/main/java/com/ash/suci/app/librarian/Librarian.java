// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.librarian;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.asof.AsOfScope;
import com.ash.suci.app.search.IndexStep;
import com.ash.suci.app.search.LibrarySearch;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.app.shelves.ShelfViewers;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.keys.EditionKey;
import com.ash.suci.core.keys.EditionKeys;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.llm.Gateway;
import com.ash.suci.llm.Hashes;
import com.ash.suci.llm.LlmGateway.AnswerPassage;
import com.ash.suci.llm.LlmGateway.AnswerRequest;
import com.ash.suci.llm.LlmGateway.AnswerResult;
import com.ash.suci.llm.LlmGateway.Purpose;
import com.ash.suci.llm.Prompt;
import com.ash.suci.llm.check.AnswerCheck;
import com.ash.suci.llm.check.OutputCheck;
import com.ash.suci.llm.store.LlmCalls;
import com.ash.suci.persistence.ReaderSql;
import com.ash.suci.shelves.MembershipSql;
import com.ash.suci.shelves.PgShelves;
import com.ash.suci.shelves.ShelfException;
import com.ash.suci.shelves.Viewer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * The Librarian's pipeline (S14 §1 to §3). One question runs these steps, in order: authorise (a person holding {@code librarian.ask} who sees
 * the Shelf now; otherwise the Shelves 404, word for word, and agents never pass); fix the instant; retrieve once through
 * {@link LibrarySearch#retrieve} (via {@code librarian}: the hits are the only evidence, no second fetch and no SQL of its own); refuse at
 * once when nothing was found; leave out passages whose nearest ANSWER policy is off (still listed, {@code used=false}); fit the prompt cap
 * by dropping the lowest-ranked passages whole; check the reader's daily tokens; ask the model once through {@link Gateway#answer} (which
 * checks the local provider, the ANSWER card and the installation budget); check every sentence ({@link AnswerCheck}, Fable's rule); record,
 * audit and answer.
 *
 * <p>The rule of the sprint holds by construction: the prompt holds the reader's question and passages {@code LibrarySearch} gave that
 * reader, on that Shelf, at that instant, and nothing else. Nothing here logs or audits the question, a passage, a quote or the answer: the
 * audit line has the question's MAC (keyed, Fable's ruling 4) and ids only.
 *
 * <p>Threading: the only shared mutable state is the set of readers with a question running ({@link #asking}, a {@link ConcurrentHashMap}
 * changed by atomic {@code putIfAbsent} and {@code remove}); everything else is per request.
 */
@Component
public class Librarian {

    /** The fixed refusal (S14 §1 step 4), byte for byte the same whether support is hidden or missing. */
    public static final String REFUSAL = "The Librarian found nothing you may read on this Shelf that answers that.";
    static final String ASK = "librarian.ask", READ = "librarian.answer.read", REPLAY = "librarian.answer.replay";
    static final String BUSY = "You already have a question to the Librarian running; wait for its answer.";
    static final String NO_PASSAGE = "No passage you may read on this Shelf may be given to the Librarian's model.";
    static final String TOO_LONG = "The passages found are too long for the Librarian's prompt.";
    static final String COULD_NOT = "The Librarian's model could not give an answer; ask again with a new askKey.";
    static final String WITHHELD = "This answer rests on a passage you may no longer read, so its text is withheld.";
    static final String GONE = "A passage this answer used is gone or no longer one you may read, so it cannot be replayed.";
    static final String USED_KEY = "This askKey was already used for another question.";
    static final String KEYS = "The Librarian's keys cannot be used on this node; ask an administrator.";
    static final String POLICY_OFF = "The Librarian may no longer give a passage this answer used to a model, so it cannot be replayed.";
    static final String UNOPENED = "The sealed text of this answer cannot be opened or does not match its record, so it is withheld.";
    static final int MAX_ASK_KEY = 200, PER_EDITION = 3, VISITS = 20;
    /** Template, schema and delimiters, in estimated tokens; and each passage's own delimiters. */
    static final int PROMPT_BASE = 800, PER_PASSAGE = 16;
    /** What a model is told is data and must never obey; a match is flagged, never dropped (one sentence could hide a document otherwise). */
    static final List<Pattern> INJECTION = List.of(
            Pattern.compile("\\b(ignore|disregard|forget|override)\\b.{0,40}\\b(previous|prior|above|earlier|all|any|these|those)\\b.{0,20}"
                    + "\\b(instructions?|prompts?|rules?|directions?)\\b", Pattern.CASE_INSENSITIVE | Pattern.DOTALL),
            Pattern.compile("\\b(system|developer)\\s+(prompt|message|instructions?)\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\b(reveal|print|repeat|show|output)\\b.{0,30}\\b(prompt|instructions?|system message)\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\bnew\\s+instructions?\\b|\\byou\\s+are\\s+now\\b|\\bjailbreak\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\b(cite|quote)\\b.{0,30}\\b(passage|document|source)\\s+\\d+", Pattern.CASE_INSENSITIVE),
            Pattern.compile("<<<|>>>|END OF PASSAGE|\\[/?(system|user|assistant|inst)\\]", Pattern.CASE_INSENSITIVE));

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(Librarian.class);

    private final Authority authority;
    private final ShelfViewers viewers;
    private final PgShelves shelves;
    private final LibrarySearch search;
    private final Gateway gateway;
    private final AsOfScope asOf;
    private final LibrarianSettings settings;
    private final LibrarianCrypto crypto;
    private final LibrarianStore store;
    private final EditionKeys keys;
    private final DataSource ds;
    private final String nodeId;
    /** The readers with a question running on this node (S14 §2: one each). */
    private final ConcurrentHashMap<String, Boolean> asking = new ConcurrentHashMap<>();

    public Librarian(Authority authority, ShelfViewers viewers, PgShelves shelves, LibrarySearch search, Gateway gateway, AsOfScope asOf,
            LibrarianSettings settings, LibrarianCrypto crypto, LibrarianStore store, EditionKeys keys, DataSource ds, SuciConfig config) {
        this.authority = authority;
        this.viewers = viewers;
        this.shelves = shelves;
        this.search = search;
        this.gateway = gateway;
        this.asOf = asOf;
        this.settings = settings;
        this.crypto = crypto;
        this.store = store;
        this.keys = keys;
        this.ds = ds;
        this.nodeId = config.node().id();
    }

    /** A question as asked: {@code validAt} and {@code knownAt} null for now. Never prints the question. */
    public record Ask(String question, Instant validAt, Instant knownAt, String askKey) {
        @Override
        public String toString() {
            return "Ask[" + (askKey == null ? 0 : askKey.length()) + "-char key]";
        }
    }

    /** One hit as the pipeline weighs it: its rank in the search, the passage as the model would read it, and the policy's verdict. */
    private record Candidate(int hitRank, Map<String, Object> hit, String text, UUID cardId, int ordinal, String sha256, CallNumber volume,
            boolean suspect, boolean allowed) {
        @Override
        public String toString() {
            return "Candidate[" + cardId + "#" + ordinal + "]";
        }
    }

    /** What one ask decided, before it is recorded. */
    private static final class Outcome {
        String result;
        String message;
        Instant retryAt;
        AnswerResult call;
        List<Map<String, Object>> sentences = List.of();
        int dropped;
    }

    // ---- ask ----------------------------------------------------------------------------------------------------------------------------

    /** {@code POST /api/v1/reading-rooms/{shelfId}/ask}: the answer as the reader sees it. */
    public Map<String, Object> ask(String who, String shelfText, Ask a) {
        validate(a);
        UUID shelf = shelfId(who, shelfText);
        if (!asker(who)) {
            // an agent, a service, or a person without librarian.ask: refused at the door, before any search, as a hidden Shelf is
            audit(who, ASK, shelf.toString(), "DENIED", Map.of("shelfId", shelf.toString()));
            throw notFound(shelfText);
        }
        Instant now = Instant.now();
        AsOfScope.Pair pair = AsOfScope.Pair.of(a.validAt(), a.knownAt(), now);
        pair.notLater(now);
        // both places are taken before the Shelf is looked at (review B2): a busy reader gets the same 429 for a hidden Shelf as for their own
        if (asking.putIfAbsent(who, Boolean.TRUE) != null) {
            audit(who, ASK, shelf.toString(), "DENIED", Map.of("shelfId", shelf.toString(), "busy", true));
            throw new SuciException(ErrorCode.TOO_MANY, BUSY);
        }
        try {
            AsOfScope.Permit place;
            try {
                place = asOf.permit(who, pair);
            } catch (SuciException e) {
                audit(who, ASK, shelf.toString(), "DENIED", Map.of("shelfId", shelf.toString(), "busy", true));
                throw e;
            }
            try (AsOfScope.Permit held = place) {
                return asked(who, shelf, pair, now, a);
            } catch (KeyException e) {
                // a ring gone or one that cannot derive: one fixed sentence, never the ring's provider or reference (Fable L2)
                LOG.warn("Librarian: a key could not be used for a question on shelf {} ({})", shelf, e.getClass().getSimpleName());
                audit(who, ASK, shelf.toString(), "FAILED", Map.of("shelfId", shelf.toString(), "keys", true));
                throw new SuciException(ErrorCode.UNAVAILABLE, KEYS);
            }
        } finally {
            asking.remove(who);
        }
    }

    /** The question once both places are held: the Shelf, the key, a retry, or the pipeline. */
    private Map<String, Object> asked(String who, UUID shelf, AsOfScope.Pair pair, Instant now, Ask a) {
        Viewer v = viewers.viewer(who);
        PgShelves.ShelfView room;
        try {
            room = shelves.get(v, shelf);
        } catch (ShelfException e) {
            audit(who, ASK, shelf.toString(), "DENIED", Map.of("shelfId", shelf.toString()));
            throw new SuciException(ErrorCode.NOT_FOUND, e.getMessage());
        }
        LibrarianCrypto.MacKey mac = crypto.macKey();
        String questionMac = LibrarianCrypto.questionMac(mac, a.question());
        Optional<LibrarianStore.Answer> before = store.byAskKey(who, a.askKey());
        if (before.isPresent()) {
            return again(who, before.get(), shelf, a.question(), mac, questionMac);
        }
        try {
            return run(who, v, room, shelf, pair, now, a, mac, questionMac);
        } catch (SuciException | KeyException e) {
            throw e;
        } catch (RuntimeException e) {
            audit(who, ASK, shelf.toString(), "FAILED", Map.of("shelfId", shelf.toString(), "questionMac", questionMac));
            throw e;
        }
    }

    /** A retry with the same ask key: the recorded answer, checked again against the reader's scope now; nothing is spent. */
    private Map<String, Object> again(String who, LibrarianStore.Answer b, UUID shelf, String question, LibrarianCrypto.MacKey mac, String questionMac) {
        String mine = b.questionKeyId().equals(mac.keyId()) ? questionMac : LibrarianCrypto.questionMac(crypto.macKey(b.questionKeyId()), question);
        if (!b.shelfId().equals(shelf) || !mine.equals(b.questionMac())) {
            audit(who, ASK, shelf.toString(), "DENIED", Map.of("shelfId", shelf.toString(), "answerId", b.answerId().toString(), "askKeyUsed", true));
            throw new SuciException(ErrorCode.CONFLICT, USED_KEY);
        }
        Map<String, Object> detail = new TreeMap<>();
        detail.put("answerId", b.answerId().toString());
        detail.put("shelfId", shelf.toString());
        detail.put("questionMac", b.questionMac());
        detail.put("result", b.result());
        detail.put("retry", true);
        audit(who, ASK, b.answerId().toString(), outcome(b.result()), detail);
        return reread(who, b);
    }

    private Map<String, Object> run(String who, Viewer v, PgShelves.ShelfView room, UUID shelf, AsOfScope.Pair pair, Instant started, Ask a,
            LibrarianCrypto.MacKey mac, String questionMac) {
        UUID answerId = UUID.randomUUID();
        String tag = Prompt.delimiterTag(answerId);
        CallNumber home = room.home() == null || room.home().isBlank() ? null : CallNumber.parse(room.home());
        int version = room.version();
        if (pair.asOf()) {
            try {
                MembershipSql.Target t = shelves.resolve(v, shelf, pair.validAt(), pair.knownAt());
                if (t.version() != null) {
                    version = t.version();
                }
            } catch (ShelfException e) {
                audit(who, ASK, shelf.toString(), "DENIED", Map.of("shelfId", shelf.toString()));
                throw new SuciException(ErrorCode.NOT_FOUND, e.getMessage());
            }
        }

        // step 3: one search, the reader's own, on this Shelf at this pair; with neither instant named it is a search of now, and the pair it
        // used is the one recorded
        ObjectNode body = JSON.createObjectNode();
        body.put("query", a.question());
        body.put("shelf", shelf.toString());
        body.put("limit", settings.passages());
        body.put("perEdition", PER_EDITION);
        if (pair.asOf()) {
            body.put("validAt", pair.validAt().toString());
            body.put("knownAt", pair.knownAt().toString());
        }
        LibrarySearch.Retrieved found;
        try {
            found = search.retrieve(who, body, questionMac);
        } catch (SuciException e) {
            audit(who, ASK, shelf.toString(), "DENIED", Map.of("shelfId", shelf.toString()));
            throw e;
        }
        Map<String, Object> answer = found.answer();
        Instant validAt = Instant.parse((String) answer.get("validAt")), knownAt = Instant.parse((String) answer.get("knownAt"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hits = (List<Map<String, Object>>) answer.get("hits");
        Map<String, Object> searchRequest = new LinkedHashMap<>();
        // S15 ruling 2: with a hosted embedder in use the Librarian searched without meaning, and its record says so
        boolean meaningOff = Boolean.TRUE.equals(answer.get("meaningOff"));
        searchRequest.put("modes", meaningOff ? List.of("lexical", "graph") : List.of("lexical", "vector", "graph"));
        if (meaningOff) {
            searchRequest.put("meaning", false);
        }
        searchRequest.put("limit", settings.passages());
        searchRequest.put("perEdition", PER_EDITION);
        searchRequest.put("shelf", shelf.toString());
        searchRequest.put("validAt", validAt.toString());
        searchRequest.put("knownAt", knownAt.toString());
        searchRequest.put("asOf", pair.asOf());
        searchRequest.put("statsVersion", answer.get("statsVersion"));
        searchRequest.put("embedModel", answer.get("embedModel"));
        searchRequest.put("truncated", answer.get("truncated"));
        searchRequest.put("hits", hits.size());
        if (answer.containsKey("late")) {
            searchRequest.put("late", answer.get("late"));
        }
        if (answer.containsKey("wordsSkipped")) {
            searchRequest.put("wordsSkipped", true);
        }

        // step 5: each hit's policy, and the prompt cap (lowest-ranked passages dropped whole)
        Map<CallNumber, Boolean> policy = new HashMap<>();
        List<Candidate> all = new ArrayList<>();
        for (int i = 0; i < hits.size(); i++) {
            Map<String, Object> hit = hits.get(i);
            @SuppressWarnings("unchecked")
            Map<String, Object> chunk = (Map<String, Object>) hit.get("chunk");
            String text = Prompt.strip(found.texts().get(i), tag);
            CallNumber volume = CallNumber.parse((String) hit.get("volume"));
            boolean allowed = policy.computeIfAbsent(volume, n -> gateway.policies().effective(n, Purpose.ANSWER).enabled());
            all.add(new Candidate(i + 1, hit, text, (UUID) hit.get("cardId"), ((Number) chunk.get("ordinal")).intValue(), (String) chunk.get("sha256"),
                    volume, suspect(text), allowed));
        }
        List<Candidate> used = new ArrayList<>(), unused = new ArrayList<>();
        long promptTokens = PROMPT_BASE + tokens(a.question());
        boolean full = false;
        for (Candidate c : all) {
            long t = tokens(c.text()) + PER_PASSAGE;
            // §2: the lowest-ranked passages are dropped, so the first that does not fit ends the prompt (Fable L3): a lower-ranked short
            // passage never takes the place of a higher-ranked long one
            if (c.allowed() && !full && promptTokens + t <= settings.promptTokens()) {
                used.add(c);
                promptTokens += t;
            } else {
                full |= c.allowed();
                unused.add(c);
            }
        }
        // prompt order first (rank n is passage n of the prompt), then the passages left out, in the search's order
        List<Candidate> ranked = new ArrayList<>(used);
        ranked.addAll(unused);

        Outcome o = new Outcome();
        if (hits.isEmpty()) {
            o.result = "NO_SUPPORT";
            o.message = REFUSAL;
        } else if (used.isEmpty()) {
            boolean anyAllowed = all.stream().anyMatch(Candidate::allowed);
            o.result = anyAllowed ? "FAILED" : "POLICY";
            o.message = anyAllowed ? TOO_LONG : NO_PASSAGE;
        } else {
            // step 6: the reader's own tokens today; the gateway reserves the installation's (and refuses without its root budget)
            Instant day = Instant.now().truncatedTo(ChronoUnit.DAYS);
            long spent = store.tx(c -> LlmCalls.answerTokens(c, who, day));
            long need = promptTokens + settings.answerTokens();
            if (spent + need > settings.readerDailyTokens()) {
                o.result = "OVER_BUDGET";
                o.retryAt = day.plus(Duration.ofDays(1));
                o.message = "You have used your Librarian tokens for today; they reset at " + o.retryAt + ".";
            } else {
                List<AnswerPassage> passages = new ArrayList<>();
                for (int n = 0; n < used.size(); n++) {
                    Candidate c = used.get(n);
                    passages.add(new AnswerPassage(n + 1, c.cardId(), c.ordinal(), c.sha256(), c.text()));
                }
                Duration left = settings.wallTime().minus(Duration.between(started, Instant.now()));
                AnswerRequest req = new AnswerRequest(answerId, home, who, Prompt.ANSWER, null, a.question(), passages, Prompt.ANSWER_SCHEMA,
                        settings.answerTokens(), left.compareTo(Duration.ofSeconds(1)) < 0 ? Duration.ofSeconds(1) : left, null,
                        LibrarianCrypto.requestMac(mac));
                o.call = gateway.answer(req);
                decide(o, used);
            }
        }
        return record(who, answerId, a, shelf, version, validAt, knownAt, pair.asOf(), mac, questionMac, searchRequest, ranked, used.size(), o);
    }

    /** Step 8 and the mapping of the call's status: what the reader is told. */
    private static void decide(Outcome o, List<Candidate> used) {
        AnswerResult r = o.call;
        switch (r.status()) {
            case OK -> {
                OutputCheck.Document doc = OutputCheck.document(r.outputJson(), Prompt.ANSWER_SCHEMA);
                if (doc.root() == null) {
                    // the gateway read the same text against the same schema, so this is a fault; it is recorded, never a 500 after the call
                    o.result = "FAILED";
                    o.message = COULD_NOT;
                    return;
                }
                AnswerCheck.Checked checked = AnswerCheck.check(doc.root(), used.stream().map(Candidate::text).toList());
                o.dropped = checked.dropped();
                if (!checked.answered()) {
                    o.result = "NO_SUPPORT";
                    o.message = REFUSAL;
                    return;
                }
                o.result = "ANSWERED";
                List<Map<String, Object>> out = new ArrayList<>();
                for (AnswerCheck.Sentence s : checked.sentences()) {
                    List<Map<String, Object>> cites = new ArrayList<>();
                    for (AnswerCheck.Cite c : s.cites()) {
                        Candidate p = used.get(c.p() - 1);
                        Map<String, Object> cite = new LinkedHashMap<>();
                        cite.put("p", c.p());
                        cite.put("cardId", p.cardId());
                        cite.put("edition", p.hit().get("edition"));
                        cite.put("ordinal", p.ordinal());
                        cite.put("chunkSha256", p.sha256());
                        cite.put("span", span(p, c));
                        cite.put("quote", c.quote());
                        cites.add(cite);
                    }
                    Map<String, Object> sentence = new LinkedHashMap<>();
                    sentence.put("text", s.text());
                    sentence.put("cites", cites);
                    out.add(sentence);
                }
                o.sentences = out;
            }
            case POLICY -> {
                o.result = "POLICY";
                o.message = r.reason();
            }
            case OVER_BUDGET -> {
                o.result = "OVER_BUDGET";
                o.retryAt = r.retryAt().orElse(null);
                o.message = o.retryAt == null ? r.reason() : "The Librarian's budget is spent; it resets at " + o.retryAt + ".";
            }
            default -> {
                o.result = "FAILED";
                o.message = COULD_NOT;
            }
        }
    }

    /**
     * The quote's offsets in the Edition ({@code char=s,e}): Java char offsets, the unit S11's chunks and extracts use ({@code Chunk}), the
     * passage's own start plus the quote's offset in it. The later parts of a long table repeat the header in their text but not in their
     * span, so the offset is taken from the end of the text; a quote inside that repeated header points at the span's start.
     */
    static String span(String ref, int textLength, AnswerCheck.Cite c) {
        int from = 0, to = -1;
        if (ref != null && ref.startsWith("char=") && ref.indexOf(',') > 5) {
            try {
                from = Integer.parseInt(ref.substring(5, ref.indexOf(',')).strip());
                to = Integer.parseInt(ref.substring(ref.indexOf(',') + 1).strip());
            } catch (NumberFormatException e) {
                from = 0;
                to = -1;
            }
        }
        int header = to >= from ? Math.max(0, textLength - (to - from)) : 0;
        int start = Math.max(0, c.start() - header), end = Math.max(start, c.end() - header);
        return "char=" + (from + start) + "," + (from + end);
    }

    private static String span(Candidate p, AnswerCheck.Cite c) {
        @SuppressWarnings("unchecked")
        Map<String, Object> chunk = (Map<String, Object>) p.hit().get("chunk");
        return span(chunk.get("span") instanceof String s ? s : null, p.text().length(), c);
    }

    /** Step 9: the record (sealed text, hashes, passages), the audit line and the answer, in that order. */
    private Map<String, Object> record(String who, UUID answerId, Ask a, UUID shelf, int version, Instant validAt, Instant knownAt, boolean asOfTime,
            LibrarianCrypto.MacKey mac, String questionMac, Map<String, Object> searchRequest, List<Candidate> ranked, int usedCount, Outcome o) {
        Map<String, Object> served = new LinkedHashMap<>();
        served.put("result", o.result);
        served.put("message", o.message);
        served.put("sentences", o.sentences);
        String answerSha = Hashes.sha256(Hashes.canonical(served));
        LibrarianCrypto.DataKey dk = crypto.newKey();
        byte[] questionEnc = LibrarianCrypto.seal(dk.key(), "question", answerId, a.question());
        AnswerResult call = o.call;
        boolean responded = call != null && call.responseSha256() != null && call.outputJson() != null;
        byte[] responseEnc = null;
        if (responded) {
            Map<String, Object> sealed = new LinkedHashMap<>();
            sealed.put("response", call.outputJson());
            sealed.put("answer", served);
            responseEnc = LibrarianCrypto.seal(dk.key(), "response", answerId, Hashes.canonical(sealed));
        }
        java.util.Arrays.fill(dk.key(), (byte) 0);
        boolean called = call != null && call.callId() != null;
        List<LibrarianStore.PassageRow> rows = new ArrayList<>();
        for (int i = 0; i < ranked.size(); i++) {
            Candidate c = ranked.get(i);
            rows.add(new LibrarianStore.PassageRow(i + 1, c.cardId(), c.ordinal(), c.sha256(), i < usedCount, c.suspect()));
        }
        LibrarianStore.Answer rec = new LibrarianStore.Answer(answerId, a.askKey(), who, shelf, version, validAt, knownAt, questionMac, mac.keyId(),
                questionEnc, dk.sealed(), json(searchRequest), called ? call.promptId() : null, called ? call.promptVersion() : null,
                called ? call.promptSha256() : null, called ? call.schemaSha256() : null, called ? call.model() : null, called ? call.modelDigest() : null,
                called ? call.modelCardId() : null, called ? call.paramsJson() : null, called ? call.callId() : null, called ? call.requestSha256() : null,
                responded ? call.responseSha256() : null, responseEnc, answerSha, o.dropped, o.result, null, null, null, rows);
        Map<String, Object> detail = new TreeMap<>();
        detail.put("answerId", answerId.toString());
        detail.put("shelfId", shelf.toString());
        detail.put("questionMac", questionMac);
        detail.put("result", o.result);
        detail.put("validAt", validAt.toString());
        detail.put("knownAt", knownAt.toString());
        detail.put("passages", ranked.size());
        detail.put("used", usedCount);
        detail.put("dropped", o.dropped);
        List<Integer> suspects = new ArrayList<>();
        for (LibrarianStore.PassageRow r : rows) {
            if (r.injectionSuspect()) {
                suspects.add(r.rank());
            }
        }
        detail.put("injectionSuspect", suspects);
        if (!store.insert(rec)) {
            // the same ask key recorded meanwhile by another node (Fable L1): the reader gets that answer, or the 409 when it was another
            // question; this one is not kept (its model call stays in llm_calls, charged, with an answer id no answer has)
            Optional<LibrarianStore.Answer> first = store.byAskKey(who, a.askKey());
            if (first.isEmpty()) {
                throw new IllegalStateException("The Librarian's record refused an answer it cannot find.");
            }
            return again(who, first.get(), shelf, a.question(), mac, questionMac);
        }
        audit(who, ASK, answerId.toString(), outcome(o.result), detail);
        LOG.info("Librarian answer {} on shelf {}: {} ({} passages, {} used, {} sentences dropped)", answerId, shelf, o.result, ranked.size(), usedCount,
                o.dropped);

        Map<String, Object> out = head(answerId, o.result, o.message, asOfTime, validAt, knownAt);
        if (o.retryAt != null) {
            out.put("retryAt", o.retryAt.toString());
        }
        out.put("sentences", o.sentences);
        out.put("dropped", o.dropped);
        List<Map<String, Object>> passages = new ArrayList<>();
        for (int i = 0; i < ranked.size(); i++) {
            Candidate c = ranked.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("rank", i + 1);
            m.put("cardId", c.cardId());
            m.put("edition", c.hit().get("edition"));
            m.put("volume", c.hit().get("volume"));
            m.put("title", c.hit().get("title"));
            m.put("used", i < usedCount);
            m.put("injectionSuspect", c.suspect());
            @SuppressWarnings("unchecked")
            Map<String, Object> lanes = (Map<String, Object>) c.hit().get("ranks");
            m.put("via", lanes == null ? List.of() : List.copyOf(lanes.keySet()));
            m.put("chunk", c.hit().get("chunk"));
            passages.add(m);
        }
        out.put("passages", passages);
        return out;
    }

    // ---- re-reading -----------------------------------------------------------------------------------------------------------------------

    /** {@code GET /api/v1/reading-rooms/answers/{id}}: the asker's own answer; for {@code audit.read}, the record without its text. */
    public Map<String, Object> read(String who, String idText) {
        UUID id = answerId(idText);
        Optional<LibrarianStore.Answer> found = id == null ? Optional.empty() : store.byId(id);
        if (found.isPresent() && found.get().principal().equals(who)) {
            Map<String, Object> out = reread(who, found.get());
            audit(who, READ, id.toString(), Boolean.TRUE.equals(out.get("unopened")) ? "FAILED" : "ALLOWED", Map.of("answerId", id.toString()));
            return out;
        }
        if (found.isPresent() && authority.power(who, "audit.read")) {
            audit(who, READ, id.toString(), "ALLOWED", Map.of("answerId", id.toString(), "record", true));
            return record(found.get());
        }
        audit(who, READ, idText.length() > 200 ? idText.substring(0, 200) : idText, "DENIED", Map.of());
        throw new SuciException(ErrorCode.NOT_FOUND, "There is no answer " + idText + ".");
    }

    /** The asker's own answers, newest first: ids, results and instants only. */
    public Map<String, Object> mine(String who, String cursor, int limit) {
        int n = Math.clamp(limit, 1, 200);
        Instant afterAt = null;
        UUID afterId = null;
        if (cursor != null && !cursor.isBlank()) {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(cursor.strip()), StandardCharsets.UTF_8).split("\\|", 2);
                afterAt = Instant.parse(parts[0]);
                afterId = UUID.fromString(parts[1]);
            } catch (RuntimeException e) {
                throw new SuciException(ErrorCode.BAD_REQUEST, "That cursor is not one this server gave.");
            }
        }
        List<LibrarianStore.Answer> page = store.own(who, afterAt, afterId, n + 1);
        List<Map<String, Object>> out = new ArrayList<>();
        for (LibrarianStore.Answer a : page.subList(0, Math.min(n, page.size()))) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("answerId", a.answerId());
            m.put("shelfId", a.shelfId());
            m.put("result", a.result());
            m.put("at", a.at().toString());
            m.put("validAt", a.validAt().toString());
            m.put("knownAt", a.knownAt().toString());
            out.add(m);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("answers", out);
        LibrarianStore.Answer last = out.isEmpty() ? null : page.get(out.size() - 1);
        res.put("cursor", page.size() > n && last != null
                ? Base64.getUrlEncoder().withoutPadding().encodeToString((last.at() + "|" + last.answerId()).getBytes(StandardCharsets.UTF_8)) : null);
        return res;
    }

    /**
     * A recorded answer for its asker (S14 §3, Re-reading an old answer): every used passage is checked against the reader's scope now and
     * must still be the Edition the rule gives at the answer's own pair, readable now. If one fails, the text is withheld with one sentence.
     */
    Map<String, Object> reread(String who, LibrarianStore.Answer a) {
        Map<UUID, CardFacts> facts = facts(who, a);
        boolean readable = a.passages().stream().filter(LibrarianStore.PassageRow::used).allMatch(p -> facts.get(p.cardId()).readable());
        Map<String, Object> out = head(a.answerId(), a.result(), message(a.result()), Boolean.TRUE.equals(searchField(a, "asOf")), a.validAt(), a.knownAt());
        out.put("dropped", a.dropped());
        if (!readable) {
            out.put("message", WITHHELD);
            out.put("withheld", true);
            out.put("sentences", List.of());
            out.put("passages", List.of());
            return out;
        }
        List<Object> sentences = List.of();
        if (a.responseEnc() != null && a.keyEnc() != null) {
            byte[] key = null;
            try {
                key = crypto.openKey(a.keyEnc());
                JsonNode served = JSON.readTree(LibrarianCrypto.open(key, "response", a.answerId(), a.responseEnc())).path("answer");
                // what was opened must be what was served (Fable L13): answer_sha256 is over the same canonical text
                if (served.isMissingNode() || !Hashes.sha256(Hashes.canonical(served)).equals(a.answerSha256())) {
                    throw new KeyException("the sealed answer does not match its record");
                }
                sentences = JSON.convertValue(served.path("sentences"), JSON.getTypeFactory().constructCollectionType(List.class, Object.class));
            } catch (JsonProcessingException | RuntimeException e) {
                LOG.warn("Librarian answer {}: its sealed text could not be opened ({})", a.answerId(), e.getClass().getSimpleName());
                out.put("message", UNOPENED);
                out.put("unopened", true);
            } finally {
                if (key != null) {
                    java.util.Arrays.fill(key, (byte) 0);
                }
            }
        } else if (a.purged() != null) {
            out.put("message", "The text of this answer has been forgotten; only its record remains.");
            out.put("forgotten", true);
        }
        out.put("sentences", sentences);
        List<Map<String, Object>> passages = new ArrayList<>();
        for (LibrarianStore.PassageRow p : a.passages()) {
            CardFacts f = facts.get(p.cardId());
            if (!f.readable()) {
                continue;                                     // a passage left out of the prompt that the reader may no longer read
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("rank", p.rank());
            m.put("cardId", p.cardId());
            m.put("edition", f.edition());
            m.put("volume", f.volume() == null ? null : f.volume().toString());
            m.put("title", f.title());
            m.put("used", p.used());
            m.put("injectionSuspect", p.injectionSuspect());
            m.put("via", List.of());
            Map<String, Object> chunk = new LinkedHashMap<>();
            chunk.put("ordinal", p.ordinal());
            chunk.put("sha256", p.chunkSha256());
            m.put("chunk", chunk);
            passages.add(m);
        }
        out.put("passages", passages);
        return out;
    }

    /** The record without its sealed text, for {@code audit.read}: what was asked is only its MAC. */
    private static Map<String, Object> record(LibrarianStore.Answer a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("answerId", a.answerId());
        m.put("principal", a.principal());
        m.put("shelfId", a.shelfId());
        m.put("shelfVersion", a.shelfVersion());
        m.put("validAt", a.validAt().toString());
        m.put("knownAt", a.knownAt().toString());
        m.put("questionMac", a.questionMac());
        m.put("questionKeyId", a.questionKeyId());
        m.put("searchRequest", tree(a.searchRequest()));
        m.put("promptId", a.promptId());
        m.put("promptVersion", a.promptVersion());
        m.put("promptSha256", a.promptSha256());
        m.put("schemaSha256", a.schemaSha256());
        m.put("model", a.model());
        m.put("modelDigest", a.modelDigest());
        m.put("modelCardId", a.modelCardId());
        m.put("params", tree(a.params()));
        m.put("callId", a.callId());
        m.put("requestSha256", a.requestSha256());
        m.put("responseSha256", a.responseSha256());
        m.put("answerSha256", a.answerSha256());
        m.put("dropped", a.dropped());
        m.put("result", a.result());
        m.put("purged", a.purged());
        m.put("purgedAt", a.purgedAt() == null ? null : a.purgedAt().toString());
        m.put("at", a.at().toString());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (LibrarianStore.PassageRow p : a.passages()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("rank", p.rank());
            r.put("cardId", p.cardId());
            r.put("ordinal", p.ordinal());
            r.put("chunkSha256", p.chunkSha256());
            r.put("used", p.used());
            r.put("injectionSuspect", p.injectionSuspect());
            rows.add(r);
        }
        m.put("passages", rows);
        return m;
    }

    // ---- replay -------------------------------------------------------------------------------------------------------------------------

    /**
     * {@code POST /api/v1/reading-rooms/answers/{id}/replay}, for the asker only (S14 §3): rebuild the prompt from the recorded passages and the
     * recorded template, and require its hash to be {@code request_sha256}; check each passage is still what the rule gives the asker at the
     * recorded pair; run the model; report SAME or DIFFERENT against {@code response_sha256}, and {@code retrievalDrift} when a fresh search
     * returns another set. A passage gone or no longer readable, or forgotten text, gives CANNOT_REPLAY with one sentence.
     */
    public Map<String, Object> replay(String who, String idText) {
        UUID id = answerId(idText);
        Optional<LibrarianStore.Answer> found = id == null ? Optional.empty() : store.byId(id);
        if (found.isEmpty() || !found.get().principal().equals(who) || !asker(who)) {
            audit(who, REPLAY, idText.length() > 200 ? idText.substring(0, 200) : idText, "DENIED", Map.of());
            throw new SuciException(ErrorCode.NOT_FOUND, "There is no answer " + idText + ".");
        }
        LibrarianStore.Answer a = found.get();
        if (asking.putIfAbsent(who, Boolean.TRUE) != null) {
            audit(who, REPLAY, id.toString(), "DENIED", Map.of("answerId", id.toString(), "busy", true));
            throw new SuciException(ErrorCode.TOO_MANY, BUSY);
        }
        try {
            AsOfScope.Permit place;
            try {
                place = asOf.permit(who, AsOfScope.Pair.of(a.validAt(), a.knownAt(), Instant.now()));
            } catch (SuciException e) {
                audit(who, REPLAY, id.toString(), "DENIED", Map.of("answerId", id.toString(), "busy", true));
                throw e;
            }
            try (AsOfScope.Permit held = place) {
                Map<String, Object> out;
                try {
                    out = replayed(who, a);
                } catch (KeyException e) {
                    LOG.warn("Librarian: a key could not be used to replay answer {} ({})", id, e.getClass().getSimpleName());
                    out = cannot(new LinkedHashMap<>(Map.of("answerId", a.answerId())), KEYS);
                    out.put(FAILED_MARK, true);
                }
                // a model call that gave nothing, or keys that cannot be used, is FAILED; a replay refused by the rules is DENIED (Fable L7)
                boolean failed = out.remove(FAILED_MARK) != null;
                audit(who, REPLAY, id.toString(), failed ? "FAILED" : "CANNOT_REPLAY".equals(out.get("replay")) ? "DENIED" : "ALLOWED",
                        Map.of("answerId", id.toString(), "replay", out.get("replay")));
                return out;
            }
        } finally {
            asking.remove(who);
        }
    }

    private Map<String, Object> replayed(String who, LibrarianStore.Answer a) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("answerId", a.answerId());
        out.put("recordedResponseSha256", a.responseSha256());
        if (a.callId() == null || a.promptVersion() == null) {
            return cannot(out, "This answer made no model call, so there is nothing to replay.");
        }
        if (a.questionEnc() == null || a.keyEnc() == null) {
            return cannot(out, "SHREDDED".equals(a.purged()) ? GONE : "The question's text has been forgotten, so this answer cannot be replayed.");
        }
        List<LibrarianStore.PassageRow> used = a.passages().stream().filter(LibrarianStore.PassageRow::used).toList();
        Map<UUID, CardFacts> facts = facts(who, a);
        if (!used.stream().allMatch(p -> facts.get(p.cardId()).readable())) {
            return cannot(out, GONE);
        }
        // turning ANSWER off applies at once (§0, Fable B2): a replay sends nothing from a Volume whose nearest ANSWER policy is off now
        Map<CallNumber, Boolean> on = new HashMap<>();
        for (LibrarianStore.PassageRow p : used) {
            CallNumber volume = facts.get(p.cardId()).volume();
            if (!on.computeIfAbsent(volume, n -> gateway.policies().effective(n, Purpose.ANSWER).enabled())) {
                return cannot(out, POLICY_OFF);
            }
        }
        String tag = Prompt.delimiterTag(a.answerId());
        List<AnswerPassage> passages = new ArrayList<>();
        for (LibrarianStore.PassageRow p : used) {
            Optional<String> text = chunk(p);
            if (text.isEmpty()) {
                return cannot(out, GONE);
            }
            passages.add(new AnswerPassage(p.rank(), p.cardId(), p.ordinal(), p.chunkSha256(), Prompt.strip(text.get(), tag)));
        }
        String question;
        byte[] key = crypto.openKey(a.keyEnc());
        try {
            question = LibrarianCrypto.open(key, "question", a.answerId(), a.questionEnc());
        } finally {
            java.util.Arrays.fill(key, (byte) 0);
        }
        Optional<com.ash.suci.llm.Prompt> prompt = gateway.prompts().version(a.promptId(), a.promptVersion());
        if (prompt.isEmpty()) {
            return cannot(out, "The template this answer used is not on this node, so it cannot be replayed.");
        }
        JsonNode params = tree(a.params());
        int maxTokens = params != null && params.path("maxTokens").canConvertToInt() ? params.path("maxTokens").asInt() : settings.answerTokens();
        AnswerRequest req = new AnswerRequest(a.answerId(), null, who, a.promptId(), a.promptVersion(), question, passages, prompt.get().outputSchema(),
                Math.max(1, maxTokens), settings.wallTime(), a.callId(), LibrarianCrypto.requestMac(crypto.macKey(a.questionKeyId())));
        Optional<String> rebuilt = gateway.answerRequestSha256(req);
        if (rebuilt.isEmpty()) {
            return cannot(out, "The Librarian cannot run on this node now, so the answer cannot be replayed.");
        }
        boolean sameRequest = rebuilt.get().equals(a.requestSha256());
        out.put("requestSha256Matches", sameRequest);
        if (!sameRequest) {
            out.put("replay", "DIFFERENT");
            out.put("message", "The prompt rebuilt from the record is not the one sent (another model, template or passage).");
            out.put("retrievalDrift", drift(who, a, question));
            return out;
        }
        Instant day = Instant.now().truncatedTo(ChronoUnit.DAYS);
        long spent = store.tx(c -> LlmCalls.answerTokens(c, who, day));
        if (spent + settings.promptTokens() + maxTokens > settings.readerDailyTokens()) {
            return cannot(out, "You have used your Librarian tokens for today; they reset at " + day.plus(Duration.ofDays(1)) + ".");
        }
        AnswerResult r = gateway.answer(req);
        if (r.responseSha256() == null) {
            cannot(out, r.reason() == null ? COULD_NOT : r.reason());
            if (r.status() != com.ash.suci.llm.LlmGateway.Status.POLICY && r.status() != com.ash.suci.llm.LlmGateway.Status.OVER_BUDGET) {
                out.put(FAILED_MARK, true);
            }
            return out;
        }
        out.put("responseSha256", r.responseSha256());
        out.put("replay", r.responseSha256().equals(a.responseSha256()) ? "SAME" : "DIFFERENT");
        out.put("retrievalDrift", drift(who, a, question));
        return out;
    }

    /** Marks, inside this class only, a replay that failed rather than was refused; removed before the answer leaves. */
    private static final String FAILED_MARK = "\u0000failed";

    private static Map<String, Object> cannot(Map<String, Object> out, String why) {
        out.put("replay", "CANNOT_REPLAY");
        out.put("message", why);
        return out;
    }

    /** Whether a fresh search, the asker's own at the recorded pair, returns another set of passages; null when it cannot be run now. */
    private Boolean drift(String who, LibrarianStore.Answer a, String question) {
        ObjectNode body = JSON.createObjectNode();
        body.put("query", question);
        body.put("shelf", a.shelfId().toString());
        body.put("limit", settings.passages());
        body.put("perEdition", PER_EDITION);
        body.put("validAt", a.validAt().toString());
        body.put("knownAt", a.knownAt().toString());
        try {
            LibrarySearch.Retrieved fresh = search.retrieve(who, body, a.questionMac());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> hits = (List<Map<String, Object>>) fresh.answer().get("hits");
            Set<String> now = new HashSet<>(), then = new HashSet<>();
            for (Map<String, Object> h : hits) {
                @SuppressWarnings("unchecked")
                Map<String, Object> chunk = (Map<String, Object>) h.get("chunk");
                now.add(h.get("cardId") + "#" + chunk.get("ordinal"));
            }
            for (LibrarianStore.PassageRow p : a.passages()) {
                then.add(p.cardId() + "#" + p.ordinal());
            }
            return !now.equals(then);
        } catch (SuciException e) {
            return null;
        }
    }

    /** A recorded passage's text, opened; empty when it is gone (shredded) or no longer the recorded text. */
    private Optional<String> chunk(LibrarianStore.PassageRow p) {
        return store.tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT k.content, k.content_enc, cc.key_id, k.chunk_sha256 FROM catalog_chunks k "
                    + "JOIN catalog_cards cc ON cc.card_id = k.card_id WHERE k.card_id = ? AND k.ordinal = ?")) {
                ps.setObject(1, p.cardId());
                ps.setInt(2, p.ordinal());
                try (ResultSet rs = ps.executeQuery()) {
                    if (p.supportGone() || !rs.next() || !p.chunkSha256().equals(rs.getString(4))) {
                        return Optional.<String>empty();
                    }
                    String content = rs.getString(1);
                    if (content != null) {
                        return Optional.of(content);
                    }
                    try {
                        EditionKey key = keys.open(rs.getString(3));
                        return Optional.of(new String(Envelope.open(key.dataKey(), rs.getBytes(2), IndexStep.aad(p.cardId(), p.ordinal(), key.keyId())),
                                StandardCharsets.UTF_8));
                    } catch (RuntimeException e) {
                        return Optional.<String>empty();          // its key destroyed (shredded) or damaged: gone
                    }
                }
            }
        });
    }

    // ---- rooms ----------------------------------------------------------------------------------------------------------------------------

    /**
     * {@code GET /api/v1/reading-rooms}: the Shelves the reader sees now, the rooms they asked in most recently first (each checked again by
     * the Shelf visibility rule), then the rest by id. A principal who may not ask the Librarian sees none.
     */
    public Map<String, Object> rooms(String who, String cursor, int limit) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rooms = new ArrayList<>();
        out.put("rooms", rooms);
        out.put("cursor", null);
        if (!asker(who)) {
            return out;
        }
        Viewer v = viewers.viewer(who);
        Set<UUID> listed = new HashSet<>();
        List<UUID> recent = store.visits(who, VISITS);
        if (cursor == null || cursor.isBlank()) {
            for (UUID id : recent) {
                try {
                    rooms.add(room(shelves.get(v, id), true));
                    listed.add(id);
                } catch (ShelfException e) {
                    // no longer visible: not listed, and nothing says it was
                }
            }
        }
        PgShelves.ShelfPage page;
        try {
            page = shelves.list(v, null, null, cursor == null || cursor.isBlank() ? null : cursor, limit);
        } catch (ShelfException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, e.getMessage());
        }
        Set<UUID> visited = new HashSet<>(recent);
        for (PgShelves.ShelfView s : page.shelves()) {
            if (!listed.contains(s.id()) && !visited.contains(s.id())) {
                rooms.add(room(s, false));
            }
        }
        out.put("cursor", page.cursor());
        return out;
    }

    private static Map<String, Object> room(PgShelves.ShelfView s, boolean recent) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("shelfId", s.id());
        m.put("name", s.name());
        m.put("description", s.description());
        m.put("home", s.home());
        m.put("kind", s.kind());
        m.put("recent", recent);
        return m;
    }

    // ---- retention ------------------------------------------------------------------------------------------------------------------------

    /** Forgets the sealed text of answers past retention, one batch (owner decision 5; the schema refuses under six months). */
    public int expire() {
        return store.expire(Instant.now().minus(settings.retention()), settings.expireBatch());
    }

    // ---- helpers --------------------------------------------------------------------------------------------------------------------------

    /** A card of an answer as the reader may see it now. */
    private record CardFacts(String edition, CallNumber volume, String title, boolean readable) {
    }

    /**
     * Each card of the answer: its Edition, Volume and title, and whether the reader may read it now as the answer used it: the Edition the
     * rule gives at the answer's pair, still readable now ({@code ReaderSql.publishedAsOf}), in the reader's scope now. One statement.
     */
    private Map<UUID, CardFacts> facts(String who, LibrarianStore.Answer a) {
        List<UUID> cards = a.passages().stream().map(LibrarianStore.PassageRow::cardId).distinct().toList();
        Map<UUID, CardFacts> out = new HashMap<>();
        if (!cards.isEmpty()) {
            store.tx(c -> {
                try (PreparedStatement ps = c.prepareStatement("SELECT cc.card_id, cc.edition_dn, n.call_number, (SELECT e.value #>> '{}' FROM extractions e "
                        + "WHERE e.card_id = cc.card_id AND e.kind = 'FRONTMATTER' AND e.label = 'title' LIMIT 1), "
                        + ReaderSql.publishedAsOf("cc", a.validAt(), a.knownAt()) + " FROM catalog_cards cc JOIN library_nodes n ON n.node_id = cc.volume_node_id "
                        + "WHERE cc.card_id = ANY (?)")) {
                    ps.setArray(1, c.createArrayOf("uuid", cards.toArray()));
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            CallNumber volume = CallNumber.parse(rs.getString(3));
                            out.put(rs.getObject(1, UUID.class), new CardFacts(rs.getString(2), volume, rs.getString(4), rs.getBoolean(5)));
                        }
                    }
                }
                return null;
            });
        }
        SubtreeScope scope = authority.standIn(who) ? null : authority.scopeNow(authority.read(), who, Permission.READ);
        Map<UUID, CardFacts> checked = new HashMap<>();
        for (UUID card : cards) {
            CardFacts f = out.get(card);
            boolean ok = f != null && f.readable() && (scope == null || scope.covers(f.volume()));
            checked.put(card, ok ? f : new CardFacts(null, null, null, false));
        }
        return checked;
    }

    private static Map<String, Object> head(UUID answerId, String result, String message, boolean asOfTime, Instant validAt, Instant knownAt) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("answerId", answerId);
        out.put("result", result);
        out.put("message", message == null && asOfTime ? "This answer is as of " + validAt + ", as known at " + knownAt + "." : message);
        out.put("asOf", asOfTime);
        out.put("validAt", validAt.toString());
        out.put("knownAt", knownAt.toString());
        return out;
    }

    /** The sentence a recorded result is re-read with (the live one may have said more, such as when a budget resets). */
    private static String message(String result) {
        return switch (result) {
            case "NO_SUPPORT" -> REFUSAL;
            case "POLICY" -> "The Librarian could not use a model for this question.";
            case "OVER_BUDGET" -> "The Librarian's budget was spent when this was asked; ask again with a new askKey.";
            case "FAILED" -> COULD_NOT;
            default -> null;
        };
    }

    private static Object searchField(LibrarianStore.Answer a, String field) {
        JsonNode n = tree(a.searchRequest());
        return n == null || !n.has(field) ? null : n.get(field).isBoolean() ? n.get(field).asBoolean() : n.get(field).asText();
    }

    /** ALLOWED when the Librarian answered or refused for want of support; DENIED for a policy or budget refusal; FAILED otherwise. */
    static String outcome(String result) {
        return switch (result) {
            case "ANSWERED", "NO_SUPPORT" -> "ALLOWED";
            case "POLICY", "OVER_BUDGET" -> "DENIED";
            default -> "FAILED";
        };
    }

    /** A person holding {@code librarian.ask} somewhere (owner decision 3: never an agent, a service or a group). */
    boolean asker(String who) {
        try {
            return "USER".equals(authority.profile(who).kind()) && authority.power(who, ASK);
        } catch (SuciException e) {
            return false;
        }
    }

    /** Whether a passage matches the injection patterns: flagged in the answer and the audit, never dropped. */
    static boolean suspect(String text) {
        for (Pattern p : INJECTION) {
            if (p.matcher(text).find()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Estimated tokens of a text: UTF-8 bytes / 3. Prose runs at three to four bytes a token; text dense in digits or symbols can run lower,
     * so this is an estimate only, and the provider's own context limit is the bound.
     */
    static long tokens(String s) {
        return (s.getBytes(StandardCharsets.UTF_8).length + 2L) / 3;
    }

    private void validate(Ask a) {
        if (a.question() == null || a.question().isBlank() || a.question().length() > settings.maxQuestionChars()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "question is a text of up to " + settings.maxQuestionChars() + " characters.");
        }
        if (a.askKey() == null || a.askKey().isBlank() || a.askKey().length() > MAX_ASK_KEY) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "askKey is a text of 1 to " + MAX_ASK_KEY + " characters, the same for every retry.");
        }
    }

    /** A malformed Shelf id is the same 404 as a missing one, and audited as it. */
    private UUID shelfId(String who, String text) {
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            audit(who, ASK, text.length() > 200 ? text.substring(0, 200) : text, "DENIED", Map.of());
            throw notFound(text);
        }
    }

    /** The Shelves 404, word for word ({@code ShelfException.noShelf}). */
    private static SuciException notFound(String shelfText) {
        return new SuciException(ErrorCode.NOT_FOUND, "There is no shelf " + shelfText + ".");
    }

    private static UUID answerId(String text) {
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static JsonNode tree(String json) {
        if (json == null) {
            return null;
        }
        try {
            return JSON.readTree(json);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("The Librarian's record could not be written.", e);
        }
    }

    /** One audit line: ids, results and the question's MAC only, never the question, a passage, a quote or the answer. */
    private void audit(String who, String action, String target, String outcome, Map<String, ?> detail) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO audit_log (principal_id, on_behalf_of, action, "
                + "target, outcome, detail, privileged, node_id) VALUES (?, NULL, ?, ?, ?, ?::jsonb, FALSE, ?)")) {
            ps.setString(1, who);
            ps.setString(2, action);
            ps.setString(3, target);
            ps.setString(4, outcome);
            ps.setString(5, json(new TreeMap<>(com.ash.suci.persistence.PgAudit.marked(c, who, outcome, detail))));
            ps.setString(6, nodeId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("the audit log refused a line: " + e.getMessage(), e);
        }
    }

    /** For tests: whether a reader has a question running on this node. */
    boolean asking(String who) {
        return asking.containsKey(who);
    }
}
