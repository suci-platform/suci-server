// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.keys;

import com.ash.suci.core.CallNumber;
import java.util.Optional;
import java.util.UUID;

/**
 * Edition keys, managed in the database (ADR-013): data keys stored only wrapped by their ring's master key; encryption policies per
 * node; crypto-shredding. Who may call what (Key Custodian, approvals) is checked by the caller's service through the Library Card.
 */
public interface EditionKeys {

    /** The effective policy at a node: the deepest policy on its path; REQUIRED when none is set (secure by default). */
    EncryptionMode modeAt(CallNumber at);

    /** Sets a node's policy. Loosening below the inherited policy needs an approved change ({@code changeId}). */
    void setMode(CallNumber node, EncryptionMode mode, String by, UUID changeId);

    /**
     * How a new Edition at {@code at} is stored. Personal data is always ENVELOPE (otherwise it could never be erased from WORM storage):
     * refused where the policy is NONE. {@code wantEncrypted} matters only under OPTIONAL.
     */
    Protection decide(CallNumber at, boolean wantEncrypted, boolean personalData);

    /** A new data key for one Edition, wrapped by the deepest active key ring over {@code at}. */
    EditionKey newEditionKey(CallNumber at);

    /** The data subject's key (one per person, shared by every Edition about them), created when first needed. */
    EditionKey subjectKey(String subjectRef, CallNumber at);

    /** The data key, unwrapped; refused once destroyed. */
    EditionKey open(String keyId);

    /** The key's state, for receipts and the Governance UI. */
    Optional<String> state(String keyId);

    /**
     * Crypto-shredding: wipes the wrapped key for good. Refused while any Edition using it is under legal hold. Needs an approved change.
     */
    void destroy(String keyId, String by, UUID changeId);

    /** Registers a key ring; its master key is resolved by provider and reference (KMS ARN, HSM label, local key file). */
    void addRing(String ringId, String provider, String masterRef, CallNumber scope, String by);
}
