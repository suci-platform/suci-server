// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import com.ash.suci.core.CallNumber;
import com.ash.suci.persistence.ReaderSql;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.sql.DataSource;

/**
 * Reading a diff (S16 §2): {@code GET /api/v1/editions/diff?volume=&from=&to=} without the HTTP. A diff is two reads.
 *
 * <ul>
 * <li><b>Both Editions, or one 404.</b> The Volume is looked up whatever the caller's scope says, and a Volume the caller may not compare now
 * costs nothing more, so a hidden Volume and a missing one take the same reads and give the same sentence. An Edition by number is a side
 * only if the Time Machine would have shown it to this caller at some instant (S14: the rule then, still readable now, the caller's card
 * then and now), so a withdrawn, quarantined, shredded, held, not yet effective or never-published Edition is not there. An instant resolves
 * through the as-of rule to the Edition this caller would have been given then. Either side missing gives the 404 of a missing Volume, word
 * for word.</li>
 * <li><b>A held Edition</b> (on the Hold Shelf, never published) may be one side, and only one, for a caller who holds {@code content.curate}
 * at the Volume. For anyone else it does not exist.</li>
 * <li><b>References stored, text read now.</b> The stored diff holds references only (ruling 1); passages, values and labels are read from
 * both Editions at this request, through {@link SideReader}, so a diff shows nothing a read of the two Editions would not. The earlier Edition
 * is stored first; asked the other way round, the stored items are mirrored.</li>
 * <li><b>Domain KGs</b> the caller cannot read are left out, and the counts and the hash shown are worked out over what is shown, so nothing
 * hidden is counted.</li>
 * <li><b>Not stored yet.</b> A pair is worked out here when it finishes within {@link Caps#ANSWER_WITHIN}; otherwise it is queued
 * ({@link DiffJob}) and the answer is 202 with the diff's id.</li>
 * <li><b>Audit.</b> {@code edition.diff}: both card ids, the algorithm and the stored diff_sha256 when shown (ALLOWED); the Volume asked for
 * when not (DENIED); FAILED on an error. Never text.</li>
 * </ul>
 * Thread-safe: no state of its own beyond its collaborators; each request's reads are its own.
 */
public final class DiffReader {

    /** Items one page may hold. */
    public static final int MOST = 1000;
    static final String TOO_LARGE = "These Editions are too large to compare: each may have at most 100,000 passages.";
    static final String QUEUED = "The comparison is being worked out; ask again shortly.";

    /** One side as asked: an Edition number or an instant. */
    public sealed interface Bound permits Version, At {
    }

    /** An Edition by its number in the Volume. */
    public record Version(int number) implements Bound {
    }

    /** The Edition this caller would have been given at an instant. */
    public record At(Instant instant) implements Bound {
    }

    /**
     * A request: the Volume, the two sides (from: shown as side a), a section or null for all, the first item of the page and the page size.
     */
    public record Request(CallNumber volume, Bound from, Bound to, Section section, int cursor, int limit) {
    }

    /** The answer, for the API to turn into HTTP. */
    public sealed interface Answer permits Shown, Accepted, Missing, Refused {
    }

    /** 200: the diff (or a TOO_LARGE diff, with its sentence). */
    public record Shown(Map<String, Object> body) implements Answer {
    }

    /** 202: queued; ask again. */
    public record Accepted(UUID diffId, String sentence) implements Answer {
    }

    /** 404: the one sentence of a missing Volume, whether it is missing, hidden, or one of its sides is. */
    public record Missing(String sentence) implements Answer {
    }

    /** 400: the request itself is wrong, whatever exists. */
    public record Refused(String sentence) implements Answer {
    }

    private record Resolved(UUID card, int version, boolean held) {
    }

    private record Pair(UUID volume, Resolved from, Resolved to) {
    }

    private final DataSource ds;
    private final DiffJob job;
    private final SideReader sides;
    private final String node;
    private final ExecutorService pool;
    private final Duration within;

    /**
     * @param pool runs a pair not stored yet, so the request can stop waiting after {@link Caps#ANSWER_WITHIN}; the stopped work is interrupted
     */
    public DiffReader(DataSource ds, DiffJob job, SideReader sides, String node, ExecutorService pool) {
        this(ds, job, sides, node, pool, Caps.ANSWER_WITHIN);
    }

