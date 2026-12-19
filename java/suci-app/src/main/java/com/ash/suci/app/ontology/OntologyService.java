// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.ontology;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.ontology.OntologyBundle;
import com.ash.suci.persistence.PgEditions;
import com.ash.suci.persistence.PgOntologies;
import com.ash.suci.trust.sign.Canonical;
import com.ash.suci.trust.sign.SigningKey;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Ontology Editions, published and checked (Sprint 7). Publishing reads the compiler's bundle, checks it ({@link OntologyBundle#check}),
 * and signs a manifest of it (its IRIs, version, title, the SHA-256 of each text and of the bundle, the compiler, who and when) with this
 * node's Edition key (ML-DSA-65 + Ed25519), the key content Editions are signed with, under its own purpose so neither signature can
 * stand for the other. Checking an Edition verifies the signature against the published key and that the kept texts and fields are
 * what was signed.
 */
public final class OntologyService {

    public static final String PURPOSE = "suci-ontology-edition/1";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final PgOntologies ontologies;
    private final PgEditions editions;
    private final SigningKey signer;
    private final String nodeId;
    private final Clock clock;

    public OntologyService(PgOntologies ontologies, PgEditions editions, SigningKey signer, String nodeId, Clock clock) {
        this.ontologies = ontologies;
        this.editions = editions;
        this.signer = signer;
        this.nodeId = nodeId;
        this.clock = clock;
    }

    public PgOntologies store() {
        return ontologies;
    }

    /** Checks and keeps the bundle as an Edition published by {@code who}; the same Edition again answers {@code created} false. */
    public PgOntologies.Published publish(String who, byte[] body) {
        if (body == null || body.length == 0) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "send the ontology bundle (bundle.json) as the request body.");
        }
        if (body.length > OntologyBundle.MAX_BYTES) {
            throw new SuciException(ErrorCode.TOO_LARGE, "an ontology bundle may hold up to " + OntologyBundle.MAX_BYTES + " bytes; this one has " + body.length + ".");
        }
        JsonNode b;
        try {
            b = JSON.readTree(body);
        } catch (IOException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "the bundle is not JSON.");
        }
        if (b == null || !b.isObject()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "the bundle is not a JSON object.");
        }
        Map<String, String> sha = new HashMap<>();
        JsonNode s = b.path("sha256");
        for (String k : new String[] {"linkml", "owl", "shacl"}) {
            if (s.path(k).isTextual()) {
                sha.put(k, s.path(k).asText());
            }
        }
        OntologyBundle bundle;
        try {
            bundle = OntologyBundle.check(text(b, "format"), text(b, "ontologyIri"), text(b, "versionIri"), text(b, "version"), text(b, "title"),
                    text(b, "linkml"), text(b, "owl"), text(b, "shacl"), sha);
        } catch (OntologyBundle.Refused e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, e.getMessage());
        }
        String compiler = b.path("compiler").isObject() ? b.path("compiler").toString() : "{}";
        if (compiler.contains("\\u0000")) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "the bundle's compiler holds a NUL character, which no text may hold.");
        }
        String bundleSha = OntologyBundle.sha256(body);
        Instant at = clock.instant().truncatedTo(ChronoUnit.MICROS);          // as PostgreSQL keeps it, so the row matches what was signed
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("v", 1);
        m.put("ontologyIri", bundle.ontologyIri());
        m.put("versionIri", bundle.versionIri());
        m.put("version", bundle.version());
        m.put("title", bundle.title());
        m.put("linkmlSha256", bundle.linkmlSha256());
        m.put("owlSha256", bundle.owlSha256());
        m.put("shaclSha256", bundle.shaclSha256());
        m.put("bundleSha256", bundleSha);
        m.put("compiler", compiler);
        m.put("publishedBy", who);
        m.put("publishedAt", at.toString());
        m.put("signedBy", nodeId);
        m.put("signingKey", signer.keyId());
        String manifest = Canonical.json(m);
        byte[] signature = signer.sign(PURPOSE, manifest.getBytes(StandardCharsets.UTF_8));
        try {
            return ontologies.publish(new PgOntologies.Edition(bundle.versionIri(), bundle.ontologyIri(), bundle.version(), bundle.title(), bundle.linkml(),
                    bundle.owl(), bundle.shacl(), bundle.linkmlSha256(), bundle.owlSha256(), bundle.shaclSha256(), bundleSha, compiler, signature,
                    signer.keyId(), manifest, who, at));
        } catch (PgOntologies.Conflict e) {
            throw new SuciException(ErrorCode.CONFLICT, e.getMessage());
        }
    }

    /** Whether the Edition's signature holds under its published key and its texts and fields are what was signed. */
    public boolean verified(PgOntologies.Edition e) {
        var key = editions.signingKey(e.signingKeyId());
        if (key.isEmpty() || !SigningKey.verify(new SigningKey.PublicKeys(key.get().keyId(), key.get().mlDsa(), key.get().ed25519()), PURPOSE,
                e.signedManifest().getBytes(StandardCharsets.UTF_8), e.signature())) {
            return false;
        }
        JsonNode m;
        try {
            m = JSON.readTree(e.signedManifest());
        } catch (IOException x) {
            return false;
        }
        return e.versionIri().equals(m.path("versionIri").asText()) && e.ontologyIri().equals(m.path("ontologyIri").asText())
                && e.version().equals(m.path("version").asText()) && e.title().equals(m.path("title").asText())
                && e.publishedBy().equals(m.path("publishedBy").asText()) && e.signingKeyId().equals(m.path("signingKey").asText())
                && e.publishedAt().equals(Instant.parse(m.path("publishedAt").asText(Instant.EPOCH.toString())))
                && e.bundleSha256().equals(m.path("bundleSha256").asText()) && sameJson(e.compiler(), m.path("compiler").asText())
                && OntologyBundle.sha256(e.linkml()).equals(m.path("linkmlSha256").asText())
                && OntologyBundle.sha256(e.owl()).equals(m.path("owlSha256").asText())
                && OntologyBundle.sha256(e.shacl()).equals(m.path("shaclSha256").asText());
    }

    /** The same JSON value (the database keeps jsonb in its own spacing and key order). */
    private static boolean sameJson(String a, String b) {
        try {
            return JSON.readTree(a).equals(JSON.readTree(b));
        } catch (IOException | RuntimeException x) {
            return false;
        }
    }

    private static String text(JsonNode b, String field) {
        JsonNode v = b.get(field);
        if (v != null && !v.isNull() && !v.isTextual()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "the bundle's " + field + " is not a string.");
        }
        return v == null || v.isNull() ? null : v.asText();
    }
}
