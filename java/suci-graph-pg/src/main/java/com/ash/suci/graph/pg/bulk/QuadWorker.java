// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.bulk;

import com.ash.suci.graph.model.TermIds;
import com.ash.suci.graph.pg.BlankNodes;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.ToLongFunction;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.lang.LabelToNode;
import org.apache.jena.riot.system.StreamRDF;
import org.apache.jena.sparql.core.Quad;
import org.postgresql.PGConnection;

/**
 * One parser thread: reads its share of the file with RIOT, hashes every term ({@link TermIds}), and streams two binary COPYs on its own
 * connections: the statements (four ids and the transaction time) and, in the first pass, the terms it has not just sent. Terms go in
 * about once each ({@link TermSeen}); the database makes them exactly one row each afterwards.
 */
final class QuadWorker implements Callable<QuadWorker.Result> {

    record Result(long quads) {
    }

    /** A term whose computed id is shared with another term: told apart by the second half of its hash. */
    record Key(long id, long check) {
    }

    private final Connection quadConn;
    private final Connection termConn;          // null in a pass that only sends statements
    private final String quadSql;
    private final String termSql;
    private final java.util.function.Supplier<InputStream> input;
    private final ToLongFunction<String> graphIds;
    private final String defaultGraph;
    private final Map<Key, Long> remap;         // null: every term keeps its computed id
    private final long txFromMicros;
    private final MessageDigest sha;
    private final TermSeen seen;
    private final String fileTag;               // this file's blank nodes are its own: no other file's _:b0 is one of them
    private final Map<String, Long> graphCache = new HashMap<>();
    private final Map<String, String> blankPrefix = new HashMap<>();
    private final Map<String, long[]> datatypes = new HashMap<>();   // IRI -> {id, check}; its term is sent once per worker
    private CopyBuffer quads;
    private CopyBuffer terms;
    private long count;

    QuadWorker(Connection quadConn, String quadSql, Connection termConn, String termSql, java.util.function.Supplier<InputStream> input,
            ToLongFunction<String> graphIds, String defaultGraph, Map<Key, Long> remap, long txFromMicros, TermSeen seen, String fileTag) {
        this.quadConn = quadConn;
        this.quadSql = quadSql;
        this.termConn = termConn;
        this.termSql = termSql;
        this.input = input;
        this.graphIds = graphIds;
        this.defaultGraph = defaultGraph;
        this.remap = remap;
        this.txFromMicros = txFromMicros;
        this.seen = seen;
        this.fileTag = fileTag;
        try {
            this.sha = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from this Java runtime", e);
        }
    }

    @Override
    public Result call() throws Exception {
        try (quadConn; Connection tc = termConn; InputStream in = input.get()) {
            try {
                quadConn.setAutoCommit(false);
                quads = new CopyBuffer(quadConn.unwrap(PGConnection.class).getCopyAPI().copyIn(quadSql));
                if (tc != null) {
                    tc.setAutoCommit(false);
                    terms = new CopyBuffer(tc.unwrap(PGConnection.class).getCopyAPI().copyIn(termSql));
                }
                RDFParser.create().source(in).lang(Lang.NQUADS).labelToNode(LabelToNode.createUseLabelEncoded()).build().parse(new Sink());
                quads.finish();
                quadConn.commit();
                if (terms != null) {
                    terms.finish();
                    tc.commit();
                }
                return new Result(count);
            } finally {
                // An open COPY holds the connection: a pool's rollback on close would wait for it for ever.
                cancel(quads);
                cancel(terms);
            }
        } catch (RuntimeException e) {
            if (e instanceof IllegalArgumentException || e instanceof org.apache.jena.riot.RiotException) {
                throw new IOException(e.getMessage(), e);
            }
            throw e;
        }
    }

    private static void cancel(CopyBuffer copy) {
        if (copy != null) {
            copy.cancelIfOpen();
        }
    }

    private final class Sink implements StreamRDF {
        @Override
        public void start() {
        }

        @Override
        public void triple(Triple t) {
            add(defaultGraph, t.getSubject(), t.getPredicate(), t.getObject());
        }

        @Override
        public void quad(Quad q) {
            Node g = q.getGraph();
            if (Quad.isDefaultGraph(g)) {
                add(defaultGraph, q.getSubject(), q.getPredicate(), q.getObject());
            } else if (g.isURI()) {
                add(g.getURI(), q.getSubject(), q.getPredicate(), q.getObject());
            } else {
                throw new IllegalArgumentException("a graph name must be an IRI: " + g);
            }
        }

