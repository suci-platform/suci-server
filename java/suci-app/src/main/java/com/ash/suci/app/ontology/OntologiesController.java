// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.ontology;

import com.ash.suci.app.api.Bodies;
import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.RolesController;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.ontology.OntologyBundle;
import jakarta.servlet.http.HttpServletRequest;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgOntologies;
import com.ash.suci.persistence.PgStacks;
import com.ash.suci.trust.sign.SigningKey;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Ontology Editions and their bindings to nodes (Sprint 7; the contract is suchi-docs/design/S7_Ontology_Contract.md). Publishing needs
 * ontology.publish somewhere; binding, unbinding and the impact preview need it at the node. Bindings are read by anyone who may see the
 * node, as browsing the Stacks decides; a node the caller cannot see answers 404, so its existence does not leak. Every change (and
 * every refused preview) is audited ALLOWED, DENIED or FAILED.
 */
@RestController
public class OntologiesController {

    private static final String PUBLISH = "ontology.publish";

    private final OntologyService service;
    private final PgOntologies ontologies;
    private final PgStacks stacks;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAudit audit;

    public OntologiesController(OntologyService service, PgStacks stacks, Authority authority, Entitlements entitlements, PgAudit audit) {
        this.service = service;
        this.ontologies = service.store();
        this.stacks = stacks;
        this.authority = authority;
        this.entitlements = entitlements;
        this.audit = audit;
    }

    // ------------------------------------------------------------------------------------------------------------------------ Editions

    /** Publishes the bundle as an ontology Edition: 201, or 200 with the Edition already kept when the same one is sent again. */
    @PostMapping(path = "/api/v1/ontologies", consumes = MediaType.ALL_VALUE)
    public ResponseEntity<Map<String, Object>> publish(HttpServletRequest request, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        if (!publishes(who)) {                                               // the right first: a refused body is never read
            audit.record(who, "ontology.publish", "an ontology Edition", "DENIED", false);
            throw new SuciException(ErrorCode.FORBIDDEN, "publishing an ontology Edition needs " + PUBLISH + ".");
        }
        PgOntologies.Published done;
        try {
            done = service.publish(who, Bodies.read(request, OntologyBundle.MAX_BYTES, "an ontology bundle"));
        } catch (SuciException e) {
            audit.record(who, "ontology.publish", "refused: " + e.getMessage(), "FAILED", false);
            throw e;
        } catch (RuntimeException e) {
            audit.record(who, "ontology.publish", "failed: " + e.getClass().getSimpleName(), "FAILED", false);
            throw e;
        }
        PgOntologies.Edition e = done.edition();
        audit.record(who, "ontology.publish", e.versionIri() + (done.created() ? "" : " (already published)"), "ALLOWED", false);
        Map<String, Object> out = summary(e);
        out.put("ontologyIri", e.ontologyIri());
        out.put("signature", signature(e));
        return ResponseEntity.status(done.created() ? HttpStatus.CREATED : HttpStatus.OK).body(out);
    }

    /** Every ontology with its Editions, newest first. */
    @GetMapping("/api/v1/ontologies")
    public Map<String, Object> list(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        Map<String, Map<String, Object>> byIri = new LinkedHashMap<>();
        for (PgOntologies.Edition e : ontologies.editions()) {                 // newest first: an ontology's first Edition seen is its newest
            Map<String, Object> o = byIri.computeIfAbsent(e.ontologyIri(), iri -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("ontologyIri", iri);
                m.put("title", e.title());
                m.put("editions", new ArrayList<Map<String, Object>>());
                return m;
            });
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> list = (List<Map<String, Object>>) o.get("editions");
            list.add(summary(e));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ontologies", new ArrayList<>(byIri.values()));
        out.put("you", Map.of("publish", publishes(who)));
        return out;
    }

