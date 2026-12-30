// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.diff.Ref;
import com.ash.suci.diff.Section;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The ripple's types (S16 §0): task kinds spelled as the schema's CHECK; a pin, and only a pin, names its Shelf; a task's detail is canonical
 * JSON of references only (what the schema's refs_only accepts); a run's withheld count stays out of its {@code toString}.
 */
class RippleTypesTest {

    static final UUID DIFF = UUID.fromString("d1ff0000-0000-4000-8000-000000000001"), CARD = UUID.fromString("ca4d0000-0000-4000-8000-000000000001"),
            NODE = UUID.fromString("0de00000-0000-4000-8000-000000000001"), SHELF = UUID.fromString("5e1f0000-0000-4000-8000-000000000001");
    /** refs_only's string and key rules, as db/suci-schema.sql has them. */
    static final Pattern STRING = Pattern.compile("[0-9a-f]{64}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|NUMBERS|TRIPLES|TEXT|ADDED|REMOVED|CHANGED|MOVED|CONTENT|EXTRACTOR"),
            KEY = Pattern.compile("[a-z][a-zA-Z0-9]{0,31}");

    @Test
    void theKindsAreTheSchemas() {
        assertEquals(List.of("ripple.quote", "ripple.citation", "ripple.pin"), java.util.Arrays.stream(TaskKind.values()).map(TaskKind::code).toList());
        assertEquals(TaskKind.PIN, TaskKind.of("ripple.pin"));
        assertThrows(IllegalArgumentException.class, () -> TaskKind.of("review"));
        assertEquals("content.curate", Owner.Curators.PERMISSION);
        assertEquals(5_000, RippleVocabulary.MAX_EDGES);
    }

    @Test
    void aPinAndOnlyAPinNamesItsShelf() {
        assertThrows(IllegalArgumentException.class, () -> new Edge(TaskKind.PIN, NODE, null, CARD, List.of(), List.of(), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new Edge(TaskKind.QUOTE, NODE, SHELF, CARD, List.of(), List.of(), List.of()));
        new Edge(TaskKind.PIN, NODE, SHELF, CARD, List.of(), List.of(), List.of());
    }

    @Test
    void aDetailIsCanonicalJsonOfReferencesOnly() {
        Edge e = new Edge(TaskKind.QUOTE, NODE, null, CARD,
                List.of(new TaskDetail.Item(Section.TRIPLES, 2), new TaskDetail.Item(Section.NUMBERS, 5), new TaskDetail.Item(Section.NUMBERS, 5)),
                List.of(new TaskDetail.FactKey(CARD, 2, 9)), List.of(new Ref.Quad(4, 3, 2, 1)));
        String json = TaskDetail.of(DIFF, e).toJson();
        assertEquals("{\"diff\":\"" + DIFF + "\",\"facts\":[{\"card\":\"" + CARD + "\",\"ordinal\":9,\"tier\":2}],\"items\":[{\"ordinal\":5,\"section\":"
                + "\"NUMBERS\"},{\"ordinal\":2,\"section\":\"TRIPLES\"}],\"quads\":[[4,3,2,1]]}", json, "sorted, each once");
        var strings = Pattern.compile("\"([^\"]*)\"(:?)").matcher(json);
        int seen = 0;
        while (strings.find()) {
            seen++;
            assertTrue((strings.group(2).isEmpty() ? STRING : KEY).matcher(strings.group(1)).matches(), strings.group(1));
        }
        assertTrue(seen > 8);
        assertEquals("{\"facts\":[],\"items\":[],\"quads\":[]}", new TaskDetail(null, List.of(), List.of(), List.of()).toJson(), "after a shred took the diff");
    }

    @Test
    void aRunsWithheldCountStaysOutOfItsToString() {
        RippleRun run = new RippleRun(UUID.randomUUID(), CARD, NODE, DIFF, 17, RunState.DONE, true, 1234, null, null);
        assertFalse(run.toString().contains("1234"), run.toString());
        assertFalse(run.toString().contains("withheld") || run.toString().contains("truncated"), run.toString());
        assertThrows(IllegalArgumentException.class, () -> new RippleRun(UUID.randomUUID(), CARD, NODE, null, 17, RunState.RUNNING, false, 1, null, null),
                "only a finished run has counted");
        assertThrows(IllegalArgumentException.class, () -> new RippleRun(UUID.randomUUID(), CARD, CARD, null, 17, RunState.PENDING, false, 0, null, null));
    }
}
