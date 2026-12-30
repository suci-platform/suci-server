// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.changes.AdminChangesController;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.llm.LlmGateway;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.persistence.PgVectors;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgStacks;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The model switch over HTTP (S15 §3, §6), for the console and {@code suci-admin search …}. Every door needs {@code llm.manage} over the whole
 * installation (one model is in use for all of it), except the re-embed, which needs it over each node it covers:
 * <ul>
 * <li>{@code GET /api/v1/search/models[?coverage=true]}: the models, the one in use, where each one's texts go from this node and, asked, how
 * much of what policy lets go to it already has its vector, with the tokens the rest would take.</li>
 * <li>{@code POST /api/v1/search/models}: proposes {@code search.model.add} (202 with the change). A hosted model is given by its identity; its
 * canary is taken from this node's endpoint, after the caller's right was checked, so nothing is sent for someone who may not propose.</li>
 * <li>{@code POST /api/v1/search/models/{id}/use}: proposes {@code search.model.set} (202); refused under 99% coverage.</li>
 * <li>{@code POST /api/v1/search/models/{id}/reindex}: the re-embed alongside, {@code {"under": DN}}; without {@code under}, every Library the
 * caller manages. A node the caller cannot see is 404, as a missing one; how many were queued is said to installation managers only.</li>
 * <li>{@code GET /api/v1/search/status}: the embedder's status; with {@code llm.manage} over the whole installation, what administrators see
 * ({@link EmbedStatus#administrators()}: host, model, last failure, backlog).</li>
 * <li>{@code POST /api/v1/search/models/{id}/drop-vectors}: deletes a model's old vectors for up to 20 seconds; {@code more} says to ask again.</li>
 * </ul>
 */
@RestController
public class SearchModelsController {

    private final SearchModels models;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAudit audit;
    private final PgStacks stacks;
    private final DataSource ds;
    private final EmbedStatus status;
    private final ChunkIndexSweeper sweeper;

    public SearchModelsController(SearchModels models, Authority authority, Entitlements entitlements, PgAudit audit, PgStacks stacks, DataSource ds,
            EmbedStatus status, ChunkIndexSweeper sweeper) {
        this.status = status;
        this.sweeper = sweeper;
        this.models = models;
        this.authority = authority;
        this.entitlements = entitlements;
        this.audit = audit;
        this.stacks = stacks;
        this.ds = ds;
    }

    /**
     * The embedder's status (S15 §6, review B3): what the health answer says for anyone signed in; for {@code llm.manage} over the whole
     * installation, also the hosted endpoint's host, model and last failure, the backlog and the Editions kept inside. Counts are
     * installation-wide only, never per node; {@code meaningPartial} is the one installation-wide fact every reader gets too.
     */
    @GetMapping("/api/v1/search/status")
    public Map<String, Object> status(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        Map<String, Object> out = new LinkedHashMap<>(authority.holds(who, LlmGateway.MANAGE, null) ? status.administrators() : status.report());
        // the question a search asks, with the model in use (leakage v9 review L10): right after a switch the two agree
        String inUse = Jdbc.tx(ds, PgVectors::model).id();
        out.put("meaningPartial", sweeper.partial(inUse));
        return out;
    }

    @GetMapping("/api/v1/search/models")
    public Map<String, Object> list(@RequestParam(name = "coverage", required = false, defaultValue = "false") boolean coverage,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        manager(p, "search.models", "Reading the embedding models");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("models", models.list(coverage));
        return out;
    }

    @PostMapping("/api/v1/search/models")
    public ResponseEntity<Map<String, Object>> propose(@RequestBody JsonNode body, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = manager(p, SearchModelChange.ADD, "Proposing an embedding model");
        String id = text(body, "modelId"), kind = text(body, "kind"), licence = text(body, "licence"), reason = text(body, "reason");
        UUID change = refusals(() -> {
            if (!"hosted".equals(kind) && !"file".equals(kind)) {
                throw new IllegalArgumentException("An embedding model's kind is file or hosted.");
            }
            if ("hosted".equals(kind)) {
                if (!body.path("identity").isObject()) {
                    throw new IllegalArgumentException("A hosted model is given by its identity, a JSON object.");
                }
                return models.proposeHosted(id, body.get("identity").toString(), licence, reason, who);
            }
            if (!body.path("dimensions").canConvertToInt()) {
                throw new IllegalArgumentException("An embedding model has 128 to 2,000 dimensions.");
            }
            return models.proposeFile(id, text(body, "sha256"), body.path("dimensions").intValue(), licence, reason, who);
        });
        return proposed(change, SearchModelChange.ADD);
    }

    @PostMapping("/api/v1/search/models/{id}/use")
    public ResponseEntity<Map<String, Object>> use(@PathVariable("id") String id, @RequestBody(required = false) JsonNode body,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = manager(p, SearchModelChange.SET, "Switching the embedding model");
        known(id);
        return proposed(refusals(() -> models.proposeUse(id, body == null ? null : text(body, "reason"), who)), SearchModelChange.SET);
    }

    @PostMapping("/api/v1/search/models/{id}/reindex")
    public Map<String, Object> reindex(@PathVariable("id") String model, @RequestBody(required = false) JsonNode body,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        String under = text(body, "under");
        List<CallNumber> nodes = new ArrayList<>();
        if (under == null || under.isBlank()) {
            for (CallNumber lib : libraries()) {
                if (authority.holds(who, LlmGateway.MANAGE, lib)) {
                    nodes.add(lib);
                }
            }
            if (nodes.isEmpty()) {
                audit.record(who, SearchModels.REINDEX, "model=" + model, "DENIED", false);
                throw new SuciException(ErrorCode.FORBIDDEN, "A re-embed needs " + LlmGateway.MANAGE + " over a Library.");
            }
        } else {
            CallNumber at;
            try {
                at = CallNumber.parse(under.strip());
            } catch (RuntimeException e) {
                throw new SuciException(ErrorCode.BAD_REQUEST, "Name a Directory node by its Call Number.");
            }
            // both read before either is tested (s15-models review L9): a missing node and a hidden one take the same work
            boolean exists = stacks.exists(at), reachable = authority.reachable(who, List.of(at)).contains(at);
            if (!exists || !reachable) {
                throw new SuciException(ErrorCode.NOT_FOUND, "There is no node " + at + ".");
            }
            if (!authority.holds(who, LlmGateway.MANAGE, at)) {
                audit.record(who, SearchModels.REINDEX, "model=" + model + " under=" + at, "DENIED", false);
                throw new SuciException(ErrorCode.FORBIDDEN, "A re-embed needs " + LlmGateway.MANAGE + " over " + at + ".");
            }
            nodes.add(at);
        }
        known(model);
        int queued = refusals(() -> models.reindex(model, nodes, who));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("model", model);
        out.put("under", nodes.stream().map(CallNumber::toString).toList());
        // review L10: some Editions counted may be ones the caller cannot see, so the count is for installation managers only (the audit keeps it)
        if (authority.holds(who, LlmGateway.MANAGE, null)) {
            out.put("queued", queued);
        }
        return out;
    }

    @PostMapping("/api/v1/search/models/{id}/drop-vectors")
    public Map<String, Object> drop(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = manager(p, SearchModels.DROP, "Dropping a model's vectors");
        known(id);
        SearchModels.Dropped d = refusals(() -> models.dropVectors(id, who));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("model", id);
        out.put("dropped", d.dropped());
        out.put("more", d.more());
        return out;
    }

    /** The caller, if they hold llm.manage over the whole installation; refused (403, audited DENIED) otherwise. */
    private String manager(Principal p, String action, String what) {
        String who = entitlements.requireUser(p);
        if (!authority.holds(who, LlmGateway.MANAGE, null)) {
            audit.record(who, action, null, "DENIED", false);
            throw new SuciException(ErrorCode.FORBIDDEN, what + " needs " + LlmGateway.MANAGE + " over the whole installation.");
        }
        return who;
    }

    /** A model that is not there is 404 (review L13). */
    private void known(String id) {
        if (!models.exists(id)) {
            throw new SuciException(ErrorCode.NOT_FOUND, "There is no embedding model " + id + ".");
        }
    }

    private static ResponseEntity<Map<String, Object>> proposed(UUID id, String kind) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("changeId", id);
        out.put("kind", kind);
        out.put("state", "PROPOSED");
        out.put("note", "a second person holding change.approve over the whole installation approves it");
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(out);
    }

    /** A refusal from the service or the change store as the API answers it: 400 for a wrong request, 409 for a state that does not allow it. */
    private static <T> T refusals(Supplier<T> work) {
        try {
            return AdminChangesController.call(work);
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, e.getMessage());
        } catch (IllegalStateException e) {
            throw new SuciException(ErrorCode.CONFLICT, e.getMessage());
        }
    }

    private static String text(JsonNode body, String field) {
        return body != null && body.path(field).isTextual() ? body.get(field).asText() : null;
    }

    private List<CallNumber> libraries() {
        List<CallNumber> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT call_number FROM library_nodes WHERE node_type = 'LIBRARY' "
                + "ORDER BY call_number"); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(CallNumber.parse(rs.getString(1)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("The Libraries could not be read.", e);
        }
        return out;
    }
}
