// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * {@code model.card.approve}: PROPOSED to APPROVED, only with a passing exam run on that exact card. The card's author is the change's
 * subject, so neither they nor an agent or sponsor of theirs approves it, as for the proposer.
 */
@Component
public class CardApproveChange extends CardChanges {

    static final String KIND = "model.card.approve";

    private final ExamEvidence exams;

    public CardApproveChange(ExamEvidence exams) {
        this.exams = exams;
    }

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    String target() {
        return "APPROVED";
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        return Optional.of(read(payloadJson).author());
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        Card card = card(c, read(payloadJson), true);
        if (!card.state().equals("PROPOSED")) {
            throw new IllegalStateException("The model card is " + card.state() + ", not PROPOSED.");
        }
        if (exams.passing(c, card.sha256()).isEmpty()) {
            throw new IllegalStateException("No passing exam run tested this model card, so it cannot be approved.");
        }
        exec(c, "UPDATE model_cards SET state = 'APPROVED', approved_by = ?, approved_at = now(), approve_change_id = ? WHERE model_card_id = ?",
                approver, com.ash.suci.core.change.ChangeHandler.applying(c).changeId(), card.id());
        if (card.kind().equals("EMBED") && card.modelSha256() != null) {
            exec(c, "UPDATE embed_models SET model_card_id = ? WHERE sha256 = ?", card.id(), card.modelSha256());
        }
    }
}
