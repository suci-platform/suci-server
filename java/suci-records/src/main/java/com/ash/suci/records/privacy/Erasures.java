// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.privacy;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Erasure per Edition (owner decision 6). erasure.propose names Editions; a held one refuses the whole request at once with the hold
 * sentence; a compliance officer approves (erasure.approve); keys.manage, a third person, destroys each with key.shred and a certificate.
 */
public interface Erasures {

    /**
     * Proposes erasing these Editions; the request's id. When any of them is held, the request is recorded REFUSED_HOLD and the call is
     * refused with the hold sentence (§3).
     */
    UUID propose(ErasureBasis basis, UUID caseId, List<UUID> cards, String reason, String actor);

    /** The id of the proposed erasure.approve change. */
    UUID proposeApproval(UUID request, String reason, String actor);

    /** Destroys one approved Edition; the certificate's id. */
    UUID destroy(UUID request, UUID card, String actor);

    Optional<ErasureRequest> read(UUID request, String actor);

    /** Every request, for whoever may read them; nothing for anyone else. */
    List<ErasureRequest> requests(String actor);

    /** Each Edition of a request: its state, its destroyer and its certificate. Empty for anyone who may not read the request. */
    List<ErasedEdition> editions(UUID request, String actor);
}
