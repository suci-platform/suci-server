// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The closed rule tree: what parses, what is refused (in one sentence), the canonical form and its hash, and that the SQL stays local. */
class ShelfRuleTest {

    static final String UNDER = "{\"under\":[\"ou=Risk,o=Bank\"]}";

    static ShelfException refused(String json) {
        return assertThrows(ShelfException.class, () -> ShelfRule.parse(json));
    }

    @Test
    void everyAtomParses() {
        ShelfRule r = ShelfRule.parse("{\"and\":[" + UNDER + ",{\"or\":[{\"meta\":{\"source\":\"collected\",\"key\":\"doc_type\",\"op\":\"eq\",\"value\":\"policy\"}},"
                + "{\"classification\":[\"PUBLIC\",\"INTERNAL\"]},{\"fact\":{\"kind\":\"AMOUNT\",\"currency\":\"USD\",\"op\":\"gt\",\"value\":1000}},"
                + "{\"type\":\"https://example.org/onto#Policy\"},{\"validatedAgainst\":\"https://example.org/onto\"},"
                + "{\"effectiveBetween\":{\"from\":\"2027-01-01T00:00:00Z\"}},{\"not\":{\"meta\":{\"source\":\"extracted\",\"key\":\"x\",\"op\":\"exists\"}}}]}]}");
        ShelfRule.And and = assertInstanceOf(ShelfRule.And.class, r);
        assertEquals(1, ShelfRule.topUnder(r).size());
        assertEquals(CallNumber.parse("ou=Risk,o=Bank"), ShelfRule.topUnder(and).getFirst().nodes().getFirst().callNumber());
    }

    @Test
    void theTreeIsClosed() {
        assertEquals(ShelfException.Kind.INVALID, refused("{\"sparql\":\"ASK {}\"}").kind());
        assertEquals("A rule has no atom named 'search'.", refused("{\"and\":[" + UNDER + ",{\"search\":\"x\"}]}").getMessage());
        assertEquals("A rule needs an under at its top level.", refused("{\"meta\":{\"source\":\"collected\",\"key\":\"k\",\"op\":\"exists\"}}").getMessage());
        assertEquals("A rule needs an under at its top level.", refused("{\"or\":[" + UNDER + "," + UNDER + "]}").getMessage());
        refused("{\"and\":[" + UNDER + ",{\"meta\":{\"source\":\"collected\",\"key\":\"k\",\"op\":\"eq\"}}]}");
        refused("{\"and\":[" + UNDER + ",{\"meta\":{\"source\":\"collected\",\"key\":\"a.b c\",\"op\":\"exists\"}}]}");
        refused("{\"and\":[" + UNDER + ",{\"meta\":{\"source\":\"other\",\"key\":\"k\",\"op\":\"exists\"}}]}");
        refused("{\"and\":[" + UNDER + ",{\"fact\":{\"op\":\"gt\",\"value\":\"big\"}}]}");
        refused("{\"and\":[" + UNDER + ",{\"meta\":{\"source\":\"collected\",\"key\":\"k\",\"op\":\"exists\",\"other\":1}}]}");
        refused("{\"under\":[\"not a call number\"]}");
        refused("{\"under\":[]}");
        refused("not json");
        refused("{\"under\":[\"o=Bank\"],\"or\":[]}");
    }

    @Test
    void atMost32NodesAnd6Deep() {
        StringBuilder wide = new StringBuilder("{\"and\":[" + UNDER);
        for (int k = 0; k < 30; k++) {
            wide.append(",{\"classification\":[\"PUBLIC\"]}");
        }
        ShelfRule.parse(wide + "]}");                                       // 32 nodes
        assertEquals("A rule has at most 32 nodes.", refused(wide + ",{\"classification\":[\"X\"]}]}").getMessage());
        String deep = "{\"classification\":[\"PUBLIC\"]}";
        for (int k = 0; k < 4; k++) {
            deep = "{\"not\":" + deep + "}";
        }
        ShelfRule.parse("{\"and\":[" + UNDER + "," + deep + "]}");          // depth 6
        assertEquals("A rule is at most 6 levels deep.", refused("{\"and\":[" + UNDER + ",{\"not\":" + deep + "}]}").getMessage());
    }

    @Test
    void theCanonicalFormIsStoredByNodeIdAndHashedStably() {
        UUID risk = UUID.randomUUID();
        ShelfRule authored = ShelfRule.parse("{ \"and\" : [ " + UNDER + ", {\"meta\":{\"value\":12.50,\"op\":\"lt\",\"key\":\"k\",\"source\":\"collected\"}} ] }");
        assertThrows(IllegalStateException.class, () -> ShelfRule.canonical(authored));
        ShelfRule resolved = ShelfRule.mapNodes(authored, n -> new ShelfRule.NodeRef(n.callNumber(), risk));
        String canonical = ShelfRule.canonical(resolved);
        assertEquals("{\"and\":[{\"under\":[{\"node\":\"" + risk + "\"}]},{\"meta\":{\"source\":\"collected\",\"key\":\"k\",\"op\":\"lt\",\"value\":12.5}}]}", canonical);
        ShelfRule stored = ShelfRule.parse(canonical);
        assertEquals(canonical, ShelfRule.canonical(stored));
        assertEquals(ShelfRule.sha256(canonical), ShelfRule.sha256(ShelfRule.canonical(stored)));
        assertEquals(List.of(risk), ShelfRule.nodeIds(stored));
        assertTrue(ShelfRule.display(stored, id -> CallNumber.parse("ou=Moved,o=Bank")).contains("\"ou=Moved,o=Bank\""), "an editor reads current names");
    }

    @Test
    void theCompiledSqlIsLocalAndBindsEveryValue() {
        UUID risk = UUID.randomUUID();
        ShelfRule r = ShelfRule.mapNodes(ShelfRule.parse("{\"and\":[" + UNDER + ",{\"meta\":{\"source\":\"collected\",\"key\":\"k\",\"op\":\"eq\","
                + "\"value\":\"x'); DROP TABLE shelves; --\"}},{\"type\":\"https://e.org/o#C\"}]}"), n -> new ShelfRule.NodeRef(n.callNumber(), risk));
        RuleSql.Compiled k = RuleSql.compile(r, (c, p) -> new TypeExpander.Expansion(Set.of(c, "https://e.org/o#D"), Set.of("https://e.org/o/1")), List.of());
        String sql = k.sql("cc");
        assertFalse(sql.contains("DROP"), "values are parameters");
        assertFalse(sql.contains("reader_edition"), "the matcher never asks which Edition a reader sees");
        for (String other : List.of("chunk", "domain_kgs", "search", "publication_log")) {
            assertFalse(sql.contains(other), "no atom reads " + other);
        }
        assertEquals(List.of(risk), k.roots());
        assertEquals(List.of("https://e.org/o/1"), k.compiledFor());
        assertEquals(sql.chars().filter(ch -> ch == '?').count(), k.params().size());
    }
}