        @Override
        public void base(String base) {
        }

        @Override
        public void version(String version) {
        }

        @Override
        public void prefix(String prefix, String iri) {
        }

        @Override
        public void finish() {
        }
    }

    private void add(String graph, Node s, Node p, Node o) {
        try {
            Long g = graphCache.get(graph);
            if (g == null) {
                g = graphIds.applyAsLong(graph);
                graphCache.put(graph, g);
                blankPrefix.put(graph, BlankNodes.prefix(graph));
                term(NodeFactory.createURI(graph));          // GRAPH ?g reads a graph's IRI from the dictionary, like any term
            }
            String scope = blankPrefix.get(graph);
            long si = term(s.isBlank() ? blank(scope, s) : s);
            long pi = term(p);
            long oi = term(o.isBlank() ? blank(scope, o) : o);
            quads.row(5);
            quads.int8(g);
            quads.int8(si);
            quads.int8(pi);
            quads.int8(oi);
            quads.timestamp(txFromMicros);
            count++;
            quads.flushIfFull();
            if (terms != null) {
                terms.flushIfFull();
            }
        } catch (SQLException e) {
            throw new java.io.UncheckedIOException(new IOException(e.getMessage(), e));
        }
    }

    /**
     * A blank node as stored: the file's tag, then the graph's prefix in front ({@link BlankNodes}, as the transactional writer stores
     * them). A label that already carries the graph's prefix was read out of this store, and is kept as it is.
     */
    private Node blank(String graphPrefix, Node b) {
        String label = b.getBlankNodeLabel();
        return NodeFactory.createBlankNode(label.startsWith(graphPrefix) ? label : BlankNodes.scoped(graphPrefix, fileTag + label));
    }

    /** The id the statement will carry for this term, sending the term itself to the dictionary staging table in the first pass. */
    private long term(Node n) {
        byte kind;
        String lexical;
        String datatype = null;
        String lang = null;
        if (n.isURI()) {
            kind = TermIds.IRI;
            lexical = n.getURI();
        } else if (n.isBlank()) {
            kind = TermIds.BLANK;
            lexical = n.getBlankNodeLabel();
        } else if (n.isLiteral()) {
            kind = TermIds.LITERAL;
            lexical = n.getLiteralLexicalForm();
            datatype = n.getLiteralDatatypeURI();
            String l = n.getLiteralLanguage();
            lang = l == null || l.isEmpty() ? null : l;
        } else {
            throw new IllegalArgumentException("RDF-star (a quoted triple) is not loaded by the bulk loader: " + n);
        }
        byte[] d = sha.digest(TermIds.canonical(kind, lexical, datatype, lang));
        long id = TermIds.idOf(d);
        long check = ByteBuffer.wrap(d, 8, 8).getLong();
        if (terms != null && seen.firstTime(id, check)) {
            sendTerm(id, kind, lexical, datatype, lang, d);
        }
        if (remap != null) {
            Long assigned = remap.get(new Key(id, check));
            if (assigned != null) {
                return assigned;
            }
        }
        return id;
    }

    private void sendTerm(long id, byte kind, String lexical, String datatype, String lang, byte[] digest) {
        long[] dt = null;
        if (kind == TermIds.LITERAL) {
            dt = datatypes.get(datatype);
            if (dt == null) {
                byte[] dd = sha.digest(TermIds.canonical(TermIds.IRI, datatype, null, null));
                dt = new long[] {TermIds.idOf(dd), ByteBuffer.wrap(dd, 8, 8).getLong()};
                datatypes.put(datatype, dt);
                if (seen.firstTime(dt[0], dt[1])) {
                    row(dt[0], TermIds.IRI, datatype, null, 0, null, dd);
                }
            }
        }
        row(id, kind, lexical, dt == null ? null : dt[0], dt == null ? 0 : dt[1], lang, digest);
    }

    private void row(long id, byte kind, String lexical, Long datatypeId, long dtCheck, String lang, byte[] digest) {
        terms.row(7);
        terms.int8(id);
        terms.int2(kind);
        terms.text(lexical);
        if (datatypeId == null) {
            terms.nul();
            terms.nul();
        } else {
            terms.int8(datatypeId);
            terms.int8(dtCheck);
        }
        if (lang == null) {
            terms.nul();
        } else {
            terms.text(lang.toLowerCase(java.util.Locale.ROOT));
        }
        terms.bytea(java.util.Arrays.copyOf(digest, TermIds.HASH_BYTES));
    }
}