    DiffReader(DataSource ds, DiffJob job, SideReader sides, String node, ExecutorService pool, Duration within) {
        this.ds = ds;
        this.job = job;
        this.sides = sides;
        this.node = node;
        this.pool = pool;
        this.within = within;
    }

    /** The sentence of a missing node, as every other door says it: the same for a hidden Volume and for a hidden side. */
    static String missing(CallNumber volume) {
        return "There is no node " + volume + ".";
    }

    public Answer read(DiffViewer who, Request r) {
        Instant now = Instant.now();
        if (r.limit() < 1 || r.limit() > MOST) {
            return new Refused("Ask for between 1 and " + MOST + " items.");
        }
        if (r.cursor() < 0) {
            return new Refused("The cursor is not one this server gave.");
        }
        for (Bound b : List.of(r.from(), r.to())) {
            if (b instanceof At(Instant at) && at.isAfter(now)) {
                return new Refused("A time to compare may not be later than now.");
            }
            if (b instanceof Version(int n) && n < 1) {
                return new Refused("An Edition number is 1 or more.");
            }
        }
        try {
            for (int attempt = 1; ; attempt++) {
                try {
                    return answer(who, r);
                } catch (Stale e) {
                    if (attempt == 3) {
                        throw new IllegalStateException("The Editions changed while they were read; ask again.");
                    }
                }
            }
        } catch (RuntimeException e) {
            audit(who, r.volume().toString(), "FAILED", null);
            throw e;
        }
    }

