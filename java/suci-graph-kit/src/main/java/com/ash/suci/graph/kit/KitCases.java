// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.kit;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The conformance kit's data and cases (moved out of the PostgreSQL provider's tests in Sprint 12, unchanged): the first part's SPARQL
 * cases over five named graphs, and the property-path cases over those and one more graph of chains, cycles and a class tree. Every case is
 * answered by Jena in memory ({@link Oracle}) and by the store under test, which must agree. {@code g4} is the graph a kit run places apart
 * from the others (the PostgreSQL run puts it under another Wing), so a scope can leave it out.
 */
public final class KitCases {

    private KitCases() {
    }

    public static final String PREFIXES = """
            PREFIX ex: <http://ex.org/>
            PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
            PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
            PREFIX xsd: <http://www.w3.org/2001/XMLSchema#>
            """;

    public static final String DATA = PREFIXES + """
            GRAPH <urn:kg:g1> {
              ex:alice a ex:Person ; ex:name "Alice" ; ex:age 30 ; ex:knows ex:bob , ex:carol ; ex:email "alice@x.org" ; ex:height 1.70 ;
                ex:score 8.5e0 ; ex:active true ; ex:born "1995-03-01T10:00:00Z"^^xsd:dateTime ; rdfs:label "Alice"@en , "Alicia"@es .
              ex:bob a ex:Person ; ex:name "Bob" ; ex:age 25 ; ex:knows ex:carol ; ex:active false ; ex:height 1.80 ; ex:score 7.0e0 ;
                rdfs:label "Bob"@en .
              ex:carol a ex:Person ; ex:name "Carol" ; ex:age 35 ; ex:knows ex:alice ; ex:worksFor ex:acme ; rdfs:label "Carol"@en .
            }
            GRAPH <urn:kg:g2> {
              ex:acme a ex:Org ; ex:name "ACME" ; ex:employees 120 ; ex:founded "1990-01-01T00:00:00Z"^^xsd:dateTime ; ex:sector ex:Bank .
              ex:globex a ex:Org ; ex:name "Globex" ; ex:employees 45 ; ex:sector ex:Insurance .
              ex:dave a ex:Person ; ex:name "Dave" ; ex:age 41 ; ex:worksFor ex:globex ; ex:knows ex:alice .
              ex:alice ex:name "Alice" ; ex:knows ex:dave .
            }
            GRAPH <urn:kg:g3> {
              ex:alice ex:address _:addr1 . _:addr1 ex:city "Paris" ; ex:zip "75001" .
              ex:bob ex:address _:addr2 . _:addr2 ex:city "Berlin" .
              ex:x ex:val "10"^^xsd:int . ex:y ex:val 10 . ex:z ex:val 10.0 . ex:w ex:val 1e1 . ex:s1 ex:val "10" .
              ex:u1 ex:val "abc"^^ex:custom . ex:u2 ex:val "abc"^^ex:custom2 .
              ex:t1 ex:tag "hello"@en . ex:t2 ex:tag "hello" . ex:t3 ex:tag "hello"@fr .
            }
            GRAPH <urn:kg:g4> {
              ex:eve a ex:Person ; ex:name "Eve" ; ex:age 28 ; ex:knows ex:bob .
            }
            GRAPH <urn:kg:g5> {
              ex:m1 ex:when "2024-13-45T99:99:99Z"^^xsd:dateTime . ex:m2 ex:when "2024-02-30T10:00:00Z"^^xsd:dateTime .
              ex:m3 ex:when "2020-06-01T00:00:00Z"^^xsd:dateTime .
            }
            """;

    /**
     * The graphs a store's Shelf scope admits ({@link KitStore#shelf}, Sprint 13): every case is run on it too, against the oracle over these
     * graphs only. {@code g2} is left out, so a case that joins across graphs shows a store that reads a graph beyond the Shelf.
     */
    public static final java.util.Set<String> SHELF_GRAPHS = java.util.Set.of("urn:kg:g1", "urn:kg:g3");

    /** The cases: name, query. A name ending in "#size" compares only the number of rows (LIMIT without ORDER BY). */
    public static final Map<String, String> CASES = new LinkedHashMap<>();