    /** One Edition with its texts and whether its signature holds. */
    @GetMapping("/api/v1/ontologies/edition")
    public Map<String, Object> edition(@RequestParam(name = "versionIri", required = false) String versionIri, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        entitlements.requireUser(p);
        if (versionIri == null || versionIri.isBlank()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "give the Edition's versionIri.");
        }
        PgOntologies.Edition e = ontologies.edition(versionIri.strip())
                .orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, "there is no ontology Edition " + versionIri.strip() + "."));
        Map<String, Object> out = summary(e);
        out.put("ontologyIri", e.ontologyIri());
        out.put("owl", e.owl());
        out.put("shacl", e.shacl());
        out.put("linkml", e.linkml());
        out.put("signature", signature(e));
        return out;
    }

    // ------------------------------------------------------------------------------------------------------------------------ bindings

    /** A node's bindings: direct, inherited (nearest ancestor's per ontology) and effective; now, or as of validAt/knownAt. */
    @GetMapping("/api/v1/stacks/ontologies")
    public Map<String, Object> bindings(@RequestParam(name = "at", required = false) String at, @RequestParam(name = "validAt", required = false) String validAt,
            @RequestParam(name = "knownAt", required = false) String knownAt, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber node = required(at);
        if (!visible(who, node)) {
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no node " + node);
        }
        // now (either left out) is the database's clock, so a read right after a change sees it
        PgOntologies.View v = ontologies.view(node, instant("validAt", validAt, null), instant("knownAt", knownAt, null));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("callNumber", node.toString());
        out.put("direct", v.direct().stream().map(b -> b(b, false)).toList());
        out.put("inherited", v.inherited().stream().map(b -> b(b, true)).toList());
        out.put("effective", v.effective().stream().map(b -> b(b, true)).toList());
        out.put("you", Map.of("bind", authority.holds(who, PUBLISH, node)));
        return out;
    }

    public record Preview(String at, String ontologyIri, String versionIri, String action) {
    }

    /** What binding or unbinding would change, changing nothing. */
    @PostMapping("/api/v1/stacks/ontologies/preview")
    public Map<String, Object> preview(@RequestBody Preview req, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber node = required(req.at());
        String action = req.action() == null ? "" : req.action().strip().toUpperCase(Locale.ROOT);
        if (!action.equals("BIND") && !action.equals("UNBIND")) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "action is BIND or UNBIND.");
        }
        String iri = requiredText(req.ontologyIri(), "ontologyIri");
        allowed(who, "ontology.preview", action + " " + iri + " @ " + node, node);
        PgOntologies.View v = ontologies.view(node);
        PgOntologies.Binding own = v.direct().stream().filter(b -> b.ontologyIri().equals(iri)).findFirst().orElse(null);
        PgOntologies.Binding above = v.inherited().stream().filter(b -> b.ontologyIri().equals(iri)).findFirst().orElse(null);
        PgOntologies.Binding now = own != null ? own : above;
        String becomes;
        boolean changes;
        if (action.equals("BIND")) {
            becomes = requiredText(req.versionIri(), "versionIri");
            publishedEditionOf(iri, becomes);
            changes = now == null || !now.versionIri().equals(becomes);
        } else {
            if (own == null) {
                throw new SuciException(ErrorCode.NOT_FOUND, node + " has no binding of " + iri + ".");
            }
            becomes = above == null ? null : above.versionIri();
            changes = !own.versionIri().equals(becomes);
        }
        // a count never includes a node the caller cannot see, nor is one named (all: a power over the whole installation)
        PgOntologies.Impact impact = ontologies.impact(node, iri, authority.profile(who).powers().contains("*") ? null : who);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("at", node.toString());
        out.put("action", action);
        out.put("ontologyIri", iri);
        out.put("versionIri", becomes);
        out.put("replaces", own == null ? null : own.versionIri());
        out.put("nodesAffected", changes ? impact.nodes() : 0);
        out.put("volumesAffected", changes ? impact.volumes() : 0);
        out.put("editionsAffected", changes ? impact.editions() : 0L);
        out.put("shadowedBelow", impact.shadowedBelow().stream().map(CallNumber::toString).toList());
        return out;
    }

    public record Bind(String at, String ontologyIri, String versionIri, String validFrom) {
    }

    /** Binds an ontology Edition at a node, replacing (closing) the node's binding for that ontology. */
    @PutMapping("/api/v1/stacks/ontologies")
    public Map<String, Object> bind(@RequestBody Bind req, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber node = required(req.at());
        String iri = requiredText(req.ontologyIri(), "ontologyIri");
        String version = requiredText(req.versionIri(), "versionIri");
        Instant from = instant("validFrom", req.validFrom(), null);
        String target = iri + " -> " + version + " @ " + node;
        allowed(who, "ontology.bind", target, node);
        PgOntologies.Binding b;
        try {
            b = ontologies.bind(node, iri, version, from, who);
        } catch (PgOntologies.NotFound e) {
            audit.record(who, "ontology.bind", target, "FAILED", privileged(who, node));
            throw new SuciException(ErrorCode.NOT_FOUND, e.getMessage() + ".");
        } catch (PgOntologies.Refused e) {
            audit.record(who, "ontology.bind", target, "FAILED", privileged(who, node));
            throw new SuciException(ErrorCode.BAD_REQUEST, e.getMessage());
        } catch (RuntimeException e) {
            audit.record(who, "ontology.bind", target, "FAILED", privileged(who, node));
            throw e;
        }
        audit.record(who, "ontology.bind", target, "ALLOWED", privileged(who, node));
        return b(b, false);
    }

    /** Ends a node's binding for an ontology: 204. */
    @DeleteMapping("/api/v1/stacks/ontologies")
    public ResponseEntity<Void> unbind(@RequestParam(name = "at", required = false) String at, @RequestParam(name = "ontologyIri", required = false) String ontologyIri,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber node = required(at);
        String iri = requiredText(ontologyIri, "ontologyIri");
        String target = iri + " @ " + node;
        allowed(who, "ontology.unbind", target, node);
        try {
            ontologies.unbind(node, iri);
        } catch (PgOntologies.NotFound e) {
            audit.record(who, "ontology.unbind", target, "FAILED", privileged(who, node));
            throw new SuciException(ErrorCode.NOT_FOUND, e.getMessage() + ".");
        } catch (RuntimeException e) {
            audit.record(who, "ontology.unbind", target, "FAILED", privileged(who, node));
            throw e;
        }
        audit.record(who, "ontology.unbind", target, "ALLOWED", privileged(who, node));
        return ResponseEntity.noContent().build();
    }

    // ------------------------------------------------------------------------------------------------------------------------ helpers

    /** A change at a node: 404 (audited DENIED) where the caller cannot see it, 403 (DENIED) without ontology.publish there. */
    private void allowed(String who, String action, String target, CallNumber node) {
        if (!visible(who, node)) {
            audit.record(who, action, target, "DENIED", false);
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no node " + node);
        }
        if (!authority.holds(who, PUBLISH, node)) {
            audit.record(who, action, target, "DENIED", false);
            throw new SuciException(ErrorCode.FORBIDDEN, "this needs " + PUBLISH + " over " + node);
        }
    }

    private void publishedEditionOf(String ontologyIri, String versionIri) {
        ontologies.edition(versionIri).filter(e -> e.ontologyIri().equals(ontologyIri))
                .orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, "there is no published Edition " + versionIri + " of " + ontologyIri + "."));
    }

    /** ontology.publish anywhere (a power), as publishing needs. */
    private boolean publishes(String who) {
        var powers = authority.profile(who).powers();
        return powers.contains("*") || powers.contains(PUBLISH);
    }

    /** The node exists and the caller may see it, as browsing the Stacks decides. */
    private boolean visible(String who, CallNumber node) {
        if (stacks.node(node).isEmpty()) {
            return false;
        }
        return authority.profile(who).powers().contains("*") || stacks.reachable(who, List.of(node)).contains(node);
    }

    private boolean privileged(String who, CallNumber at) {
        return authority.rolesAt(who, at).contains("system-admin");
    }

    private Map<String, Object> signature(PgOntologies.Edition e) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("algorithms", List.of(SigningKey.ALGORITHMS.split("\\+")));
        s.put("signingKey", e.signingKeyId());
        s.put("verified", service.verified(e));
        return s;
    }

    private static Map<String, Object> summary(PgOntologies.Edition e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("versionIri", e.versionIri());
        m.put("version", e.version());
        m.put("title", e.title());
        m.put("publishedAt", e.publishedAt());
        m.put("publishedBy", e.publishedBy());
        m.put("sha256", e.bundleSha256());
        return m;
    }

    private static Map<String, Object> b(PgOntologies.Binding b, boolean from) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ontologyIri", b.ontologyIri());
        m.put("versionIri", b.versionIri());
        m.put("validFrom", b.validFrom());
        m.put("validTo", b.validTo());
        m.put("boundBy", b.boundBy());
        m.put("boundAt", b.boundAt());
        if (from) {
            m.put("from", b.from().toString());
        }
        return m;
    }

    private static CallNumber required(String text) {
        CallNumber cn = RolesController.scope(text);
        if (cn == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "give at as a Call Number.");
        }
        return cn;
    }

    private static String requiredText(String v, String what) {
        if (v == null || v.isBlank()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "give " + what + ".");
        }
        return v.strip();
    }

    private static Instant instant(String what, String v, Instant otherwise) {
        if (v == null || v.isBlank()) {
            return otherwise;
        }
        try {
            return Instant.parse(v.strip());
        } catch (DateTimeParseException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, what + " is a time such as 2027-03-31T00:00:00Z: " + v);
        }
    }
}