    private Answer answer(DiffViewer who, Request r) {
        Pair pair = tx(c -> {
            // the node is looked up whatever the scope says, so a hidden Volume and a missing one cost the same; nothing more is read for either
            UUID volume = volumeId(c, r.volume());
            if (volume == null || !who.compare().covers(r.volume())) {
                return null;
            }
            Optional<Resolved> a = resolve(c, who, r.volume(), volume, r.from()), b = a.isEmpty() ? Optional.empty() : resolve(c, who, r.volume(), volume, r.to());
            if (a.isEmpty() || b.isEmpty() || (a.get().held() && b.get().held())) {
                return null;
            }
            return new Pair(volume, a.get(), b.get());
        });
        if (pair == null) {
            return deny(who, r.volume());
        }
        Resolved from = pair.from(), to = pair.to();
        UUID volume = pair.volume();
        if (from.card().equals(to.card())) {
            return shown(who, r, from, to, SemanticDiff1.done(List.of(), false, false), null, null, null, null);
        }
        boolean reversed = from.version() > to.version();
        Resolved low = reversed ? to : from, high = reversed ? from : to;

        // the row and the sides' readings from one snapshot: a usable row's readings are these, and the page is read against them, so a tier
        // run in between is noticed
        Found found = tx(c -> {
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            return new Found(DiffStore.find(c, low.card(), high.card(), SemanticDiff.ALGO), DiffStore.readings(c, low.card(), high.card()));
        });
        Optional<DiffStore.Row> stored = found.row();
        DiffResult result;
        String storedSha;
        DiffStore.Readings expected = stored.isPresent() && stored.get().usable() ? found.readings() : null;
        if (stored.isPresent() && stored.get().usable() && stored.get().state() == DiffState.DONE) {
            DiffStore.Row row = stored.get();
            List<DiffItem> items = tx(c -> DiffStore.items(c, row.diffId()));
            result = new DiffResult(DiffState.DONE, row.coarse(), row.ontologiesDiffer(), row.diffSha256(), Counts.of(items), items);
            storedSha = row.diffSha256();
        } else if (stored.isPresent() && stored.get().usable() && stored.get().state() == DiffState.TOO_LARGE) {
            result = DiffResult.tooLarge();
            storedSha = null;
        } else if (stored.isPresent() && stored.get().state() == DiffState.PENDING) {
            audit(who, r.volume().toString(), "ALLOWED", detail(from, to, null));
            return new Accepted(stored.get().diffId(), QUEUED);
        } else {
            // not stored, FAILED, or stale (a side's readings changed since): worked out here if it is quick, otherwise queued
            Future<Optional<DiffJob.Computed>> f = pool.submit(() -> job.compute(low.card(), high.card()));
            Optional<DiffJob.Computed> got;
            try {
                got = f.get(within.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                f.cancel(true);
                UUID id = tx(c -> {
                    Optional<DiffStore.Row> row = DiffStore.current(c, volume, low.card(), high.card(), true);
                    if (row.isPresent() && row.get().state() == DiffState.FAILED) {
                        DiffStore.retry(c, row.get().diffId());
                    }
                    return row.map(DiffStore.Row::diffId).orElse(null);
                });
                if (id == null) {
                    return deny(who, r.volume());                         // an Edition shredded since it was resolved
                }
                audit(who, r.volume().toString(), "ALLOWED", detail(from, to, null));
                return new Accepted(id, QUEUED);
            } catch (InterruptedException e) {
                f.cancel(true);
                Thread.currentThread().interrupt();
                throw new IllegalStateException("The comparison was interrupted.", e);
            } catch (ExecutionException e) {
                throw e.getCause() instanceof RuntimeException re ? re : new IllegalStateException("The comparison could not be worked out.", e.getCause());
            }
            if (got.isEmpty()) {
                return deny(who, r.volume());                             // an Edition shredded since it was resolved: it is not there
            }
            DiffResult made = got.get().result();
            DiffStore.Readings readings = got.get().readings();
            DiffStore.Written w = tx(c -> {
                Optional<DiffStore.Row> row = DiffStore.current(c, volume, low.card(), high.card(), false);
                if (row.isEmpty()) {
                    return DiffStore.Written.SHREDDED;
                }
                DiffStore.Written written = DiffStore.write(c, row.get().diffId(), made, readings);
                if (written == DiffStore.Written.SHREDDED) {
                    c.rollback();
                }
                return written;
            });
            if (w == DiffStore.Written.SHREDDED) {
                return deny(who, r.volume());
            }
            result = made;
            storedSha = made.diffSha256();
            expected = readings;
        }
        if (reversed) {
            result = SemanticDiff1.mirror(result);
        }
        return shown(who, r, from, to, result, storedSha, expected, low.card(), high.card());
    }

    /** The answer body: the items shown, their text, values and labels read from the two Editions now. */
    private Answer shown(DiffViewer who, Request r, Resolved from, Resolved to, DiffResult result, String storedSha, DiffStore.Readings expected,
            UUID low, UUID high) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("volume", r.volume().toString());
        body.put("from", from.version());
        body.put("to", to.version());
        body.put("algo", SemanticDiff.ALGO);
        body.put("state", result.state().name());
        if (result.state() == DiffState.TOO_LARGE) {
            body.put("sentence", TOO_LARGE);
            audit(who, r.volume().toString(), "ALLOWED", detail(from, to, null));
            return new Shown(body);
        }
        Rendered rendered;
        try {
            rendered = tx(c -> {
                c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                if (expected != null && !expected.equals(DiffStore.readings(c, low, high))) {
                    throw new Stale();                                     // a tier ran again since the diff was read: its references may move
                }
                Side a, b;
                try {
                    a = sides.read(c, from.card());
                    b = from.card().equals(to.card()) ? a : sides.read(c, to.card());
                } catch (SideReader.Gone e) {
                    return null;
                }
                List<DiffItem> visible = visible(c, who, result.items());
                return new Rendered(a, b, visible, labels(c, visible));
            });
        } catch (SideReader.Unopened e) {
            if (tx(c -> DiffJob.shredded(c, from.card(), to.card()))) {
                return deny(who, r.volume());
            }
            throw e;
        }
        if (rendered == null) {
            return deny(who, r.volume());
        }
        List<DiffItem> visible = rendered.items();
        body.put("coarse", result.coarse());
        body.put("ontologiesDiffer", result.ontologiesDiffer());
        body.put("diffSha256", SemanticDiff1.sha256(visible, result.coarse(), result.ontologiesDiffer()));
        body.put("counts", countsOf(visible));

        // shown apart: the document's changes, then the reading's, section by section (text never differs by its extractor alone)
        List<DiffItem> ordered = new ArrayList<>(visible.size());
        for (Section s : Section.values()) {
            for (Cause cause : Cause.values()) {
                for (DiffItem i : visible) {
                    if (i.section() == s && i.cause() == cause) {
                        ordered.add(i);
                    }
                }
            }
        }
        Map<Integer, Integer> numberIndex = new HashMap<>();
        for (int k = 0; k < ordered.size(); k++) {
            if (ordered.get(k).section() == Section.NUMBERS) {
                numberIndex.put(ordered.get(k).ordinal(), k);
            }
        }
        Set<Integer> marked = markedPairs(ordered, rendered.a(), rendered.b());
        List<DiffItem> page = new ArrayList<>();
        List<Integer> indexes = new ArrayList<>();
        int seen = 0;
        boolean more = false;
        for (int k = 0; k < ordered.size(); k++) {
            DiffItem i = ordered.get(k);
            if (r.section() != null && i.section() != r.section()) {
                continue;
            }
            if (seen++ < r.cursor()) {
                continue;
            }
            if (page.size() == r.limit()) {
                more = true;
                break;
            }
            page.add(i);
            indexes.add(k);
        }
        Map<Long, String[]> labels = rendered.labels();
        Index ia = new Index(rendered.a()), ib = new Index(rendered.b());
        List<Map<String, Object>> out = new ArrayList<>();
        for (int k = 0; k < page.size(); k++) {
            DiffItem i = page.get(k);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("index", indexes.get(k));
            m.put("section", i.section().name());
            m.put("kind", i.kind().name());
            m.put("group", i.cause() == Cause.EXTRACTOR ? "reading" : "document");
            m.put("under", i.under() == null ? null : numberIndex.get(i.under()));
            m.put("a", side(ia, labels, i.a()));
            m.put("b", side(ib, labels, i.b()));
            if (i.section() == Section.NUMBERS && i.kind() == ItemKind.CHANGED) {
                difference(m, ia.fact((Ref.Fact) i.a()), ib.fact((Ref.Fact) i.b()));
            }
            if (i.section() == Section.TEXT && i.kind() == ItemKind.CHANGED && marked.contains(indexes.get(k))) {
                Side.Passage pa = ia.passage((Ref.Passage) i.a()), pb = ib.passage((Ref.Passage) i.b());
                if (pa != null && pb != null) {
                    List<Map<String, Object>> marks = new ArrayList<>();
                    for (Words.Mark w : Words.marks(pa.text(), pb.text())) {
                        Map<String, Object> one = new LinkedHashMap<>();
                        one.put("op", String.valueOf(w.op()));
                        one.put("text", w.text());
                        marks.add(one);
                    }
                    m.put("marks", marks);
                }
            }
            out.add(m);
        }
        body.put("items", out);
        body.put("nextCursor", more ? String.valueOf(r.cursor() + page.size()) : null);
        audit(who, r.volume().toString(), "ALLOWED", detail(from, to, storedSha));
        return new Shown(body);
    }

