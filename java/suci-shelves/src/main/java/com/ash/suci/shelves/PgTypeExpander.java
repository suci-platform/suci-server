// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import com.ash.suci.ontology.OntologyModel;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import javax.sql.DataSource;
import org.apache.jena.graph.Triple;

/**
 * Expands a class from the ontology Editions in the catalogue: a new rule against the newest Edition of every ontology, a recompile against
 * the version's pinned {@code compiled_for}. Only an Edition that declares the class (it, or a subclass of it, is a named class there) is
 * pinned. Holds nothing between calls: a rule is compiled once per change, never per card.
 */
public final class PgTypeExpander implements TypeExpander {

    private final DataSource ds;

    public PgTypeExpander(DataSource ds) {
        this.ds = ds;
    }

    @Override
    public Expansion expand(String classIri, List<String> pinned) {
        String sql = pinned.isEmpty()
                ? "SELECT DISTINCT ON (ontology_iri) ontology_iri, version_iri, owl, shacl FROM ontology_editions ORDER BY ontology_iri, published_at DESC, version_iri"
                : "SELECT ontology_iri, version_iri, owl, shacl FROM ontology_editions WHERE version_iri = ANY (?) ORDER BY version_iri";
        Set<String> classes = new TreeSet<>(), editions = new TreeSet<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            if (!pinned.isEmpty()) {
                ps.setArray(1, c.createArrayOf("text", pinned.toArray()));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    OntologyModel m = OntologyModel.compile(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4));
                    Set<String> found = new TreeSet<>();
                    boolean declared = m.classNamed(OntologyModel.localName(classIri)).map(classIri::equals).orElse(false);
                    for (Triple t : m.subClassClosure()) {
                        if (t.getObject().isURI() && t.getObject().getURI().equals(classIri) && t.getSubject().isURI()) {
                            found.add(t.getSubject().getURI());
                            declared = true;
                        }
                        if (t.getSubject().isURI() && t.getSubject().getURI().equals(classIri)) {
                            declared = true;
                        }
                    }
                    if (declared) {
                        found.add(classIri);
                        classes.addAll(found);
                        editions.add(rs.getString(2));
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the ontology Editions could not be read", e);
        }
        if (classes.isEmpty()) {
            throw ShelfException.invalid("No ontology declares the class " + classIri + ".");
        }
        return new Expansion(classes, editions);
    }
}