    static {
        String[][] c = {
            {"type", "SELECT ?s WHERE { ?s a ex:Person }"},
            {"names, union is a set", "SELECT ?s ?n WHERE { ?s ex:name ?n }"},
            {"everything", "SELECT * WHERE { ?s ?p ?o }"},
            {"knows", "SELECT ?s ?o WHERE { ?s ex:knows ?o }"},
            {"two hops", "SELECT ?a ?c WHERE { ?a ex:knows ?b . ?b ex:knows ?c }"},
            {"triangle", "SELECT ?a ?b ?c WHERE { ?a ex:knows ?b . ?b ex:knows ?c . ?c ex:knows ?a }"},
            {"bound subject", "SELECT ?p WHERE { ex:alice ?p ?o }"},
            {"bound object", "SELECT ?s WHERE { ?s ex:knows ex:alice }"},
            {"hop to literal", "SELECT ?n WHERE { ex:alice ex:knows ?x . ?x ex:name ?n }"},
            {"same variable twice", "SELECT ?x WHERE { ?x ex:knows ?x }"},
            {"unknown predicate", "SELECT ?s WHERE { ?s ex:nope ?o }"},
            {"unknown literal", "SELECT ?s WHERE { ?s ex:name \"Nobody\" }"},
            {"integer constant", "SELECT ?s WHERE { ?s ex:age 30 }"},
            {"graph variable", "SELECT ?g ?s WHERE { GRAPH ?g { ?s a ex:Person } }"},
            {"graph of a triple in two graphs", "SELECT ?g WHERE { GRAPH ?g { ex:alice ex:name \"Alice\" } }"},
            {"named graph", "SELECT ?s WHERE { GRAPH <urn:kg:g2> { ?s ex:name ?n } }"},
            {"unknown graph", "SELECT ?s WHERE { GRAPH <urn:kg:none> { ?s ?p ?o } }"},
            {"graph and predicate variables", "SELECT ?g ?p WHERE { GRAPH ?g { ex:alice ?p ex:dave } }"},
            {"graph clause joined", "SELECT ?s ?g WHERE { ?s ex:worksFor ?o . GRAPH ?g { ?o ex:name ?n } }"},
            {"optional", "SELECT ?s ?n WHERE { ?s a ex:Person OPTIONAL { ?s ex:worksFor ?n } }"},
            {"optional two hops", "SELECT ?s ?c WHERE { ?s a ex:Person OPTIONAL { ?s ex:address ?a . ?a ex:city ?c } }"},
            {"chained optionals", "SELECT ?s ?w ?e WHERE { ?s a ex:Person OPTIONAL { ?s ex:worksFor ?w } OPTIONAL { ?w ex:employees ?e } }"},
            {"optional with filter", "SELECT ?s ?a WHERE { ?s a ex:Person OPTIONAL { ?s ex:age ?a FILTER(?a > 30) } }"},
            {"not bound", "SELECT ?s WHERE { ?s a ex:Person OPTIONAL { ?s ex:worksFor ?w } FILTER(!bound(?w)) }"},
            {"bound", "SELECT ?s ?w WHERE { ?s a ex:Person OPTIONAL { ?s ex:worksFor ?w } FILTER(bound(?w)) }"},
            {"union", "SELECT ?x WHERE { { ?x a ex:Person } UNION { ?x a ex:Org } }"},
            {"union of different variables", "SELECT ?x ?n ?e WHERE { { ?x ex:name ?n } UNION { ?x ex:employees ?e } }"},
            {"union keeps duplicates", "SELECT ?x WHERE { { ?x ex:age 30 } UNION { ?x ex:age 30 } }"},
            {"greater than", "SELECT ?s ?a WHERE { ?s ex:age ?a FILTER(?a > 29) }"},
            {"at least", "SELECT ?s ?a WHERE { ?s ex:age ?a FILTER(?a >= 30) }"},
            {"less than", "SELECT ?s ?a WHERE { ?s ex:age ?a FILTER(?a < 30) }"},
            {"at most", "SELECT ?s ?a WHERE { ?s ex:age ?a FILTER(?a <= 25) }"},
            {"numeric equal", "SELECT ?s ?a WHERE { ?s ex:age ?a FILTER(?a = 35) }"},
            {"numeric not equal", "SELECT ?s ?a WHERE { ?s ex:age ?a FILTER(?a != 35) }"},
            {"and", "SELECT ?s WHERE { ?s ex:age ?a FILTER(?a > 25 && ?a < 40) }"},
            {"or", "SELECT ?s WHERE { ?s ex:age ?a FILTER(?a < 26 || ?a > 40) }"},
            {"not", "SELECT ?s WHERE { ?s ex:age ?a FILTER(!(?a > 30)) }"},
            {"string equal", "SELECT ?s ?n WHERE { ?s ex:name ?n FILTER(?n = \"Alice\") }"},
            {"string not equal", "SELECT ?s ?n WHERE { ?s ex:name ?n FILTER(?n != \"Alice\") }"},
            {"string less", "SELECT ?s ?n WHERE { ?s ex:name ?n FILTER(?n < \"C\") }"},
            {"string greater", "SELECT ?s ?n WHERE { ?s ex:name ?n FILTER(?n > \"Bob\") }"},
            {"lang en", "SELECT ?s ?l WHERE { ?s rdfs:label ?l FILTER(lang(?l) = \"en\") }"},
            {"lang es", "SELECT ?s ?l WHERE { ?s rdfs:label ?l FILTER(lang(?l) = \"es\") }"},
            {"lang not en", "SELECT ?s ?l WHERE { ?s rdfs:label ?l FILTER(lang(?l) != \"en\") }"},
            {"language string equal", "SELECT ?s ?l WHERE { ?s rdfs:label ?l FILTER(?l = \"Alice\"@en) }"},
            {"language string against plain", "SELECT ?s ?l WHERE { ?s rdfs:label ?l FILTER(?l = \"Alice\") }"},
            {"str of language string", "SELECT ?s ?l WHERE { ?s rdfs:label ?l FILTER(str(?l) = \"Alice\") }"},
            {"numbers of every type equal ten", "SELECT ?s ?v WHERE { ?s ex:val ?v FILTER(?v = 10) }"},
            {"numbers above five", "SELECT ?s ?v WHERE { ?s ex:val ?v FILTER(?v > 5) }"},
            {"datatype integer", "SELECT ?s ?v WHERE { ?s ex:val ?v FILTER(datatype(?v) = xsd:integer) }"},
            {"datatype int", "SELECT ?s ?v WHERE { ?s ex:val ?v FILTER(datatype(?v) = xsd:int) }"},
            {"is literal", "SELECT ?s ?v WHERE { ?s ex:val ?v FILTER(isLiteral(?v)) }"},
            {"is IRI", "SELECT ?s ?o WHERE { ?s ex:knows ?o FILTER(isIRI(?o)) }"},
            {"is blank", "SELECT ?s ?a WHERE { ?s ex:address ?a FILTER(isBlank(?a)) }"},
            {"literals anywhere", "SELECT ?s ?o WHERE { ?s ?p ?o FILTER(isLiteral(?o)) }"},
            {"same term integer", "SELECT ?s ?v WHERE { ?s ex:val ?v FILTER(sameTerm(?v, 10)) }"},
            {"same term string", "SELECT ?s ?v WHERE { ?s ex:val ?v FILTER(sameTerm(?v, \"10\")) }"},
            {"IRI equal", "SELECT ?s ?o WHERE { ?s ex:knows ?o FILTER(?o = ex:bob) }"},
            {"IRI not equal", "SELECT ?s ?o WHERE { ?s ex:knows ?o FILTER(?o != ex:bob) }"},
            {"IRI in", "SELECT ?s ?o WHERE { ?s ex:knows ?o FILTER(?o IN (ex:bob, ex:carol)) }"},
            {"IRI not in", "SELECT ?s ?o WHERE { ?s ex:knows ?o FILTER(?o NOT IN (ex:bob, ex:carol)) }"},
            {"numbers in", "SELECT ?s ?a WHERE { ?s ex:age ?a FILTER(?a IN (25, 35, 99)) }"},
            {"numbers not in", "SELECT ?s ?a WHERE { ?s ex:age ?a FILTER(?a NOT IN (25, 35)) }"},
            {"boolean as condition", "SELECT ?s ?b WHERE { ?s ex:active ?b FILTER(?b) }"},
            {"negated boolean", "SELECT ?s ?b WHERE { ?s ex:active ?b FILTER(!?b) }"},
            {"boolean equal", "SELECT ?s ?b WHERE { ?s ex:active ?b FILTER(?b = true) }"},
            {"date-time before", "SELECT ?s ?d WHERE { ?s ex:born ?d FILTER(?d < \"2000-01-01T00:00:00Z\"^^xsd:dateTime) }"},
            {"date-time after", "SELECT ?s ?d WHERE { ?s ex:founded ?d FILTER(?d > \"1980-01-01T00:00:00Z\"^^xsd:dateTime) }"},
            {"decimal", "SELECT ?s ?h WHERE { ?s ex:height ?h FILTER(?h > 1.75) }"},
            {"double", "SELECT ?s ?sc WHERE { ?s ex:score ?sc FILTER(?sc >= 8) }"},
            {"unknown datatype equal", "SELECT ?s ?v WHERE { ?s ex:val ?v FILTER(?v = \"abc\"^^ex:custom) }"},
            {"str of unknown datatype", "SELECT ?s ?v WHERE { ?s ex:val ?v FILTER(str(?v) = \"abc\") }"},
            {"plain string only", "SELECT ?s ?t WHERE { ?s ex:tag ?t FILTER(?t = \"hello\") }"},
            {"str of tags", "SELECT ?s ?t WHERE { ?s ex:tag ?t FILTER(str(?t) = \"hello\") }"},
            {"no language", "SELECT ?s ?t WHERE { ?s ex:tag ?t FILTER(lang(?t) = \"\") }"},
            {"bind datatype", "SELECT ?s ?d WHERE { ?s ex:val ?v BIND(datatype(?v) AS ?d) }"},
            {"bind comparison", "SELECT ?s ?old WHERE { ?s ex:age ?a BIND(?a > 30 AS ?old) }"},
            {"bind IRI", "SELECT ?s ?x WHERE { ?s a ex:Person BIND(ex:fixed AS ?x) }"},
            {"bind new literal", "SELECT ?s ?x WHERE { ?s a ex:Person BIND(\"brand new\" AS ?x) }"},
            {"bind then filter", "SELECT ?s ?y WHERE { ?s ex:age ?a BIND(?a AS ?y) FILTER(?y > 30) }"},
            {"values alone", "SELECT ?x WHERE { VALUES ?x { ex:alice ex:bob ex:zed } }"},
            {"values joined", "SELECT ?x ?n WHERE { VALUES ?x { ex:alice ex:bob ex:zed } ?x ex:name ?n }"},
            {"values with undef", "SELECT ?x ?n WHERE { ?x ex:name ?n VALUES (?x ?n) { (ex:alice \"Alice\") (ex:bob UNDEF) (UNDEF \"Carol\") } }"},
            {"values new terms compared", "SELECT ?v WHERE { VALUES ?v { \"fresh\" 42 } FILTER(?v = 42) }"},
            {"values new strings ordered", "SELECT ?v WHERE { VALUES ?v { \"fresh\" \"older\" } FILTER(?v > \"g\") }"},
            {"distinct predicates", "SELECT DISTINCT ?p WHERE { ?s ?p ?o }"},
            {"distinct subjects", "SELECT DISTINCT ?s WHERE { ?s ex:knows ?o }"},
            {"repeated subjects", "SELECT ?s WHERE { ?s ex:knows ?o }"},
            {"order by number", "SELECT ?s ?a WHERE { ?s ex:age ?a } ORDER BY ?a"},
            {"order by number descending", "SELECT ?s ?a WHERE { ?s ex:age ?a } ORDER BY DESC(?a)"},
            {"order by string", "SELECT ?s ?n WHERE { ?s ex:name ?n } ORDER BY ?n"},
            {"order by string descending", "SELECT ?s ?n WHERE { ?s ex:name ?n } ORDER BY DESC(?n)"},
            {"top two", "SELECT ?s ?a WHERE { ?s ex:age ?a } ORDER BY ?a LIMIT 2"},
            {"page two", "SELECT ?s ?a WHERE { ?s ex:age ?a } ORDER BY ?a LIMIT 2 OFFSET 1"},
            {"offset only", "SELECT ?s ?a WHERE { ?s ex:age ?a } ORDER BY DESC(?a) OFFSET 3"},
            {"distinct ordered", "SELECT DISTINCT ?n WHERE { ?s ex:name ?n } ORDER BY ?n"},
            {"order by decimal", "SELECT ?s ?h WHERE { ?s ex:height ?h } ORDER BY ?h"},
            {"order by date-time", "SELECT ?s ?d WHERE { { ?s ex:born ?d } UNION { ?s ex:founded ?d } } ORDER BY ?d"},
            {"unbound sorts first", "SELECT ?s ?w WHERE { ?s a ex:Person OPTIONAL { ?s ex:worksFor ?w } } ORDER BY ?w ?s"},
            {"limit without order#size", "SELECT ?s WHERE { ?s ex:age ?a } LIMIT 3"},
            {"filter on a hop", "SELECT ?s WHERE { ?s ex:knows ?o . ?o a ex:Person . ?o ex:age ?a FILTER(?a > 30) }"},
            {"union after a hop", "SELECT ?s ?n WHERE { ?s ex:knows ?o . { ?o ex:name ?n } UNION { ?o ex:worksFor ?n } }"},
            {"optional after a hop", "SELECT ?s ?o WHERE { ?s ex:knows ?o . OPTIONAL { ?o ex:worksFor ?w } FILTER(!bound(?w)) }"},
            {"compare two variables", "SELECT ?x ?y WHERE { ?x ex:age ?a . ?y ex:age ?b FILTER(?a < ?b) }"},
            {"same age, different people", "SELECT ?x ?y WHERE { ?x ex:age ?a . ?y ex:age ?a FILTER(?x != ?y) }"},
            {"blank node in the query", "SELECT ?s ?c WHERE { ?s ex:address [ ex:city ?c ] }"},
            {"strings in", "SELECT ?s WHERE { ?s ex:name ?n FILTER(?n IN (\"Alice\", \"Bob\")) }"},
            {"not equal across types", "SELECT ?s ?o WHERE { ?s ex:val ?o FILTER(?o != 10) }"},
            {"optional back edge", "SELECT * WHERE { ?s ex:knows ?o OPTIONAL { ?o ex:knows ?s } }"},
            {"sub-select", "SELECT ?s WHERE { { SELECT ?s WHERE { ?s ex:age ?a } ORDER BY DESC(?a) LIMIT 2 } }"},
            {"number against string", "SELECT ?s ?a WHERE { ?s ex:age ?a FILTER(?a > \"20\") }"},
            {"IRI against literal", "SELECT ?s WHERE { ?s ex:knows ?o FILTER(?o = \"bob\") }"},
            {"unknown datatypes compared", "SELECT ?s ?v WHERE { ?s ex:val ?v FILTER(?v = \"abc\"^^ex:custom2) }"},
            {"effective boolean of a number", "SELECT ?s WHERE { ?s ex:age ?a FILTER(?a) }"},
            {"effective boolean of a string", "SELECT ?s ?n WHERE { ?s ex:name ?n FILTER(?n) }"},
            {"distinct graphs", "SELECT DISTINCT ?g WHERE { GRAPH ?g { ?s ?p ?o } }"},
            {"graph pattern joined with default", "SELECT ?g ?s WHERE { GRAPH ?g { ?s ex:name ?n } ?s ex:age ?a }"},
            {"empty group", "SELECT * WHERE { }"},
            {"filter on unbound variable", "SELECT ?s WHERE { ?s ex:age ?a FILTER(?zz > 3) }"},
            {"bound of a variable never mentioned", "SELECT ?s WHERE { ?s ex:age ?a FILTER(!bound(?zz)) }"},
            {"project a variable never bound", "SELECT ?s ?zz WHERE { ?s ex:age ?a }"},
            {"constant in all three places", "SELECT * WHERE { ex:alice ex:name \"Alice\" }"},
            {"literal as subject", "SELECT ?p WHERE { \"Alice\" ?p ?o }"},
            {"order by expression", "SELECT ?s ?l WHERE { ?s rdfs:label ?l } ORDER BY str(?l) ?s"},
            {"nested optional", "SELECT ?s ?o ?w WHERE { ?s a ex:Person OPTIONAL { ?s ex:knows ?o OPTIONAL { ?o ex:worksFor ?w } } }"},
            {"union inside graph", "SELECT ?g ?x WHERE { GRAPH ?g { { ?x a ex:Org } UNION { ?x ex:age 41 } } }"},
            {"filter inside graph", "SELECT ?g ?s WHERE { GRAPH ?g { ?s ex:age ?a FILTER(?a < 30) } }"},
            // a malformed date-time is not a value: comparing it is an error (the row is dropped), and the query still answers
            {"malformed date-time compared", "SELECT ?s WHERE { ?s ex:when ?d FILTER(?d > \"2000-01-01T00:00:00Z\"^^xsd:dateTime) }"},
            {"malformed date-time not less either", "SELECT ?s WHERE { ?s ex:when ?d FILTER(!(?d > \"2000-01-01T00:00:00Z\"^^xsd:dateTime)) }"},
            {"malformed date-time equals itself as a term", "SELECT ?s WHERE { ?s ex:when ?d FILTER(?d = \"2024-13-45T99:99:99Z\"^^xsd:dateTime) }"},
            {"impossible date-time equals itself as a term", "SELECT ?s WHERE { ?s ex:when ?d FILTER(?d = \"2024-02-30T10:00:00Z\"^^xsd:dateTime) }"},
            {"malformed date-time selected", "SELECT ?s ?d WHERE { ?s ex:when ?d }"},
        };
        for (String[] x : c) {
            if (CASES.put(x[0], x[1]) != null) {
                throw new IllegalStateException("two cases named " + x[0]);
            }
        }
    }