    /** The sides' readings moved between working the diff out (or finding it) and reading the page: the read starts again. */
    private static final class Stale extends RuntimeException {
        Stale() {
            super(null, null, false, false);
        }
    }

    private record Found(Optional<DiffStore.Row> row, DiffStore.Readings readings) {
    }

    private record Rendered(Side a, Side b, List<DiffItem> items, Map<Long, String[]> labels) {
    }

    /**
     * The items this caller may see: every item but the statements of a Domain KG they cannot read. Triples are numbered again without the
     * ones left out, so neither a gap nor a count shows that something was.
     */
    private static List<DiffItem> visible(Connection c, DiffViewer who, List<DiffItem> items) throws SQLException {
        Set<Long> graphs = new HashSet<>();
        for (DiffItem i : items) {
            if (i.section() == Section.TRIPLES) {
                for (Ref x : new Ref[] {i.a(), i.b()}) {
                    if (x instanceof Ref.Quad q) {
                        graphs.add(q.graph());
                    }
                }
            }
        }
        if (graphs.isEmpty()) {
            return items;
        }
        Set<Long> hidden = new HashSet<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT graph_id, kg_id FROM rdf_graphs WHERE graph_id = ANY (?) AND kg_id IS NOT NULL")) {
            ps.setArray(1, c.createArrayOf("int8", graphs.toArray(new Long[0])));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (!who.graphs().shows(rs.getObject(2, UUID.class))) {
                        hidden.add(rs.getLong(1));
                    }
                }
            }
        }
        if (hidden.isEmpty()) {
            return items;
        }
        List<DiffItem> out = new ArrayList<>();
        int triple = 0;
        for (DiffItem i : items) {
            if (i.section() != Section.TRIPLES) {
                out.add(i);
            } else if (!(i.a() instanceof Ref.Quad qa && hidden.contains(qa.graph())) && !(i.b() instanceof Ref.Quad qb && hidden.contains(qb.graph()))) {
                out.add(new DiffItem(i.section(), triple++, i.kind(), i.cause(), i.a(), i.b(), i.under()));
            }
        }
        return out;
    }

    /** The labels of every term the shown statements name: {lexical, datatype IRI or null, language or null, kind}. */
    private static Map<Long, String[]> labels(Connection c, List<DiffItem> items) throws SQLException {
        Set<Long> ids = new HashSet<>();
        for (DiffItem i : items) {
            for (Ref x : new Ref[] {i.a(), i.b()}) {
                if (x instanceof Ref.Quad q) {
                    ids.add(q.subject());
                    ids.add(q.predicate());
                    ids.add(q.object());
                }
            }
        }
        Map<Long, String[]> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT t.term_id, t.lexical, d.lexical, t.lang, t.kind FROM rdf_terms t LEFT JOIN rdf_terms d "
                + "ON d.term_id = t.datatype_id WHERE t.term_id = ANY (?)")) {
            ps.setArray(1, c.createArrayOf("int8", ids.toArray(new Long[0])));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getLong(1), new String[] {rs.getString(2), rs.getString(3), rs.getString(4), String.valueOf(rs.getShort(5))});
                }
            }
        }
        return out;
    }

    /** The visible indexes of the changed passage pairs that get word marks: the first {@link Caps#WORD_MARKED_PAIRS}, when neither side is past {@link Caps#FINE_PASSAGES}. */
    private static Set<Integer> markedPairs(List<DiffItem> ordered, Side a, Side b) {
        Set<Integer> out = new HashSet<>();
        if (a.passages().size() > Caps.FINE_PASSAGES || b.passages().size() > Caps.FINE_PASSAGES) {
            return out;
        }
        for (int k = 0; k < ordered.size() && out.size() < Caps.WORD_MARKED_PAIRS; k++) {
            if (ordered.get(k).section() == Section.TEXT && ordered.get(k).kind() == ItemKind.CHANGED) {
                out.add(k);
            }
        }
        return out;
    }

    /** One Edition's passages and facts by their references. */
    private static final class Index {
        final Map<Integer, Side.Passage> passages = new HashMap<>();
        final Map<Long, Side.Fact> facts = new HashMap<>();
        final Set<Ref.Quad> quads;

        Index(Side s) {
            quads = new HashSet<>(s.quads());
            s.passages().forEach(p -> passages.put(p.ordinal(), p));
            s.facts().forEach(f -> facts.put(((long) f.tier() << 32) | (f.ordinal() & 0xffffffffL), f));
        }

        /** The passage the reference names, if it still has the hash the diff recorded. */
        Side.Passage passage(Ref.Passage r) {
            Side.Passage p = passages.get(r.ordinal());
            return p != null && p.chunkSha256().equals(r.chunkSha256()) ? p : null;
        }

        Side.Fact fact(Ref.Fact r) {
            return facts.get(((long) r.tier() << 32) | (r.ordinal() & 0xffffffffL));
        }
    }

    private static Map<String, Object> side(Index ix, Map<Long, String[]> labels, Ref r) {
        if (r == null) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        switch (r) {
            case Ref.Fact x -> {
                m.put("tier", x.tier());
                m.put("ordinal", x.ordinal());
                Side.Fact f = ix.fact(x);
                m.put("found", f != null);
                if (f != null) {
                    m.put("kind", f.kind());
                    m.put("subject", f.subjectIri());
                    m.put("concept", f.conceptIri());
                    m.put("op", f.op());
                    m.put("value", plain(f.value()));
                    m.put("valueHi", plain(f.valueHi()));
                    m.put("valueDate", f.valueDate() == null ? null : f.valueDate().toString());
                    m.put("unit", f.unitUcum());
                    m.put("currency", f.currency());
                    m.put("asOf", f.asOf() == null ? null : f.asOf().toString());
                    m.put("passage", f.passage());
                    m.put("span", f.spanRef());
                }
            }
            case Ref.Quad q -> {
                boolean found = ix.quads.contains(q);                      // still a statement of this Edition, read through it
                m.put("found", found);
                if (!found) {
                    return m;
                }
                m.put("subject", label(labels, q.subject()));
                m.put("predicate", label(labels, q.predicate()));
                m.put("object", label(labels, q.object()));
            }
            case Ref.Passage x -> {
                m.put("ordinal", x.ordinal());
                Side.Passage p = ix.passage(x);
                m.put("found", p != null);
                if (p != null) {
                    m.put("passageKind", p.kind());
                    m.put("text", p.text());
                }
            }
        }
        return m;
    }

    private static Map<String, Object> label(Map<Long, String[]> labels, long term) {
        String[] t = labels.get(term);
        Map<String, Object> m = new LinkedHashMap<>();
        if (t == null) {
            m.put("found", false);
            return m;
        }
        m.put("value", "2".equals(t[3]) ? "_:" + t[0] : t[0]);
        if (t[1] != null) {
            m.put("datatype", t[1]);
        }
        if (t[2] != null) {
            m.put("lang", t[2]);
        }
        return m;
    }

    /** A changed number's difference and percentage, only when kind, unit and currency are the same on both sides: no conversion, ever. */
    static void difference(Map<String, Object> m, Side.Fact a, Side.Fact b) {
        if (a == null || b == null || a.value() == null || b.value() == null || !java.util.Objects.equals(a.kind(), b.kind())
                || !java.util.Objects.equals(a.unitUcum(), b.unitUcum())
                || !java.util.Objects.equals(a.currency(), b.currency())) {
            return;
        }
        BigDecimal d = b.value().subtract(a.value());
        m.put("difference", d.stripTrailingZeros().toPlainString());
        if (a.value().signum() != 0) {
            m.put("percent", d.multiply(BigDecimal.valueOf(100)).divide(a.value().abs(), 2, RoundingMode.HALF_EVEN).toPlainString());
        }
    }

    private static String plain(BigDecimal v) {
        return v == null ? null : v.stripTrailingZeros().toPlainString();
    }

    private static Map<String, Object> countsOf(List<DiffItem> items) {
        Counts c = Counts.of(items);
        Map<String, Object> out = new LinkedHashMap<>();
        for (Section s : Section.values()) {
            Map<String, Object> k = new LinkedHashMap<>();
            for (ItemKind kind : ItemKind.values()) {
                k.put(kind.name(), c.get(s, kind));
            }
            k.put("EXTRACTOR", c.extractor(s));
            out.put(s.name(), k);
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------------------- sides

    /** The Volume's node id, or null when there is no node of that name or it is not a Volume. */
    private static UUID volumeId(Connection c, CallNumber volume) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT node_id FROM library_nodes WHERE call_number = ? AND node_type = 'VOLUME'")) {
            ps.setString(1, volume.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getObject(1, UUID.class) : null;
            }
        }
    }

    /** One side, or empty when this caller may not have it: the same answer for an Edition that does not exist and one they may not see. */
    private static Optional<Resolved> resolve(Connection c, DiffViewer who, CallNumber call, UUID volume, Bound bound) throws SQLException {
        return switch (bound) {
            case At(Instant at) -> byInstant(c, who, call, volume, at);
            case Version(int n) -> byNumber(c, who, call, volume, n);
        };
    }

    private static Optional<Resolved> byInstant(Connection c, DiffViewer who, CallNumber call, UUID volume, Instant at) throws SQLException {
        if (who.then() != null && !who.then().covers(call, at)) {
            return Optional.empty();
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT cc.card_id, cc.version_num FROM catalog_cards cc WHERE cc.card_id = "
                + ReaderSql.editionAsOf("?::uuid", "?::timestamptz", "?::timestamptz"))) {
            ps.setObject(1, volume);
            ps.setTimestamp(2, Timestamp.from(at));
            ps.setTimestamp(3, Timestamp.from(at));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(new Resolved(rs.getObject(1, UUID.class), rs.getInt(2), false)) : Optional.empty();
            }
        }
    }

    /**
     * Edition {@code n}: the one given now; or readable now and shown by the as-of rule for a stretch at either end of which this caller's card
     * reached the Volume; or held, never shredded, for a curator at the Volume. Every Edition number, there or not, takes the same three
     * statements (this one, then {@link #shownTo}'s two) and the same curator check, and the answer is decided after them, so the reads tell a
     * reader of the Volume nothing of an Edition they may not have (S16 §2, "by the same reads"). An absent Edition is probed with {@link #NONE}
     * and an absent key with the empty id, never with NULL, so each sub-read descends its index as it does for a card that is there (a NULL key
     * ends an index scan before it starts: leakage v10, t1h).
     */
    private static Optional<Resolved> byNumber(Connection c, DiffViewer who, CallNumber call, UUID volume, int n) throws SQLException {
        UUID card = null;
        boolean readable = false, held = false, shredded = false;
        // one row whether or not the Edition is there; the sub-reads run on a probe id that is never NULL
        try (PreparedStatement ps = c.prepareStatement("SELECT cc.card_id, " + ReaderSql.readableNow("p.probe") + ", "
                + "EXISTS (SELECT 1 FROM hold_shelf h WHERE h.card_id = p.probe AND h.resolved_at IS NULL), "
                + "EXISTS (SELECT 1 FROM edition_events e WHERE e.card_id = p.probe AND e.kind = 'SHREDDED') "
                + "OR EXISTS (SELECT 1 FROM edition_keys k WHERE k.key_id = p.key AND k.state = 'DESTROYED') "
                + "FROM (SELECT ?::uuid AS vol, ?::int AS n) q LEFT JOIN catalog_cards cc ON cc.volume_node_id = q.vol AND cc.version_num = q.n "
                + "CROSS JOIN LATERAL (SELECT COALESCE(cc.card_id, '" + NONE + "'::uuid) AS probe, COALESCE(cc.key_id, '') AS key) p")) {
            ps.setObject(1, volume);
            ps.setInt(2, n);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                card = rs.getObject(1, UUID.class);
                readable = card != null && rs.getBoolean(2);
                held = card != null && rs.getBoolean(3);
                shredded = card != null && rs.getBoolean(4);
            }
        }
        boolean shown = shownTo(c, who.then(), call, volume, card);          // always run, whatever the first statement found
        boolean curates = who.curate().covers(call);                         // always asked, there or not, held or not
        if (card == null || shredded) {
            return Optional.empty();
        }
        if (!readable) {
            return held && curates ? Optional.of(new Resolved(card, n, true)) : Optional.empty();
        }
        return shown ? Optional.of(new Resolved(card, n, false)) : Optional.empty();
    }

    /**
     * Whether an Edition readable now is one this caller may be shown, by the diff's rule (S16 §2, diff review B3): the one the as-of rule gives
     * a reader of the Volume now (which needs only the scope now, tested by the caller), or an earlier one shown for some stretch at either end
     * of which the caller's card reached the Volume ({@code then}; null for the development stand-in, whom nothing narrows). Always two
     * statements, a null card included (which is shown to nobody). The Impact Ripple gives a task's old and new values by this same rule.
     */
    public static boolean shownTo(Connection c, DiffViewer.Then then, CallNumber call, UUID volume, UUID card) throws SQLException {
        boolean current = current(c, volume, card);
        // an earlier one: shown for some stretch, and the caller's card then reached the Volume at either end of it (granted during it, or
        // revoked during it, the caller could read it at one end)
        List<Instant> at = new ArrayList<>();
        List<Boolean> given = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(stretchesSql())) {
            ps.setObject(1, volume);
            ps.setObject(2, card == null ? NONE : card);                    // a NULL card would end the per-instant comparisons early
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    at.add(rs.getTimestamp(1).toInstant());
                    given.add(rs.getBoolean(2));
                }
            }
        }
        if (card == null) {
            return false;
        }
        if (current) {
            return true;
        }
        Instant now = Instant.now();
        for (int i = 0; i < at.size(); i++) {
            if (!given.get(i) || (i > 0 && given.get(i - 1))) {
                continue;                                                    // not the start of a stretch
            }
            Instant end = now;
            for (int j = i + 1; j < at.size(); j++) {
                if (!given.get(j)) {
                    end = at.get(j).minusNanos(1_000);                       // the last microsecond before another Edition (or none) took over
                    break;
                }
            }
            if (then == null || then.covers(call, at.get(i)) || then.covers(call, end)) {
                return true;
            }
        }
        return false;
    }

    /** The id an absent Edition is probed with: no card has it (card ids are random), so it finds nothing, by the same reads as a card that is there. */
    static final UUID NONE = new UUID(0L, 0L);

    /** Whether the card is the one the as-of rule gives a reader of the Volume now. */
    private static boolean current(Connection c, UUID volume, UUID card) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE(" + ReaderSql.editionAsOf("?::uuid", "now()", "now()") + " = ?::uuid, FALSE)")) {
            ps.setObject(1, volume);
            ps.setObject(2, card == null ? NONE : card);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    /**
     * Every instant at which the Edition a reader of the Volume is given can change (any of its Editions' commit, effective time and events,
     * and the document's window: its start, its end and each change of it), oldest first, each with whether the as-of rule gives this card
     * then (the rule then, still readable now). A stretch of this card runs from an instant that gives it to the next that does not.
     */
    static String stretchesSql() {
        return "WITH rs_v AS (SELECT ?::uuid AS id, ?::uuid AS card), "
                + "t AS MATERIALIZED (SELECT DISTINCT x.at FROM rs_v CROSS JOIN LATERAL ("
                + "SELECT cc.committed_at AS at FROM catalog_cards cc WHERE cc.volume_node_id = rs_v.id "
                + "UNION ALL SELECT cc.effective_at FROM catalog_cards cc WHERE cc.volume_node_id = rs_v.id AND cc.effective_at IS NOT NULL "
                + "UNION ALL SELECT e.at FROM edition_events e JOIN catalog_cards cc ON cc.card_id = e.card_id WHERE cc.volume_node_id = rs_v.id "
                + "UNION ALL SELECT w.effective_at FROM volume_windows w WHERE w.volume_node_id = rs_v.id AND w.effective_at IS NOT NULL "
                + "UNION ALL SELECT w.expires_at FROM volume_windows w WHERE w.volume_node_id = rs_v.id AND w.expires_at IS NOT NULL "
                + "UNION ALL SELECT w.tx_from FROM volume_windows w WHERE w.volume_node_id = rs_v.id "
                + "UNION ALL SELECT w.tx_to FROM volume_windows w WHERE w.volume_node_id = rs_v.id AND w.tx_to IS NOT NULL) x WHERE x.at <= now()) "
                + "SELECT t.at, COALESCE(" + ReaderSql.editionAsOf("rs_v.id", "t.at", "t.at") + " = rs_v.card, FALSE) FROM t, rs_v ORDER BY t.at";
    }

    // ------------------------------------------------------------------------------------------------------------- audit

    private Missing deny(DiffViewer who, CallNumber volume) {
        audit(who, volume.toString(), "DENIED", null);
        return new Missing(missing(volume));
    }

    private static String detail(Resolved from, Resolved to, String sha) {
        return "{\"cardA\":\"" + from.card() + "\",\"cardB\":\"" + to.card() + "\",\"algo\":\"" + SemanticDiff.ALGO + "\",\"diffSha256\":"
                + (sha == null ? "null" : "\"" + sha + "\"") + "}";
    }

    /** One {@code edition.diff} line: the caller, the Volume asked for, the outcome, and for a shown diff its cards, algorithm and hash. */
    private void audit(DiffViewer who, String target, String outcome, String detail) {
        tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO audit_log (principal_id, on_behalf_of, action, target, outcome, detail, privileged, node_id) "
                    + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?)")) {
                ps.setString(1, who.principal());
                ps.setString(2, who.onBehalfOf());
                ps.setString(3, DiffVocabulary.AUDIT);
                ps.setString(4, target);
                ps.setString(5, outcome);
                if (detail == null) {
                    ps.setNull(6, Types.VARCHAR);
                } else {
                    ps.setString(6, detail);
                }
                ps.setBoolean(7, who.privileged());
                ps.setString(8, node);
                ps.executeUpdate();
            }
            return null;
        });
    }

    @FunctionalInterface
    interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    private <T> T tx(Work<T> w) {
        try (Connection c = ds.getConnection()) {
            int isolation = c.getTransactionIsolation();
            c.setAutoCommit(false);
            try {
                T out = w.run(c);
                c.commit();
                return out;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
                c.setTransactionIsolation(isolation);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("The comparison could not reach the database.", e);
        }
    }
}
