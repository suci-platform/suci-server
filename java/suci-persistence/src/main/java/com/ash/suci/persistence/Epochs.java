// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Every cache epoch and what moves it (Sprint 10): the one map in code of the {@code cache_epochs} rows and the tables whose changes bump
 * them. The schema's statement triggers ({@code epochs_bump}) do the bumping, in the changing transaction, whoever writes; {@code EpochMapTest}
 * reads this map and proves, against a database built from the schema file, that each listed table cannot change without its epochs moving
 * in the same transaction, and that no trigger bumps an epoch this map does not list.
 *
 * <p>A cache keyed by an epoch is safe only if everything it was computed from is a table listed under that epoch here (or, for
 * {@link #GRAPH_BULK}, the bulk loader, which bumps it itself). Add the table here and to the schema together.
 */
public final class Epochs {

    public static final String ACL = "acl";
    public static final String LIBRARY_CARD_SCOPE = "library-card-scope";
    public static final String ONTOLOGY = "ontology";
    /** The graph store changed outside the outbox (the bulk loader) or graphs moved in the Directory: the Graph Lens rebuilds. */
    public static final String GRAPH_BULK = "graph-bulk";
    public static final String LLM_POLICY = "llm-policy";
    public static final String KG_ROUTES = "kg-routes";
    /** A model card was written or changed state (Sprint 12): the model gate's cache of APPROVED hashes. */
    public static final String MODELS = "models";
    /** A Shelf, its versions, its static members or its shares changed (Sprint 13): who sees which Shelf, and what it selects. */
    public static final String SHELVES = "shelves";
    /** An embedding model was added or changed, or the model in use switched (S15): each node's embedders and the model its queries use. */
    public static final String EMBED_MODEL = "embed-model";
    /** An embedding policy changed (S15): how far each subtree's passages may travel to be embedded. */
    public static final String EMBED_POLICY = "embed-policy";
    /**
     * An information wall, its nodes or insiders, a crossing or a break-glass grant changed (S17): whose scope a wall carves. They bump acl and
     * library-card-scope too, since they change scope. A crossing or a grant that ends by its time changes no row: a cached scope also ends at
     * the earliest end it read.
     */
    public static final String WALLS = "walls";

    /** The statements a trigger follows. */
    public enum Event {
        INSERT, UPDATE, DELETE, TRUNCATE
    }

    /**
     * What changes of a table count. {@code columns}: when not empty, an UPDATE counts only when it sets one of them (a new Wing, Stack or
     * Volume changes nobody's scope, and a new Library is {@link #ROW_WATCH}'s; {@code last_used_at} is written on every call with a key).
     */
    public record Watch(Set<Event> events, List<String> columns) {
        public Watch {
            events = Collections.unmodifiableSet(EnumSet.copyOf(events));
            columns = List.copyOf(columns);
        }
    }

    private static final Set<Event> ALL = EnumSet.allOf(Event.class);

    /** Each watched table and the statements that count. */
    public static final Map<String, Watch> WATCH;

    /**
     * A row trigger that bumps only when a row meets a condition (an INSERT the statement trigger cannot judge): {@code when} is the
     * trigger's WHEN condition as PostgreSQL prints it, {@code epochs} what it bumps (a subset of what the table's epochs depend on).
     */
    public record RowWatch(Event event, String when, Set<String> epochs) {
        public RowWatch {
            epochs = Collections.unmodifiableSet(new TreeSet<>(epochs));
        }
    }

    /** Conditional row triggers, by table: a new LIBRARY node, which an installation-wide role covers at once. */
    public static final Map<String, RowWatch> ROW_WATCH = Map.of("library_nodes",
            new RowWatch(Event.INSERT, "(new.node_type = 'LIBRARY'::text)", Set.of("acl", "library-card-scope")));

    /** Each epoch, in name order, and the tables it depends on. */
    public static final Map<String, Set<String>> DEPENDS_ON;

    static {
        Map<String, Watch> w = new LinkedHashMap<>();
        for (String t : List.of("library_acl_history", "role_assignments", "role_permissions", "roles", "group_members", "domain_kgs", "domain_routes",
                "llm_policies", "ontology_bindings", "model_cards", "shelves", "shelf_versions", "shelf_members", "shelf_shares", "embed_models",
                "embed_model_in_use", "embed_policies")) {
            w.put(t, new Watch(ALL, List.of()));
        }
        for (String t : List.of("wall_states", "wall_nodes", "wall_insiders")) {
            w.put(t, new Watch(ALL, List.of()));
        }
        // a review writes the row too, and changes nobody's scope: only the early end counts
        w.put("wall_crossings", new Watch(ALL, List.of("ended_at")));
        w.put("break_glass_grants", new Watch(ALL, List.of("closed_at")));
        w.put("access_keys", new Watch(ALL, List.of("principal_id", "expires_at", "revoked_at", "revoked_by")));
        w.put("principals", new Watch(EnumSet.of(Event.UPDATE, Event.DELETE, Event.TRUNCATE), List.of("active", "sponsor")));
        w.put("library_nodes", new Watch(EnumSet.of(Event.UPDATE), List.of("ltree_path")));
        w.put("ontology_editions", new Watch(EnumSet.of(Event.INSERT), List.of()));
        WATCH = Collections.unmodifiableMap(w);

        List<String> barriers = List.of("wall_states", "wall_nodes", "wall_insiders", "wall_crossings", "break_glass_grants");
        List<String> access = new java.util.ArrayList<>(List.of("library_acl_history", "role_assignments", "role_permissions", "roles", "group_members",
                "access_keys", "principals", "library_nodes", "domain_kgs", "domain_routes", "llm_policies"));
        access.addAll(barriers);
        Map<String, Set<String>> d = new TreeMap<>();
        d.put(ACL, set(access));
        d.put(LIBRARY_CARD_SCOPE, set(access));
        d.put(ONTOLOGY, set(List.of("ontology_bindings", "ontology_editions")));
        d.put(GRAPH_BULK, set(List.of("library_nodes")));
        d.put(LLM_POLICY, set(List.of("llm_policies")));
        d.put(KG_ROUTES, set(List.of("domain_kgs", "domain_routes")));
        d.put(MODELS, set(List.of("model_cards")));
        d.put(SHELVES, set(List.of("shelves", "shelf_versions", "shelf_members", "shelf_shares")));
        d.put(EMBED_MODEL, set(List.of("embed_models", "embed_model_in_use")));
        d.put(EMBED_POLICY, set(List.of("embed_policies")));
        d.put(WALLS, set(barriers));
        DEPENDS_ON = Collections.unmodifiableMap(d);
    }

    private Epochs() {
    }

    /** Every epoch name, in order. */
    public static Set<String> names() {
        return DEPENDS_ON.keySet();
    }

    /** The epochs a change to {@code table} bumps, in name order (the order the trigger bumps them). */
    public static Set<String> bumpedBy(String table) {
        Set<String> out = new TreeSet<>();
        DEPENDS_ON.forEach((epoch, tables) -> {
            if (tables.contains(table)) {
                out.add(epoch);
            }
        });
        return out;
    }

    private static Set<String> set(List<String> l) {
        return Collections.unmodifiableSet(new TreeSet<>(l));
    }
}
