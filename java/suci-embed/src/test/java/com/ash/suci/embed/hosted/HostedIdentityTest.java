// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed.hosted;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** A hosted model's identity (design §2): canonical whatever order or spacing it is read back in, its hash, and what Sūci will not run. */
class HostedIdentityTest {

    static final String WRITTEN = "{\"kind\":\"hosted\",\"protocol\":\"openai-embeddings/1\",\"family\":\"azure-openai\",\"model\":\"text-embedding-3-small\","
            + "\"revision\":\"1\",\"dimensions\":512,\"sendDimensions\":true,\"normalise\":\"client\",\"queryPrefix\":\"\",\"passagePrefix\":\"\","
            + "\"maxInputChars\":8000,\"rounding\":\"fp16\"}";
    /** The same document as PostgreSQL's jsonb gives it back: keys by length, then bytes, with spaces. */
    static final String FROM_JSONB = "{\"kind\": \"hosted\", \"model\": \"text-embedding-3-small\", \"family\": \"azure-openai\", \"revision\": \"1\", "
            + "\"protocol\": \"openai-embeddings/1\", \"rounding\": \"fp16\", \"normalise\": \"client\", \"dimensions\": 512, \"queryPrefix\": \"\", "
            + "\"maxInputChars\": 8000, \"passagePrefix\": \"\", \"sendDimensions\": true}";

    @Test
    void theHashIsTheCanonicalDocumentsWhateverTheOrderAndSpacing() {
        HostedIdentity a = HostedIdentity.parse(WRITTEN), b = HostedIdentity.parse(FROM_JSONB);
        assertEquals(a.canonical(), b.canonical());
        assertEquals(a.sha256(), b.sha256());
        assertTrue(a.sha256().matches("[0-9a-f]{64}"));
        assertFalse(a.canonical().contains(" "), "no white space");
        assertTrue(a.canonical().startsWith("{\"dimensions\":512,\"family\":\"azure-openai\","), a.canonical());
        assertEquals(HostedIdentity.sha256(a.canonical()), a.sha256());
        assertEquals(512, a.dimensions());
        assertTrue(a.sendDimensions());
        assertEquals("text-embedding-3-small", a.model());
    }

    @Test
    void anyChangeToWhatTheModelIsChangesTheHash() {
        String base = HostedIdentity.parse(WRITTEN).sha256();
        assertNotEquals(base, HostedIdentity.parse(WRITTEN.replace("\"revision\":\"1\"", "\"revision\":\"2\"")).sha256());
        assertNotEquals(base, HostedIdentity.parse(WRITTEN.replace("\"queryPrefix\":\"\"", "\"queryPrefix\":\"query: \"")).sha256());
        assertNotEquals(base, HostedIdentity.parse(WRITTEN.replace("512", "1024")).sha256());
    }

    @Test
    void prefixesAndDefaults() {
        HostedIdentity e5 = HostedIdentity.parse("{\"kind\":\"hosted\",\"protocol\":\"openai-embeddings/1\",\"model\":\"e5\",\"dimensions\":384,"
                + "\"queryPrefix\":\"query: \",\"passagePrefix\":\"passage: \"}");
        assertEquals("query: ", e5.prefix(true));
        assertEquals("passage: ", e5.prefix(false));
        assertEquals(8000, e5.maxInputChars());
        assertFalse(e5.sendDimensions());
    }

    @Test
    void whatSuciCannotRunFaithfullyIsRefusedInOneSentence() {
        for (String bad : new String[] {
            "not json", "[]", WRITTEN.replace("\"kind\":\"hosted\"", "\"kind\":\"file\""), WRITTEN.replace("openai-embeddings/1", "cohere/1"),
            WRITTEN.replace("512", "64"), WRITTEN.replace("512", "4096"), WRITTEN.replace("\"client\"", "\"server\""), WRITTEN.replace("fp16", "fp32"),
            WRITTEN.replace("\"maxInputChars\":8000", "\"maxInputChars\":0"), WRITTEN.replace("\"family\"", "\"endpoint\""),
            WRITTEN.replace("\"model\":\"text-embedding-3-small\"", "\"model\":\"\""), WRITTEN.replace("\"sendDimensions\":true", "\"sendDimensions\":\"yes\"")}) {
            String m = assertThrows(IllegalArgumentException.class, () -> HostedIdentity.parse(bad), bad).getMessage();
            assertTrue(m.endsWith(".") && m.startsWith("A hosted model"), m);
        }
    }
}
