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
 * two fields are volatile and written only by the scheduler's one thread.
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
        try {
            refill();
        } catch (RuntimeException e) {
            LOG.warn("Search: refilling readers' copy after a model switch failed and will be tried again: {}", e.getMessage());
        }
    }

    /** Whether meaning search is partial now: a model switch is still being swept into readers' copy. */
    public boolean partial() {
        return partial;
    }

    /** Refills readers' copy for the model in use until no document is left or every one left is another node's. Returns how many it did. */
    int refill() {
        String inUse = Jdbc.tx(ds, c -> PgVectors.model(c).id());
        if (inUse.equals(sweptFor)) {
            partial = false;
            return 0;
        }
        int total = 0;
        while (true) {
            List<UUID> due = Jdbc.tx(ds, ChunkIndexSweeper::due);
            if (due.isEmpty()) {
                partial = false;
                sweptFor = inUse;
                if (total > 0) {
                    LOG.info("Search: readers' copy now holds the vectors of {} wherever they exist ({} documents refilled here)", inUse, total);
                }
                return total;
            }
            partial = true;
            int did = 0;
            for (UUID volume : due) {
                if (Jdbc.tx(ds, c -> one(c, volume))) {
                    did++;
                }
            }
            total += did;
            if (did == 0) {
                return total;                                          // every one is held by another node: the next sweep looks again
            }
            if (!inUse.equals(Jdbc.tx(ds, c -> PgVectors.model(c).id()))) {
                return total;                                          // switched again meanwhile: the next sweep starts over
            }
        }
    }

    /** Documents whose readers' copy holds another model's vector, or lacks one of the model in use that exists. */
    static List<UUID> due(Connection c) throws SQLException {
        List<UUID> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT i.volume_node_id FROM chunk_index i WHERE (i.model_id IS NOT NULL AND i.model_id <> "
                + "(SELECT embed_model_used())) OR (i.model_id IS NULL AND EXISTS (SELECT 1 FROM chunk_vectors v WHERE v.chunk_id = i.chunk_id "
                + "AND v.model_id = (SELECT embed_model_used()))) LIMIT " + BATCH); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(rs.getObject(1, UUID.class));
            }
        }
        return out;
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
