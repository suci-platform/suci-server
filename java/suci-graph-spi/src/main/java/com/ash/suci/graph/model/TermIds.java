// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.model;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Locale;

/**
 * A term's dictionary keys ({@code suci.rdf_terms}), computed from the term alone, so every writer, the bulk loader and every provider agree
 * without asking the database (schema 0.17.0).
 *
 * <p><b>Canonical form</b> (the bytes hashed; this definition is fixed: changing it changes every stored id):
 * <ol>
 * <li>one byte, the kind: 1 IRI, 2 blank node, 3 literal, 4 quoted triple (as {@code rdf_terms.kind});</li>
 * <li>three fields, always all three, each a 4-byte big-endian length followed by that many bytes of UTF-8:
 * the lexical form (the IRI, the blank label, the literal's lexical form), the datatype IRI (literals only; empty otherwise) and the
 * language tag (rdf:langString only, in lower case; empty otherwise).</li>
 * </ol>
 * A quoted triple's three fields are the canonical forms of its subject, predicate and object instead. There is no Unicode normalisation:
 * two strings that differ in code points are different terms. A string that is not valid UTF-16 (a lone surrogate) is refused rather than
 * replaced, so no two terms can share bytes.
 *
 * <p><b>Keys:</b> {@code digest} = SHA-256 of the canonical form; {@code term_hash} = its first 16 bytes, the authority for equality;
 * {@code term_id} = its first 63 bits as a non-negative long. When another term already holds a computed id (a collision, about one in
 * 2<sup>63</sup> per pair), the newcomer takes an id from {@code rdf_term_collision_seq} (negative) instead; so an id must be looked up by
 * hash, never assumed, before it is written into a quad.
 */
public final class TermIds {

    public static final byte IRI = 1;
    public static final byte BLANK = 2;
    public static final byte LITERAL = 3;
    public static final byte QUOTED = 4;

    /** Length of {@code term_hash}, bytes. */
    public static final int HASH_BYTES = 16;

    /** The keys of one term. */
    public record Key(long id, byte[] hash) {
        public Key {
            hash = hash.clone();
        }

        @Override
        public byte[] hash() {
            return hash.clone();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Key k && k.id == id && Arrays.equals(k.hash, hash);
        }

        @Override
        public int hashCode() {
            return Long.hashCode(id);
        }

        @Override
        public String toString() {
            return "Key[" + id + ", " + java.util.HexFormat.of().formatHex(hash) + "]";
        }
    }

    private TermIds() {
    }

    /** The canonical bytes of a term. */
    public static byte[] canonical(Term t) {
        return switch (t) {
            case Term.Iri i -> canonical(IRI, i.value(), null, null);
            case Term.BlankNode b -> canonical(BLANK, b.label(), null, null);
            case Term.Literal l -> canonical(LITERAL, l.lexical(), l.datatype().value(), l.lang());
            case Term.QuotedTriple q -> {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                out.write(QUOTED);
                field(out, canonical(q.subject()));
                field(out, canonical(q.predicate()));
                field(out, canonical(q.object()));
                yield out.toByteArray();
            }
        };
    }

    /**
     * The canonical bytes from the parts as a parser gives them (no {@link Term} needed: the bulk loader's path). {@code datatype} and
     * {@code lang} may be null (written empty); {@code lang} is put in lower case. For a quoted triple use {@link #canonical(Term)}.
     */
    public static byte[] canonical(byte kind, String lexical, String datatype, String lang) {
        if (kind < IRI || kind > LITERAL) {
            throw new IllegalArgumentException("kind " + kind + ": 1 IRI, 2 blank node or 3 literal here");
        }
        if (lexical == null) {
            throw new IllegalArgumentException("a term has a lexical form");
        }
        if (kind == LITERAL && (datatype == null || datatype.isEmpty())) {
            throw new IllegalArgumentException("a literal has a datatype");
        }
        if (kind != LITERAL && (datatype != null || lang != null)) {
            throw new IllegalArgumentException("only a literal has a datatype or a language tag");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(16 + lexical.length() + (datatype == null ? 0 : datatype.length()));
        out.write(kind);
        field(out, utf8(lexical));
        field(out, datatype == null ? new byte[0] : utf8(datatype));
        field(out, lang == null ? new byte[0] : utf8(lang.toLowerCase(Locale.ROOT)));
        return out.toByteArray();
    }

    /** SHA-256 of the canonical bytes. */
    public static byte[] digest(byte[] canonical) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(canonical);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from this Java runtime", e);
        }
    }

    /** {@code term_hash}: the first 16 bytes of the digest. */
    public static byte[] hash(Term t) {
        return Arrays.copyOf(digest(canonical(t)), HASH_BYTES);
    }

    /** The computed {@code term_id}: the first 63 bits of the digest. */
    public static long id(Term t) {
        return idOf(digest(canonical(t)));
    }

    /** Both keys, hashing once. */
    public static Key key(Term t) {
        return keyOf(canonical(t));
    }

    /** Both keys of canonical bytes. */
    public static Key keyOf(byte[] canonical) {
        byte[] d = digest(canonical);
        return new Key(idOf(d), Arrays.copyOf(d, HASH_BYTES));
    }

    /** The computed id from a digest or a {@code term_hash} (both start with the same 8 bytes): the first 63 bits, so never negative. */
    public static long idOf(byte[] digestOrHash) {
        if (digestOrHash.length < 8) {
            throw new IllegalArgumentException("need at least 8 bytes");
        }
        return ByteBuffer.wrap(digestOrHash, 0, 8).getLong() >>> 1;
    }

    private static void field(ByteArrayOutputStream out, byte[] bytes) {
        out.write(bytes.length >>> 24);
        out.write(bytes.length >>> 16);
        out.write(bytes.length >>> 8);
        out.write(bytes.length);
        out.writeBytes(bytes);
    }

    private static byte[] utf8(String s) {
        try {
            ByteBuffer b = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(s));
            byte[] out = new byte[b.remaining()];
            b.get(out);
            return out;
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("not valid Unicode (a lone surrogate?): refused rather than replaced", e);
        }
    }
}
