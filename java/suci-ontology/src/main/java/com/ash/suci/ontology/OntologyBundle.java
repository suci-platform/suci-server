// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ontology;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.RiotException;
import org.apache.jena.shared.JenaException;
import org.apache.jena.riot.system.ErrorHandler;
import org.apache.jena.sparql.graph.GraphFactory;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;

/**
 * An ontology Edition as the compiler bundles it ({@code suci-ontology-bundle/1}, built by suci-packs' {@code compile_ontology.py}):
 * the LinkML source and the OWL and SHACL compiled from it (Turtle), with the SHA-256 of each text. {@link #check} is what the server
 * accepts: every hash holds, the OWL and the SHACL parse as Turtle, and the OWL declares {@code <ontologyIri> a owl:Ontology ;
 * owl:versionIRI <versionIri>}.
 */
public record OntologyBundle(String ontologyIri, String versionIri, String version, String title, String linkml, String owl, String shacl,
        String linkmlSha256, String owlSha256, String shaclSha256) {

    public static final String FORMAT = "suci-ontology-bundle/1";

    /** The largest bundle accepted, in bytes (8 MiB). */
    public static final int MAX_BYTES = 8 * 1024 * 1024;

    /** A bundle refused, with one plain sentence saying why. */
    public static final class Refused extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        public Refused(String message) {
            super(message);
        }
    }

    /** Checks the bundle's fields (as read from its JSON); refuses it with one sentence when anything fails. */
    public static OntologyBundle check(String format, String ontologyIri, String versionIri, String version, String title, String linkml, String owl,
            String shacl, Map<String, String> sha256) {
        if (!FORMAT.equals(format)) {
            throw new Refused("the bundle's format is not " + FORMAT + ".");
        }
        for (String[] t : new String[][] {{"ontologyIri", ontologyIri}, {"versionIri", versionIri}, {"version", version}, {"title", title},
                {"linkml", linkml}, {"owl", owl}, {"shacl", shacl}}) {
            if (t[1] != null && t[1].indexOf('\u0000') >= 0) {
                throw new Refused("the bundle's " + t[0] + " holds a NUL character, which no text may hold.");
            }
        }
        iri("ontologyIri", ontologyIri);
        iri("versionIri", versionIri);
        text("version", version, 200);
        text("title", title, 500);
        for (String[] t : new String[][] {{"linkml", linkml}, {"owl", owl}, {"shacl", shacl}}) {
            if (t[1] == null || t[1].isBlank()) {
                throw new Refused("the bundle has no " + t[0] + " text.");
            }
            String given = sha256 == null ? null : sha256.get(t[0]);
            if (given == null || !given.equals(sha256(t[1]))) {
                throw new Refused("the SHA-256 of the " + t[0] + " text does not match the bundle's sha256." + t[0] + ".");
            }
        }
        Graph g = turtle("OWL", owl, versionIri);
        Node ont = NodeFactory.createURI(ontologyIri);
        if (!g.contains(ont, RDF.type.asNode(), OWL2.Ontology.asNode())) {
            throw new Refused("the OWL does not declare <" + ontologyIri + "> a owl:Ontology.");
        }
        if (!g.contains(ont, OWL2.versionIRI.asNode(), NodeFactory.createURI(versionIri))) {
            throw new Refused("the OWL does not give <" + ontologyIri + "> the owl:versionIRI <" + versionIri + ">.");
        }
        coreOnly(turtle("SHACL", shacl, versionIri));
        return new OntologyBundle(ontologyIri, versionIri, version.strip(), title.strip(), linkml, owl, shacl, sha256.get("linkml"), sha256.get("owl"),
                sha256.get("shacl"));
    }

    /** SHACL-SPARQL and SHACL-JS constraints, which the gate never runs: they would let an ontology execute queries or code on the server. */
    private static final java.util.Set<String> BEYOND_CORE = java.util.Set.of("sparql", "js", "jsFunctionName", "jsLibrary", "jsLibraryURL",
            "select", "ask", "SPARQLConstraint", "SPARQLConstraintComponent", "SPARQLTarget", "SPARQLTargetType", "JSConstraint",
            "JSConstraintComponent", "JSTarget", "JSTargetType", "JSFunction", "JSLibrary");

    /** Refuses shapes that use anything beyond SHACL Core (sh:sparql, sh:js and their kin), as a predicate or as a type. */
    public static void coreOnly(Graph shapes) {
        String sh = "http://www.w3.org/ns/shacl#";
        shapes.find().forEachRemaining(t -> {
            for (Node n : new Node[] {t.getPredicate(), t.getObject()}) {
                if (n.isURI() && n.getURI().startsWith(sh) && BEYOND_CORE.contains(n.getURI().substring(sh.length()))) {
                    throw new Refused("the SHACL uses sh:sparql or sh:js, and only SHACL Core is accepted.");
                }
            }
        });
    }

    /** The lowercase hex SHA-256 of a text's UTF-8 bytes. */
    public static String sha256(String text) {
        return sha256(text.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The text parsed as Turtle (relative IRIs against {@code base}); warnings are ignored, the first error refuses it. */
    private static Graph turtle(String what, String text, String base) {
        Graph g = GraphFactory.createDefaultGraph();
        try {
            RDFParser.create().fromString(text).lang(Lang.TURTLE).base(base).errorHandler(QUIET).parse(g);
        } catch (JenaException e) {                                          // RiotException, IRIException and the rest of Jena's
            String m = e.getMessage() == null ? "it could not be read" : e.getMessage().strip().replaceAll("\\s+", " ");
            throw new Refused("the " + what + " is not valid Turtle: " + (m.endsWith(".") ? m : m + "."));
        } catch (StackOverflowError e) {
            throw new Refused("the " + what + " is nested too deeply to read.");
        }
        return g;
    }

    /** Warnings are not reasons to refuse; errors stop the parse with their position. */
    private static final ErrorHandler QUIET = new ErrorHandler() {
        @Override
        public void warning(String message, long line, long col) {
        }

        @Override
        public void error(String message, long line, long col) {
            throw new RiotException(at(message, line, col));
        }

        @Override
        public void fatal(String message, long line, long col) {
            throw new RiotException(at(message, line, col));
        }
    };

    private static String at(String message, long line, long col) {
        return line > 0 ? "line " + line + ", column " + col + ": " + message : message;
    }

    private static void iri(String what, String iri) {
        text(what, iri, 2000);
        try {
            URI u = new URI(iri);
            if (!u.isAbsolute()) {
                throw new Refused("the bundle's " + what + " is not an absolute IRI: " + iri + ".");
            }
        } catch (java.net.URISyntaxException e) {
            throw new Refused("the bundle's " + what + " is not an IRI: " + iri + ".");
        }
    }

    private static void text(String what, String value, int max) {
        if (value == null || value.isBlank()) {
            throw new Refused("the bundle has no " + what + ".");
        }
        if (value.length() > max) {
            throw new Refused("the bundle's " + what + " is longer than " + max + " characters.");
        }
    }
}
