// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.store;

import com.ash.suci.llm.Hashes;
import com.ash.suci.llm.Prompt;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import javax.sql.DataSource;

/** {@code llm_prompts}: versioned templates, never changed; a change is a new version, and a call uses the newest. */
public final class LlmPrompts {

    private final DataSource ds;

    public LlmPrompts(DataSource ds) {
        this.ds = ds;
    }

    public Optional<Prompt> newest(String id) {
        return Jdbc.tx(ds, c -> newest(c, id));
    }

    /** One version of a template, as recorded (a replay rebuilds its prompt from the version the answer used). */
    public Optional<Prompt> version(String id, int version) {
        return Jdbc.tx(ds, c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT template, template_sha256, output_schema::text FROM llm_prompts "
                    + "WHERE prompt_id = ? AND version = ?")) {
                Jdbc.bind(ps, id, version);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(new Prompt(id, version, rs.getString(1), rs.getString(2), rs.getString(3))) : Optional.empty();
                }
            }
        });
    }

    static Optional<Prompt> newest(Connection c, String id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT version, template, template_sha256, output_schema::text FROM llm_prompts "
                + "WHERE prompt_id = ? ORDER BY version DESC LIMIT 1")) {
            Jdbc.bind(ps, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(new Prompt(id, rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4))) : Optional.empty();
            }
        }
    }

    /**
     * Makes {@code template} with {@code schemaJson} the newest version of {@code id}: nothing is written when it already is; otherwise a
     * new version is added. Two nodes starting at once may both try; the primary key lets one win and the other reads its row.
     */
    public Prompt ensure(String id, String template, String schemaJson, String by) {
        String sha = Hashes.sha256(template);
        String schema = Hashes.canonical(schemaJson);
        for (int tries = 0; ; tries++) {
            try {
                return Jdbc.tx(ds, c -> {
                    Optional<Prompt> now = newest(c, id);
                    if (now.isPresent() && now.get().sha256().equals(sha) && Hashes.canonical(now.get().outputSchema()).equals(schema)) {
                        return now.get();
                    }
                    int v = now.map(p -> p.version() + 1).orElse(1);
                    Jdbc.exec(c, "INSERT INTO llm_prompts (prompt_id, version, template, template_sha256, output_schema, created_by) "
                            + "VALUES (?, ?, ?, ?, ?::jsonb, ?)", id, v, template, sha, schema, by);
                    return new Prompt(id, v, template, sha, schema);
                });
            } catch (IllegalStateException e) {
                if (tries >= 2) {
                    throw e;
                }
            }
        }
    }
}
