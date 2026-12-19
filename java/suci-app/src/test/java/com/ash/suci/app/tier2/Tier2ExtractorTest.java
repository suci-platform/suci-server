// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.persistence.PgDock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class Tier2ExtractorTest {

    static final UUID CARD = UUID.fromString("00000000-0000-0000-0000-0000000000c1");
    static final String EDITION = "urn:dn:cn=Policy,ou=Risk,o=Bank@1";
    static final List<String> LABELS = List.of("organisation", "location", "person");

    static Tier2Settings settings(int windowWords, int batch, List<String> labels, String pin) {
        return new Tier2Settings(List.of(), "127.0.0.1:1", labels, 0.5, pin, windowWords, 2, Duration.ofSeconds(5), 2, Duration.ofMillis(10), batch);
    }

    static Tier2Extractor over(FakeExtractServer s, Tier2Settings settings) {
        return new Tier2Extractor(Tier2ClientTest.client(s, settings.concurrency(), settings.deadline(), settings.attempts()), settings);
    }

    @Test
    void offsetsAreJavaCharsEvenAfterCharactersOutsideTheBmp() throws Exception {
        String doc = "😀 Deutsche Bank AG and Zoë Ångström met 😀😀 Müller in Frankfurt.";
        try (FakeExtractServer s = new FakeExtractServer().start(0)) {
            var r = over(s, settings(384, 8, LABELS, "")).extract(doc, CARD, EDITION);
            assertEquals(4, r.rows().size());
            for (PgDock.Extraction e : r.rows()) {
                String[] span = e.spanRef().substring("char=".length()).split(",");
                String at = doc.substring(Integer.parseInt(span[0]), Integer.parseInt(span[1]));
                assertTrue(e.valueJson().contains("\"text\":\"" + at + "\""), e.spanRef() + " " + e.valueJson());
                assertEquals(2, e.tier());
                assertEquals("ENTITY", e.kind());
            }
            assertEquals("char=3,19", r.rows().get(0).spanRef(), "after one emoji (2 chars) and a space");
            assertEquals(List.of("organisation", "person", "person", "location"), r.rows().stream().map(PgDock.Extraction::label).toList());
        }
    }

    @Test
    void windowsOfAWholeDocumentGiveOffsetsInTheDocumentAndTheSameRowsHoweverTheyAreBatched() throws Exception {
        StringBuilder b = new StringBuilder();
        for (int p = 0; p < 30; p++) {
            b.append("Paragraph ").append(p).append(" tells that Deutsche Bank AG opened an office in Frankfurt for Müller.\n\n");
        }
        String doc = b.toString();
        try (FakeExtractServer s = new FakeExtractServer().start(0); FakeExtractServer other = new FakeExtractServer().start(0)) {
            var a = over(s, settings(16, 1, LABELS, "")).extract(doc, CARD, EDITION);
            var c = over(other, settings(16, 7, LABELS, "")).extract(doc, CARD, EDITION);
            assertEquals(90, a.rows().size());
            assertTrue(a.windows() > 10);
            assertEquals(a.resultSha256(), c.resultSha256(), "another worker process, another batch size");
            assertEquals(a.sliceSha256(), c.sliceSha256());
            assertEquals(a.quads(), c.quads());
            for (PgDock.Extraction e : a.rows()) {
                String[] span = e.spanRef().substring("char=".length()).split(",");
                assertTrue(e.valueJson().contains(doc.substring(Integer.parseInt(span[0]), Integer.parseInt(span[1]))));
            }
            assertTrue(s.passageWords.stream().allMatch(w -> w <= 16), "no window past its size: " + s.passageWords);
            for (int i = 1; i < a.rows().size(); i++) {
                assertEquals(i, a.rows().get(i).ordinal());
            }
        }
    }

    @Test
    void mentionsAreQuadsOfTheCardsOwnSliceAndConformToTheClosedShape() throws Exception {
        try (FakeExtractServer s = new FakeExtractServer().start(0)) {
            var r = over(s, settings(384, 8, LABELS, "")).extract("Deutsche Bank AG, Frankfurt.", CARD, EDITION);
            assertEquals("urn:kg:mentions/" + CARD, r.graph());
            assertEquals(12, r.quads().size());
            assertTrue(r.quads().stream().allMatch(q -> q.graph().value().equals(r.graph())));
            Term.Iri m0 = new Term.Iri(EDITION + "#m0");
            assertTrue(r.quads().contains(new Quad(new Term.Iri(r.graph()), m0, new Term.Iri("urn:suci:vocab:label"), Term.Literal.of("organisation"))));
            assertTrue(r.quads().contains(new Quad(new Term.Iri(r.graph()), m0, new Term.Iri("http://www.w3.org/ns/prov#wasGeneratedBy"),
                    new Term.Iri("urn:suci:software:tier2/" + r.fingerprint()))));
            assertTrue(r.quads().stream().noneMatch(q -> q.predicate().value().endsWith("#type")
                    && !q.object().equals(new Term.Iri("urn:suci:vocab:Mention"))), "never typed with an ontology class");
            assertEquals(List.of(), MentionShape.violations(r.quads()));

            List<Quad> typed = new ArrayList<>(r.quads());
            typed.add(new Quad(new Term.Iri(r.graph()), m0, new Term.Iri("http://www.w3.org/1999/02/22-rdf-syntax-ns#type"),
                    new Term.Iri("https://ns.example/Organisation")));
            List<Quad> extra = new ArrayList<>(r.quads());
            extra.add(new Quad(new Term.Iri(r.graph()), m0, new Term.Iri("urn:suci:vocab:sameAs"), Term.Literal.of("x")));
            assertFalse(MentionShape.violations(extra).isEmpty(), "the shape is closed");
            List<Quad> noScore = r.quads().stream().filter(q -> !q.predicate().value().endsWith("score") || !q.subject().equals(m0)).toList();
            assertFalse(MentionShape.violations(noScore).isEmpty(), "a score is required");
            assertFalse(MentionShape.violations(typed).isEmpty(), "an ontology class is refused");
        }
    }

    @Test
    void theFingerprintFollowsTheRuntimeLabelsThresholdAndChunker() throws Exception {
        try (FakeExtractServer s = new FakeExtractServer().start(0)) {
            String base = over(s, settings(384, 8, LABELS, "")).extract("Frankfurt", CARD, EDITION).fingerprint();
            assertEquals(base, over(s, settings(384, 3, LABELS, "")).extract("Frankfurt", CARD, EDITION).fingerprint(), "batching is not a fact of the result");
            assertNotEquals(base, over(s, settings(200, 8, LABELS, "")).extract("Frankfurt", CARD, EDITION).fingerprint());
            assertNotEquals(base, over(s, settings(384, 8, List.of("location", "person", "organisation"), "")).extract("Frankfurt", CARD, EDITION).fingerprint());
            s.model = "d".repeat(64);
            assertNotEquals(base, over(s, settings(384, 8, LABELS, "")).extract("Frankfurt", CARD, EDITION).fingerprint());
        }
    }

    @Test
    void aModelThatIsNotThePinnedOneIsRefused() throws Exception {
        try (FakeExtractServer s = new FakeExtractServer().start(0)) {
            var e = assertThrows(Tier2Client.Refused.class, () -> over(s, settings(384, 8, LABELS, "c".repeat(64))).extract("Frankfurt", CARD, EDITION));
            assertTrue(e.getMessage().contains("not the pinned"), e.getMessage());
            s.maxTokens = 100;
            assertThrows(Tier2Client.Refused.class, () -> over(s, settings(384, 8, LABELS, "")).extract("Frankfurt", CARD, EDITION));
        }
    }

    @Test
    void aDocumentWithNoMentionsGivesNoRowsAndNoQuads() throws Exception {
        try (FakeExtractServer s = new FakeExtractServer().start(0)) {
            var r = over(s, settings(384, 8, LABELS, "")).extract("Nothing here.", CARD, EDITION);
            assertTrue(r.rows().isEmpty() && r.quads().isEmpty());
            assertEquals(1, r.windows());
        }
    }
}
