// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.graph.GraphQueries;
import com.ash.suci.dock.extract.Extract;
import com.ash.suci.dock.extract.Tier1;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * The concepts a query names, by the dictionary the Dock reads documents with, and those one step from them in the Domain KGs the caller may
 * read. The graph is asked through {@link GraphQueries}, the one door to it, so its scope, limits and audit hold here too.
 */
@Component
public class QueryConcepts {

    private static final int MOST = 200;
    private static final String CURIE = "suci:", VOCABULARY = "urn:suci:vocab:";
    private static final Pattern IRI = Pattern.compile("[A-Za-z][A-Za-z0-9+.-]*:[^\\s<>\"{}|\\\\^`]+");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Tier1 dictionary;
    private final GraphQueries graph;

    public QueryConcepts(Tier1 dictionary, GraphQueries graph) {
        this.dictionary = dictionary;
        this.graph = graph;
    }

    /** As the dictionary writes them, which is how the documents' terms are recorded. */
    Set<String> in(String query) {
        return dictionary.extract(query).extracts().stream().filter(e -> e.kind() == Extract.Kind.TERM).map(Extract::label).collect(Collectors.toCollection(TreeSet::new));
    }

    /** Those one statement away from {@code concepts}, either way; none when the graph is too busy or slow, for a reader is waiting. */
    Set<String> near(String who, Set<String> concepts, Instant validAt, Instant knownAt, int millis) {
        String values = concepts.stream().map(c -> c.startsWith(CURIE) ? VOCABULARY + c.substring(CURIE.length()) : c).filter(c -> IRI.matcher(c).matches())
                .map(c -> "<" + c + ">").collect(Collectors.joining(" "));
        Set<String> out = new TreeSet<>();
        if (values.isEmpty()) {
            return out;
        }
        JsonNode rows;
        try {
            rows = JSON.valueToTree(graph.query(who, new GraphQueries.Request("SELECT DISTINCT ?n WHERE { VALUES ?q { " + values + " } { ?q ?p ?n } UNION { ?n ?p ?q } }",
                    validAt, knownAt, null, GraphQueries.Graphs.DOMAIN, List.of(), MOST, millis, "search", 0))).at("/results/bindings");
        } catch (SuciException e) {
            return out;
        }
        for (JsonNode r : rows) {
            if (r.at("/n/type").asText().equals("uri")) {
                String n = r.at("/n/value").asText();
                out.add(n.startsWith(VOCABULARY) ? CURIE + n.substring(VOCABULARY.length()) : n);
            }
        }
        out.removeAll(concepts);
        return out;
    }
}
