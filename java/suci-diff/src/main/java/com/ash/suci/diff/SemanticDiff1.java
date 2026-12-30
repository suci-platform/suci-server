// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/**
 * {@code semantic-diff-1} (S16 §1): the text first aligned by passage hash ({@link TextDiff}), the numbers then paired with that alignment
 * ({@link NumberPairs}), the triples compared as sets ({@link TripleDiff}); shown numbers first, then triples, then text.
 *
 * <ul>
 * <li><b>Extractor-only.</b> When the whole text is unchanged (no text item), every triple that differs is the reading's, not the
 * document's: cause EXTRACTOR. Numbers are judged passage by passage ({@link NumberPairs}).</li>
 * <li><b>Order.</b> Side a is the earlier Edition. Asked the other way round, the diff is worked out the right way round and given as its
 * mirror, so (b, a) is always the mirror of (a, b).</li>
 * <li><b>The hash.</b> SHA-256 of a canonical line per item (section, ordinal, kind, cause, under, the two references) after one line naming
 * the algorithm and its two flags: references only, so the hash is a fingerprint of ordinals, hashes and ids, never of text.</li>
 * </ul>
 * No model, no clock, no randomness, no setting. Stateless: one instance serves every thread.
 */
public final class SemanticDiff1 implements SemanticDiff {

    /** The one instance; it holds nothing. */
    public static final SemanticDiff1 INSTANCE = new SemanticDiff1();

    private SemanticDiff1() {
    }

    @Override
    public String algo() {
        return ALGO;
    }

    @Override
    public DiffResult diff(Side a, Side b, Terms terms) {
        if (a.version() > b.version()) {
            return mirror(diff(b, a, terms));
        }
        if (a.passages().size() > Caps.MAX_PASSAGES || b.passages().size() > Caps.MAX_PASSAGES) {
            return DiffResult.tooLarge();
        }
        List<Side.Passage> pa = byOrdinal(a.passages()), pb = byOrdinal(b.passages());
        TextDiff.Result text = TextDiff.diff(pa, pb);
        boolean textUnchanged = text.items().isEmpty();
        List<NumberPairs.Pending> numbers = NumberPairs.diff(pa, pb, a.facts(), b.facts(), text, textUnchanged);
        TripleDiff.Result triples = TripleDiff.diff(a.quads(), b.quads(), terms);

        List<DiffItem> items = new ArrayList<>(numbers.size() + triples.items().size() + text.items().size());
        for (int k = 0; k < numbers.size(); k++) {
            NumberPairs.Pending p = numbers.get(k);
            items.add(new DiffItem(Section.NUMBERS, k, p.kind(), p.cause(), p.a() == null ? null : p.a().ref(), p.b() == null ? null : p.b().ref(),
                    p.parent() < 0 ? null : p.parent()));
        }
        // the reading's only when the text is the same and something that reads it moved: the facts' extractors or a tier's run
        boolean moved = !extractors(a).equals(extractors(b)) || terms.runsDiffer();
        Cause tripleCause = textUnchanged && moved ? Cause.EXTRACTOR : Cause.CONTENT;
        for (int k = 0; k < triples.items().size(); k++) {
            TripleDiff.Pending p = triples.items().get(k);
            items.add(new DiffItem(Section.TRIPLES, k, p.kind(), tripleCause, p.a(), p.b(), null));
        }
        for (int k = 0; k < text.items().size(); k++) {
            TextDiff.Pending p = text.items().get(k);
            items.add(new DiffItem(Section.TEXT, k, p.kind(), Cause.CONTENT, p.a() < 0 ? null : pa.get(p.a()).ref(), p.b() < 0 ? null : pb.get(p.b()).ref(),
                    null));
        }
        boolean ontologies = !a.ontologyVersions().equals(b.ontologyVersions());
        return done(items, text.coarse() || triples.coarse(), ontologies);
    }

    private static java.util.Set<String> extractors(Side s) {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (Side.Fact f : s.facts()) {
            out.add(f.extractor());
        }
        return out;
    }

    /** A finished diff of these items: their counts and their hash. */
    static DiffResult done(List<DiffItem> items, boolean coarse, boolean ontologiesDiffer) {
        return new DiffResult(DiffState.DONE, coarse, ontologiesDiffer, sha256(items, coarse, ontologiesDiffer), Counts.of(items), items);
    }

    /** The diff the other way round: every item mirrored, the hash worked out again over the mirrored items. */
    public static DiffResult mirror(DiffResult r) {
        if (r.state() != DiffState.DONE) {
            return r;
        }
        List<DiffItem> items = new ArrayList<>(r.items().size());
        r.items().forEach(i -> items.add(i.mirror()));
        return done(items, r.coarse(), r.ontologiesDiffer());
    }

    /** The diff's SHA-256: one line naming the algorithm and its flags, then one line per item in order. References only. */
    public static String sha256(List<DiffItem> items, boolean coarse, boolean ontologiesDiffer) {
        StringBuilder sb = new StringBuilder(64 + items.size() * 48);
        sb.append(ALGO).append('|').append(coarse ? 1 : 0).append('|').append(ontologiesDiffer ? 1 : 0).append('\n');
        for (DiffItem i : items) {
            sb.append(i.section().name()).append('|').append(i.ordinal()).append('|').append(i.kind().name()).append('|').append(i.cause().name())
                    .append('|').append(i.under() == null ? "-" : i.under().toString()).append('|');
            ref(sb, i.a());
            sb.append('|');
            ref(sb, i.b());
            sb.append('\n');
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sb.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from this Java runtime.", e);
        }
    }

    private static void ref(StringBuilder sb, Ref r) {
        switch (r) {
            case null -> sb.append('-');
            case Ref.Fact f -> sb.append('f').append(f.tier()).append('.').append(f.ordinal());
            case Ref.Quad q -> sb.append('q').append(q.graph()).append('.').append(q.subject()).append('.').append(q.predicate()).append('.').append(q.object());
            case Ref.Passage p -> sb.append('p').append(p.ordinal()).append('.').append(p.chunkSha256());
        }
    }

    private static List<Side.Passage> byOrdinal(List<Side.Passage> ps) {
        List<Side.Passage> out = new ArrayList<>(ps);
        out.sort(Comparator.comparingInt(Side.Passage::ordinal));
        return out;
    }
}