    public static final String[][] ASKS = {
        {"ASK { ex:alice ex:knows ex:bob }", "true"},
        {"ASK { ex:bob ex:knows ex:alice }", "false"},
        {"ASK { ?s ex:age ?a FILTER(?a > 40) }", "true"},
        {"ASK { ?s ex:age ?a FILTER(?a > 100) }", "false"},
        {"ASK { GRAPH <urn:kg:g4> { ?s ?p ?o } }", "true"},
        {"ASK { GRAPH <urn:kg:none> { ?s ?p ?o } }", "false"},
    };

    /**
     * The property-path data: the first part's, with one more graph of chains, cycles and a class tree. Chains are at most eight steps long,
     * the PostgreSQL provider's cap.
     */
    public static final String PATH_DATA = DATA + """
            GRAPH <urn:kg:g6> {
              ex:n1 ex:next ex:n2 . ex:n2 ex:next ex:n3 . ex:n3 ex:next ex:n4 . ex:n4 ex:next ex:n5 . ex:n5 ex:next ex:n6 .
              ex:n6 ex:next ex:n7 . ex:n7 ex:next ex:n8 . ex:n8 ex:next ex:n9 .
              ex:n3 ex:alt ex:n7 . ex:n5 ex:back ex:n2 .
              ex:r1 ex:loop ex:r2 . ex:r2 ex:loop ex:r3 . ex:r3 ex:loop ex:r1 . ex:r1 ex:loop ex:r1 .
              ex:acme ex:partOf ex:holding . ex:holding ex:partOf ex:group . ex:globex ex:partOf ex:group . ex:holding ex:name "Holding" .
              ex:Bank rdfs:subClassOf ex:FinancialInstitution . ex:FinancialInstitution rdfs:subClassOf ex:Org .
              ex:Insurance rdfs:subClassOf ex:FinancialInstitution .
              ex:bob ex:knows ex:eve .
            }
            """;

