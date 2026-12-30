// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.persistence.PgChunks;
import com.ash.suci.persistence.PgVectors;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Refreshes readers' search copy where a window opened or shut (every other change refreshes it in its own transaction). Any node may do it.
 * Late, it hides and never shows: a passage past its {@code window_to} is not searched.
 *
 * <p>S15 §3.3: after a model switch ({@code search.model.set}) it refills readers' copy, one document at a time under the document's lock: a
 * passage takes its vector of the model now in use and its bits follow ({@code chunk_index_refresh}); a passage with no vector of that model (policy
 * keeps it inside, or it is not embedded yet) loses the old model's vector and bits, so readers' copy never holds two models' vectors that a
 * search could mix. Any number of nodes may sweep at once; a document another node holds is left to it.
 *
 * <p>While documents are left, meaning search is partial ({@link #partial}): one fact for the whole installation, never for a scope, read by
 * every search from one volatile field, so it says nothing about any reader's documents and takes the same time for all. Thread-safety: the
 * two fields are volatile and written only by the one refill thread, which an atomic flag keeps to one at a time.
 */
@Component
public class ChunkIndexSweeper {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ChunkIndexSweeper.class);
    private static final int BATCH = 200;
    private final DataSource ds;
    /** The model in use that this node last found nothing left to refill for; null until its first sweep. */
    private volatile String sweptFor;
    /** Whether documents were left to refill at this node's last sweep. */
    private volatile boolean partial;
    /** A refill is running on this node (one at a time). */
    private final java.util.concurrent.atomic.AtomicBoolean refilling = new java.util.concurrent.atomic.AtomicBoolean();

    public ChunkIndexSweeper(DataSource ds) {
        this.ds = ds;
    }

    @Scheduled(initialDelayString = "${suci.search.sweep-seconds:5}000", fixedDelayString = "${suci.search.sweep-seconds:5}000")
    public void sweep() {
        try {
            int done;
            do {
                done = PgChunks.sweep(ds, BATCH);
            } while (done == BATCH);
        } catch (SQLException e) {
            LOG.warn("Search: the window sweep failed: {}", e.getMessage());
        }
        // the refill on a thread of its own (review L2): a long one must not hold back the window sweep, which shows and hides on time
        if (refilling.compareAndSet(false, true)) {
            Thread.ofVirtual().name("suci-search-refill").start(() -> {
                try {
                    refill();
                } catch (RuntimeException e) {
                    LOG.warn("Search: refilling readers' copy after a model switch failed and will be tried again: {}", e.getMessage());
                } finally {
                    refilling.set(false);
                }
            });
        }
    }

    /** Whether meaning search is partial now: a model switch is still being swept into readers' copy. */
    public boolean partial() {
        return partial;
    }

    /**
     * Whether meaning search with {@code inUse} is partial (review L4): also right after a switch, before this node's next sweep has looked, when
     * the model in use is not the one this node last finished.
     */
    public boolean partial(String inUse) {
        String done = sweptFor;
        return partial || done != null && !done.equals(inUse);
    }

    /**
     * Refills readers' copy for the model in use: one pass over the documents in key order (review L1), each checked by its own passages and
     * refreshed only when it holds another model's vector or lacks an existing one of the model in use. A document another node holds, or whose
     * refresh fails (logged; review L3), is left for the next pass. Returns how many it refreshed.
     */
    int refill() {
        String inUse = Jdbc.tx(ds, c -> PgVectors.model(c).id());
        if (inUse.equals(sweptFor)) {
            partial = false;
            return 0;
        }
        int total = 0;
        boolean left = false;
        UUID after = null;
        while (true) {
            UUID from = after;
            List<UUID> page = Jdbc.tx(ds, c -> page(c, from));
            if (page.isEmpty()) {
                break;
            }
            for (UUID volume : page) {
                try {
                    if (Jdbc.tx(ds, c -> due(c, volume))) {
                        partial = true;
                        if (Jdbc.tx(ds, c -> one(c, volume))) {
                            total++;
                        } else {
                            left = true;                               // another node holds it
                        }
                    }
                } catch (RuntimeException e) {
                    left = true;
                    LOG.warn("Search: the document {} was not refilled and will be tried again: {}", volume, e.getMessage());
                }
            }
            after = page.getLast();
            if (!inUse.equals(Jdbc.tx(ds, c -> PgVectors.model(c).id()))) {
                return total;                                          // switched again meanwhile: the next sweep starts over
            }
        }
        if (!left) {
            partial = false;
            sweptFor = inUse;
            if (total > 0) {
                LOG.info("Search: readers' copy now holds the vectors of {} wherever they exist ({} documents refilled here)", inUse, total);
            }
        }
        return total;
    }

    /** The next documents after {@code after}, in key order. */
    static List<UUID> page(Connection c, UUID after) throws SQLException {
        List<UUID> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT volume_node_id FROM chunk_index_documents" + (after == null ? "" : " WHERE volume_node_id > ?")
                + " ORDER BY volume_node_id LIMIT " + BATCH)) {
            if (after != null) {
                ps.setObject(1, after);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getObject(1, UUID.class));
                }
            }
        }
        return out;
    }

    /** Whether the document's passages in readers' copy hold another model's vector, or lack an existing one of the model in use. */
    static boolean due(Connection c, UUID volume) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT EXISTS (SELECT 1 FROM chunk_index i WHERE i.volume_node_id = ? AND ((i.model_id IS NOT NULL "
                + "AND i.model_id <> (SELECT embed_model_used())) OR (i.model_id IS NULL AND EXISTS (SELECT 1 FROM chunk_vectors v WHERE v.chunk_id = i.chunk_id "
                + "AND v.model_id = (SELECT embed_model_used())))))")) {
            ps.setObject(1, volume);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    /** One document, under its lock (skipped when another node holds it): refreshed, then any other model's vectors and bits taken away. */
    static boolean one(Connection c, UUID volume) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO chunk_index_documents (volume_node_id) VALUES (?) ON CONFLICT (volume_node_id) DO NOTHING")) {
            ps.setObject(1, volume);                                   // rows loaded in bulk may have no lock row yet
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM chunk_index_documents WHERE volume_node_id = ? FOR UPDATE SKIP LOCKED")) {
            ps.setObject(1, volume);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return false;
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT chunk_index_refresh(?)")) {
            ps.setObject(1, volume);
            ps.execute();
        }
        // review note for the schema editor: chunk_index_vectors could do these two itself (see the lane report)
        try (PreparedStatement ps = c.prepareStatement("UPDATE chunk_index SET model_id = NULL, embedding = NULL WHERE volume_node_id = ? "
                + "AND model_id IS NOT NULL AND model_id <> (SELECT embed_model_used())")) {
            ps.setObject(1, volume);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM chunk_bits WHERE volume_node_id = ? AND model_id <> (SELECT embed_model_used())")) {
            ps.setObject(1, volume);
            ps.executeUpdate();
        }
        return true;
    }
}
