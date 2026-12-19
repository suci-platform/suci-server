// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.graph;

import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.ontology.OntologyModel;
import com.ash.suci.ontology.ShaclGate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * An Edition's data graph, from what Tier 1 found in its front matter (Sprint 8). The subject is the Edition's IRI; {@code type:} names its
 * class (the class with that local name in a bound ontology); every other key becomes the property of that local name where a bound
 * ontology declares one, else {@code urn:suci:fm:<key>}, which no shape allows, so a closed shape refuses it. Values take their datatype
 * from the property's {@code rdfs:range}; an enumeration's text becomes the member {@code sh:in} lists ({@code BANK} for
 * {@code suci:Sector.BANK}); a value of a class-ranged property becomes a resource of that class, named inside the Edition.
 *
 * <p>No blank nodes; the quads are sorted by their N-Quads lines, and {@code graphSha256} is the SHA-256 of those lines: the same front
 * matter against the same ontology Editions always gives the same graph and the same hash.
 */
public final class EditionGraphBuilder {

    /** Front-matter keys that steer Sūci and are not data about the Edition. */
    public static final java.util.Set<String> SYSTEM_KEYS = java.util.Set.of("type");

    public static final String RDF_TYPE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";
    private static final String XSD = "http://www.w3.org/2001/XMLSchema#";
    private static final Pattern MIDNIGHT = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})T00:00(?::00(?:\\.0+)?)?Z");
    private static final Pattern ABSOLUTE_IRI = Pattern.compile("[A-Za-z][A-Za-z0-9+.-]*:[^\\s<>\"{}|^`\\\\]+");

    /** What the front matter says the Edition is. */
    public enum Typed {
        /** {@code type:} names a class of a bound ontology. */
        CLASS,
        /** No {@code type:}: the Edition is no instance of any class, and no shape targets it. */
        UNTYPED,
        /** {@code type:} names nothing a bound ontology declares. */
        UNKNOWN_CLASS
    }

    /** The graph: its quads (sorted), their SHA-256, what {@code type:} gave, and the class (when found). */
    public record Built(Term.Iri edition, List<Quad> quads, String graphSha256, Typed typed, String typeGiven, String classIri) {
    }

    private EditionGraphBuilder() {
    }

    /**
     * {@code frontMatter}: key to value as Tier 1 found them (strings, numbers, booleans, lists, maps); {@code bound}: the ontology Editions
     * bound where the Edition lives, in ontology IRI order (the first that declares a name wins).
     */
    public static Built build(String editionIri, Map<String, Object> frontMatter, List<OntologyModel> bound) {
        Term.Iri e = new Term.Iri(editionIri);
        List<Quad> quads = new ArrayList<>();
        Object type = frontMatter.get("type");
        Typed typed = Typed.UNTYPED;
        String classIri = null;
        if (type != null) {
            Optional<String> c = type instanceof String s ? bound.stream().map(m -> m.classNamed(s.strip())).flatMap(Optional::stream).findFirst()
                    : Optional.empty();
            if (c.isPresent()) {
                typed = Typed.CLASS;
                classIri = c.get();
                quads.add(new Quad(e, e, new Term.Iri(RDF_TYPE), new Term.Iri(classIri)));
            } else {
                typed = Typed.UNKNOWN_CLASS;
            }
        }
        for (String key : new TreeSet<>(frontMatter.keySet())) {
            if (SYSTEM_KEYS.contains(key)) {
                continue;
            }
            Object v = frontMatter.get(key);
            List<?> values = v instanceof List<?> l ? l : v == null ? List.of() : List.of(v);
            OntologyModel.Slot slot = bound.stream().map(m -> m.slot(key)).flatMap(Optional::stream).findFirst().orElse(null);
            Term.Iri p = new Term.Iri(slot != null ? slot.iri() : ShaclGate.FM + encode(key));
            for (Object x : values) {
                if (x == null) {
                    continue;
                }
                String text = text(x);
                if (slot == null) {
                    quads.add(new Quad(e, e, p, Term.Literal.of(text)));
                    continue;
                }
                switch (slot.kind()) {
                    case LITERAL -> quads.add(new Quad(e, e, p, literal(text, slot.datatype())));
                    case ENUM -> quads.add(new Quad(e, e, p, slot.members().getOrDefault(text.strip(), Term.Literal.of(text))));
                    case OBJECT -> {
                        Term.Iri o = ABSOLUTE_IRI.matcher(text).matches() ? new Term.Iri(text)
                                : new Term.Iri(editionIri + "#" + encode(key) + "=" + encode(text.strip()));
                        quads.add(new Quad(e, e, p, o));
                        quads.add(new Quad(e, o, new Term.Iri(RDF_TYPE), new Term.Iri(slot.rangeClass())));
                    }
                }
            }
        }
        List<Quad> sorted = sorted(quads);
        return new Built(e, sorted, sha256(sorted), typed, type == null ? null : text(type), classIri);
    }

    /** The quads in canonical order (by N-Quads line), duplicates removed. */
    public static List<Quad> sorted(List<Quad> quads) {
        return quads.stream().distinct().sorted(Comparator.comparing(NQuads::line)).toList();
    }

    /** The SHA-256 of the quads' N-Quads lines, in the order given. */
    public static String sha256(List<Quad> sorted) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            for (Quad q : sorted) {
                d.update((NQuads.line(q) + "\n").getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(d.digest());
        } catch (NoSuchAlgorithmException x) {
            throw new IllegalStateException(x);
        }
    }

    private static Term.Literal literal(String text, String datatype) {
        String lex = text;
        if ((XSD + "date").equals(datatype)) {
            var m = MIDNIGHT.matcher(text.strip());
            if (m.matches()) {                                         // YAML read 2026-01-31 as a date; Tier 1 wrote it as midnight UTC
                lex = m.group(1);
            }
        }
        return new Term.Literal(lex, new Term.Iri(datatype == null ? XSD + "string" : datatype), null);
    }

    /** A value as text: scalars as written; a list or map (never valid for a scalar slot) as its Java form, so it fails the check visibly. */
    private static String text(Object x) {
        return String.valueOf(x);
    }

    /** Percent-encodes all but RFC 3986's unreserved characters, so any key or value makes a valid IRI. */
    static String encode(String s) {
        StringBuilder b = new StringBuilder();
        for (byte x : s.getBytes(StandardCharsets.UTF_8)) {
            int c = x & 0xff;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || "-._~".indexOf(c) >= 0) {
                b.append((char) c);
            } else {
                b.append('%').append(String.format("%02X", c));
            }
        }
        return b.toString();
    }
}
