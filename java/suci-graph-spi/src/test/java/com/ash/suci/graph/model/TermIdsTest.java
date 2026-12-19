// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.model;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Fixed vectors for the term keys. Any other implementation (the bulk loader, another provider, a script) must give exactly these: the
 * vectors were computed independently of this class (Python's hashlib over the canonical form written out by hand). Columns: the term,
 * its canonical bytes (hex), {@code term_hash} (hex) and {@code term_id}.
 */
class TermIdsTest {

    private static final HexFormat HEX = HexFormat.of();
    private static final Term.Iri XSD_INTEGER = new Term.Iri("http://www.w3.org/2001/XMLSchema#integer");

    record Vector(Term term, String canonical, String hash, long id) {
    }

    static final List<Vector> VECTORS = List.of(
            new Vector(new Term.Iri("https://example.org/a"),
                    "010000001568747470733a2f2f6578616d706c652e6f72672f610000000000000000",
                    "245517660b89b1cf3d070428c5d4dad4", 1309012242716743911L),
            new Vector(Term.Literal.of("https://example.org/a"),
                    "030000001568747470733a2f2f6578616d706c652e6f72672f6100000027687474703a2f2f7777772e77332e6f72672f323030312f584d4c536368656d6123737472696e6700000000",
                    "7f5f11f9c3d5597e0e269f9ba3996c7c", 4589037165017214143L),
            new Vector(new Term.Literal("https://example.org/a", Term.Literal.LANG_STRING, "EN"),
                    "030000001568747470733a2f2f6578616d706c652e6f72672f6100000035687474703a2f2f7777772e77332e6f72672f313939392f30322f32322d7264662d73796e7461782d6e73236c616e67537472696e6700000002656e",
                    "9ec4c04386499e7ced8b75d4f83eb80b", 5720240174838107966L),
            new Vector(new Term.BlankNode("b0"), "020000000262300000000000000000", "3079b231acff29efa3dbeaab53da4572", 1746509456214037751L),
            new Vector(new Term.Literal("42", XSD_INTEGER, null),
                    "0300000002343200000028687474703a2f2f7777772e77332e6f72672f323030312f584d4c536368656d6123696e746567657200000000",
                    "c659df5f765dcc0965608e5e5b36fc3c", 7146350246768862724L),
            // NFC "Sūci é" and the same text decomposed (u + combining macron): different code points, different terms
            new Vector(Term.Literal.of("Sūci é"),
                    "030000000853c5ab636920c3a900000027687474703a2f2f7777772e77332e6f72672f323030312f584d4c536368656d6123737472696e6700000000",
                    "7d1329bb4c65cf49dea492418855d3e3", 4506296581857929124L),
            new Vector(Term.Literal.of("Sūci é"),
                    "03000000095375cc84636920c3a900000027687474703a2f2f7777772e77332e6f72672f323030312f584d4c536368656d6123737472696e6700000000",
                    "ec936e99d0a157fc0910b3ccdb21af98", 8523545310718372862L),
            new Vector(Term.Literal.of(""),
                    "030000000000000027687474703a2f2f7777772e77332e6f72672f323030312f584d4c536368656d6123737472696e6700000000",
                    "523e554072dddfd267cb8e346dd7b762", 2963133947479781353L));

    @Test
    void theFixedVectorsHold() {
        for (Vector v : VECTORS) {
            assertEquals(v.canonical(), HEX.formatHex(TermIds.canonical(v.term())), () -> "canonical " + v.term());
            assertEquals(v.hash(), HEX.formatHex(TermIds.hash(v.term())), () -> "hash " + v.term());
            assertEquals(v.id(), TermIds.id(v.term()), () -> "id " + v.term());
            TermIds.Key k = TermIds.key(v.term());
            assertEquals(v.id(), k.id());
            assertArrayEquals(HEX.parseHex(v.hash()), k.hash());
            assertEquals(v.id(), TermIds.idOf(k.hash()), "the id follows from term_hash alone");
        }
    }

    @Test
    void aQuotedTripleHashesItsPartsCanonicalForms() {
        Term.QuotedTriple q = new Term.QuotedTriple(new Term.Iri("https://example.org/s"), new Term.Iri("https://example.org/p"), Term.Literal.of("o"));
        assertEquals("fa4e9048d2bcd956260d879f43a15dd1", HEX.formatHex(TermIds.hash(q)));
        assertEquals(9018256100056525995L, TermIds.id(q));
    }

    @Test
    void theSameTextAsIriLiteralAndLanguageLiteralGivesThreeTerms() {
        String text = "https://example.org/a";
        Set<Long> ids = List.<Term>of(new Term.Iri(text), Term.Literal.of(text), new Term.Literal(text, Term.Literal.LANG_STRING, "en"),
                new Term.Literal(text, Term.Literal.LANG_STRING, "de"), new Term.BlankNode("x"), new Term.Literal(text, XSD_INTEGER, null))
                .stream().map(TermIds::id).collect(Collectors.toSet());
        assertEquals(6, ids.size());
    }

    @Test
    void idsAreNeverNegativeAndTheRawPartsAgreeWithTheModel() {
        for (Vector v : VECTORS) {
            assertTrue(v.id() >= 0);
        }
        for (int i = 0; i < 2000; i++) {
            assertTrue(TermIds.id(Term.Literal.of("n" + i)) >= 0);
        }
        assertArrayEquals(TermIds.canonical(new Term.Literal("x", Term.Literal.LANG_STRING, "en-gb")),
                TermIds.canonical(TermIds.LITERAL, "x", Term.Literal.LANG_STRING.value(), "EN-GB"));
        assertArrayEquals(TermIds.canonical(new Term.Iri("urn:x:y")), TermIds.canonical(TermIds.IRI, "urn:x:y", null, null));
    }

    @Test
    void lengthPrefixesKeepFieldBoundaries() {
        // "ab" + datatype "c..." must not equal "a" + datatype "bc..."
        assertNotEquals(HEX.formatHex(TermIds.canonical(TermIds.LITERAL, "ab", "urn:c", null)),
                HEX.formatHex(TermIds.canonical(TermIds.LITERAL, "a", "burn:c", null)));
    }

    @Test
    void badPartsAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> TermIds.canonical(TermIds.LITERAL, "x", null, null));
        assertThrows(IllegalArgumentException.class, () -> TermIds.canonical(TermIds.IRI, "urn:x", "urn:dt", null));
        assertThrows(IllegalArgumentException.class, () -> TermIds.canonical((byte) 4, "x", null, null));
        assertThrows(IllegalArgumentException.class, () -> TermIds.canonical(Term.Literal.of("lone \uD800 surrogate")));
    }
}