    public static final Map<String, String> PATH_CASES = new LinkedHashMap<>();

    static {
        String[][] c = {
            {"one or more", "SELECT ?x WHERE { ex:n1 ex:next+ ?x }"},
            {"zero or more", "SELECT ?x WHERE { ex:n1 ex:next* ?x }"},
            {"zero or one", "SELECT ?x WHERE { ex:n1 ex:next? ?x }"},
            {"to a constant", "SELECT ?x WHERE { ?x ex:next+ ex:n5 }"},
            {"zero or more to a constant", "SELECT ?x WHERE { ?x ex:next* ex:n5 }"},
            {"both ends constant, reached", "SELECT * WHERE { ex:n1 ex:next+ ex:n9 }"},
            {"both ends constant, not reached", "SELECT * WHERE { ex:n9 ex:next+ ex:n1 }"},
            {"zero steps to itself", "SELECT * WHERE { ex:n4 ex:next* ex:n4 }"},
            {"zero steps from an unknown node", "SELECT ?x WHERE { ex:nowhere ex:next* ?x }"},
            {"zero or one from an unknown node", "SELECT ?x WHERE { ex:nowhere ex:next? ?x }"},
            {"one or more from an unknown node", "SELECT ?x WHERE { ex:nowhere ex:next+ ?x }"},
            {"unknown predicate repeated", "SELECT ?x WHERE { ex:n1 ex:nope* ?x }"},
            {"unknown predicate to an unknown node", "SELECT ?x WHERE { ?x ex:nope* ex:nowhere }"},
            {"both ends unbound", "SELECT ?x ?y WHERE { ?x ex:next+ ?y }"},
            {"cycle", "SELECT ?x WHERE { ex:r1 ex:loop+ ?x }"},
            {"back to itself", "SELECT ?x WHERE { ?x ex:loop+ ?x }"},
            {"self loop zero or more", "SELECT ?x WHERE { ex:r1 ex:loop* ?x }"},
            {"inverse", "SELECT ?x WHERE { ex:n3 ^ex:next ?x }"},
            {"inverse unbound", "SELECT ?x ?y WHERE { ?x ^ex:knows ?y }"},
            {"inverse repeated", "SELECT ?x WHERE { ex:n5 (^ex:next)+ ?x }"},
            {"repeat inverted", "SELECT ?x WHERE { ex:n5 ^(ex:next+) ?x }"},
            {"sequence", "SELECT ?x ?y WHERE { ?x ex:knows/ex:knows ?y }"},
            {"sequence to a literal", "SELECT ?n WHERE { ex:alice ex:knows/ex:name ?n }"},
            {"sequence of three", "SELECT ?x WHERE { ex:n1 ex:next/ex:next/ex:next ?x }"},
            {"sequence unbound to a literal", "SELECT ?x ?n WHERE { ?x ex:knows/ex:name ?n }"},
            {"alternative", "SELECT ?x WHERE { ex:alice (ex:knows|ex:worksFor) ?x }"},
            {"alternative keeps duplicates", "SELECT ?x WHERE { ex:n3 (ex:next|ex:alt|ex:next) ?x }"},
            {"alternative unbound", "SELECT ?x ?y WHERE { ?x (ex:worksFor|ex:partOf) ?y }"},
            {"alternative repeated", "SELECT ?x WHERE { ex:n1 (ex:next|ex:alt)+ ?x }"},
            {"alternative with a back edge", "SELECT ?x WHERE { ex:n1 (ex:next|ex:back)+ ?x }"},
            {"sequence then repeat", "SELECT ?p ?o WHERE { ?p ex:worksFor/ex:partOf* ?o }"},
            {"repeat then sequence", "SELECT ?x ?n WHERE { ?x ex:partOf*/ex:name ?n }"},
            {"class closure", "SELECT ?c WHERE { ex:Bank rdfs:subClassOf* ?c }"},
            {"class closure upwards", "SELECT ?c WHERE { ?c rdfs:subClassOf+ ex:Org }"},
            {"sector and its classes", "SELECT ?s ?c WHERE { ?s ex:sector/rdfs:subClassOf* ?c }"},
            {"joined with a pattern", "SELECT ?s ?x WHERE { ?s a ex:Person . ?s ex:knows+ ?x }"},
            {"zero or more after a pattern", "SELECT ?s ?x WHERE { ?s a ex:Person . ?s ex:knows* ?x }"},
            {"zero or more into a pattern's object", "SELECT ?x ?o WHERE { ?o a ex:Org . ?x ex:partOf* ?o }"},
            {"zero or more between two patterns", "SELECT ?x ?y WHERE { ?x ex:worksFor ?z . ?z ex:partOf* ?y . ?y ex:name ?n }"},
            {"in a named graph", "SELECT ?x WHERE { GRAPH <urn:kg:g6> { ex:n1 ex:next+ ?x } }"},
            {"in a graph without the edges", "SELECT ?x WHERE { GRAPH <urn:kg:g1> { ex:n1 ex:next+ ?x } }"},
            {"zero steps in a graph without the edges", "SELECT ?x WHERE { GRAPH <urn:kg:g1> { ex:n1 ex:next* ?x } }"},
            {"in an unknown graph", "SELECT ?x WHERE { GRAPH <urn:kg:none> { ex:n1 ex:next* ?x } }"},
            {"with a graph variable", "SELECT ?g ?x WHERE { GRAPH ?g { ex:alice ex:knows+ ?x } }"},
            {"zero steps in every graph", "SELECT ?g ?x WHERE { GRAPH ?g { ex:alice ex:knows? ?x } }"},
            {"graph variable, both ends unbound", "SELECT ?g ?x ?y WHERE { GRAPH ?g { ?x ex:knows/ex:knows ?y } }"},
            {"graph variable, to a constant", "SELECT ?g ?x WHERE { GRAPH ?g { ?x ex:knows+ ex:carol } }"},
            {"across graphs in the union", "SELECT ?x WHERE { ex:dave ex:knows+ ?x }"},
            {"in an optional", "SELECT ?s ?x WHERE { ?s a ex:Org OPTIONAL { ?s ex:partOf+ ?x } }"},
            {"in a union", "SELECT ?x WHERE { { ex:n1 ex:next? ?x } UNION { ex:r1 ex:loop ?x } }"},
            {"filtered", "SELECT ?x WHERE { ex:n1 ex:next+ ?x FILTER(?x != ex:n5) }"},
            {"distinct ends of a sequence", "SELECT DISTINCT ?y WHERE { ?x ex:knows/ex:knows ?y }"},
            {"ordered", "SELECT ?x WHERE { ex:n1 ex:next* ?x } ORDER BY ?x"},
            {"limited#size", "SELECT ?x WHERE { ex:n1 ex:next+ ?x } LIMIT 3"},
            // SELECT * would show Jena's own hidden variables of a sequence, so the end is selected by name
            {"eight steps", "SELECT ?x WHERE { ex:n1 ex:next/ex:next/ex:next/ex:next/ex:next/ex:next/ex:next/ex:next ?x }"},
            {"repeat of a repeat", "SELECT ?x WHERE { ex:n1 (ex:next+)* ?x }"},
            {"optional of a repeat", "SELECT ?x WHERE { ex:n2 (ex:next+)? ?x }"},
            {"repeat of a sequence", "SELECT ?x WHERE { ex:n1 (ex:next/ex:next)+ ?x }"},
            {"repeat of a sequence with an optional step", "SELECT ?x WHERE { ex:n1 (ex:next/ex:next?)+ ?x }"},
            {"optional step then a link", "SELECT ?x WHERE { ex:n2 ex:next?/ex:alt ?x }"},
            {"zero or more then a link, from a constant", "SELECT ?n WHERE { ex:alice ex:knows*/ex:name ?n }"},
            {"two optional steps", "SELECT ?x WHERE { ex:n1 ex:next?/ex:next? ?x }"},
            {"to itself after a pattern", "SELECT ?x WHERE { ?x a ex:Person . ?x ex:knows+ ?x }"},
            {"to a literal", "SELECT ?x WHERE { ?x ex:knows*/ex:age 25 }"},
            {"inverse of a sequence", "SELECT ?x WHERE { ex:group ^(ex:worksFor/ex:partOf+) ?x }"},
            {"inverse inside a sequence", "SELECT ?x ?y WHERE { ?x ex:knows/^ex:knows ?y }"},
            {"bound after the path", "SELECT ?x ?n WHERE { ex:n1 ex:next+ ?x . ?x ex:alt ?n }"},
            {"values into a path", "SELECT ?s ?x WHERE { VALUES ?s { ex:n7 ex:r2 ex:zed } ?s (ex:next|ex:loop)* ?x }"},
            {"literal start", "SELECT ?x WHERE { \"Alice\" ex:knows* ?x }"},
        };
        for (String[] x : c) {
            if (PATH_CASES.put(x[0], x[1]) != null) {
                throw new IllegalStateException("two cases named " + x[0]);
            }
        }
    }

    public static final String[][] PATH_ASKS = {
        {"ASK { ex:n1 ex:next+ ex:n9 }", "true"},
        {"ASK { ex:n9 ex:next* ex:n1 }", "false"},
        {"ASK { ex:r1 ex:loop+ ex:r1 }", "true"},
        {"ASK { ex:r1 ex:loop+ ex:n1 }", "false"},
        {"ASK { GRAPH <urn:kg:none> { ex:a ex:p* ex:a } }", "false"},
        {"ASK { ex:n4 ex:next* ex:n4 }", "true"},
    };
}
