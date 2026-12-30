// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.dock.DockJob;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.persistence.PgEditions;
import com.ash.suci.persistence.PgVectors;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * The re-embed alongside (S15 §3.2, {@code search.reembed}): one Edition's passages embedded by a model that is not in use, written into
 * {@code chunk_vectors} beside the old model's rows. Readers keep searching the model in use; nothing they see changes. Queued only on request
 * ({@code suci-admin search reindex --model}, {@link SearchModels#reindex}, which checks the model's canary first), never at publication; taken
 * by the background workers. The {@link EmbedJob} does the work, with its policy check, audit and resumption, so a passage policy keeps inside
 * is not sent and a passage already embedded by the model is never sent again (a killed run charges nothing twice).
 *
 * <p>Payload: {@code {"card": …, "kind": "search.reembed", "model": "<model id>", "by": "<who asked>"}}.
 */
public class ReembedJob implements DockJob {

    public static final String KIND = "search.reembed";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final EmbedJob embed;
    private final DataSource ds;

    public ReembedJob(EmbedJob embed, DataSource ds) {
        this.embed = embed;
        this.ds = ds;
    }

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public boolean wanted(PgEditions.Card card) {
        return false;                                                      // on request only
    }

    @Override
    public boolean background() {
        return true;
    }

    @Override
    public void run(Context ctx) {
        String id = model(ctx.work().payloadJson());
        Optional<PgVectors.Model> model = Jdbc.tx(ds, c -> PgVectors.byId(c, id));
        if (model.isEmpty()) {
            throw ctx.permanent("There is no embedding model " + id + ".");
        }
        // the model in use: the embed job keeps it (and readers' copy) current already; here it would write the same rows
        boolean inUse = Jdbc.tx(ds, c -> PgVectors.model(c).id().equals(id));
        embed.run(ctx, model.get(), inUse);
    }

    static String model(String payloadJson) {
        try {
            JsonNode n = JSON.readTree(payloadJson);
            if (n != null && n.path("model").isTextual()) {
                return n.get("model").asText();
            }
        } catch (JsonProcessingException e) {
            // refused below
        }
        throw new IllegalArgumentException("A re-embed names its model.");
    }
}
