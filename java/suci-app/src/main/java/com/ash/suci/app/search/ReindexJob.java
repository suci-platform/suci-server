// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.dock.DockJob;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.persistence.PgChunks;
import com.ash.suci.persistence.PgEditions;
import com.ash.suci.persistence.PgReindex;
import com.ash.suci.persistence.PgVectors;
import com.ash.suci.persistence.SearchSwitch;
import java.util.Map;
import java.util.TreeMap;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The {@code reindex} job (Sprint 11): an Edition's passages made again as the Dock's {@link IndexStep} makes them, and then its vectors by the
 * {@link EmbedJob}. Queued by {@link PgReindex}, never at publication. Passages that come out the same are left as they are. If the Edition is
 * shredded or search is turned off while it works, nothing is written: the write asks for both again, holding them.
 */
@Component
public class ReindexJob implements DockJob {

    private final IndexStep step;
    private final DataSource ds;
    private final boolean vectors;

    public ReindexJob(IndexStep step, DataSource ds, ObjectProvider<EmbedJob> embed) {
        this.step = step;
        this.ds = ds;
        this.vectors = embed.getIfAvailable() != null;
    }

    @Override
    public String kind() {
        return REINDEX;
    }

    @Override
    public boolean wanted(PgEditions.Card card) {
        return false;
    }

    @Override
    public boolean background() {
        return true;
    }

    @Override
    public void run(Context ctx) {
        PgEditions.Card card = ctx.card();
        if (Jdbc.tx(ds, c -> SearchSwitch.offAt(c, card.volume())).isPresent()) {
            ctx.done(c -> PgVectors.detail(c, ctx.work().id(), IndexStep.json(Map.of("skipped", "search is turned off here"))));
            return;
        }
        IndexStep.Passages made = step.passages(card, ctx.open(), ctx::permanent);
        ctx.done(c -> {
            Map<String, Object> detail = new TreeMap<>(made.detail());
            detail.put("changed", PgChunks.write(c, card.cardId(), made.rows(), IndexStep.VERSION));
            if (vectors) {
                PgReindex.vectors(c, card.cardId());
            }
            PgVectors.detail(c, ctx.work().id(), IndexStep.json(detail));
        });
    }
}
