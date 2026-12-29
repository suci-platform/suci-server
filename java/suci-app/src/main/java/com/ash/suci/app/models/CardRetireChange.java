// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import com.ash.suci.core.change.ChangeHandler;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** {@code model.card.retire}: the model stops passing the gate. It narrows what may run, so it needs no exam run. */
@Component
public class CardRetireChange extends CardChanges {

    static final String KIND = "model.card.retire";

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    String target() {
        return "RETIRED";
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        return Optional.empty();
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        Card card = card(c, read(payloadJson), true);
        if (card.state().equals("RETIRED")) {
            throw new IllegalStateException("The model card is already retired.");
        }
        exec(c, "UPDATE model_cards SET state = 'RETIRED', retired_by = ?, retired_at = now(), retire_change_id = ? WHERE model_card_id = ?",
                approver, ChangeHandler.applying(c).changeId(), card.id());
        // back to the newest card still approved for the same file, or none
        exec(c, "UPDATE embed_models SET model_card_id = (SELECT model_card_id FROM model_cards m WHERE m.state = 'APPROVED' AND m.kind = 'EMBED' "
                + "AND m.model_sha256 = embed_models.sha256 ORDER BY version DESC LIMIT 1) WHERE model_card_id = ?", card.id());
    }
}
