// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.identity;

import java.time.Duration;
import java.util.Optional;

/**
 * Users, passwords and sign-in sessions (the server's side of sign-in; Drishti's {@code drishti-identity}). The console never sees a
 * password hash: it asks {@link #verify}, then {@link #openSession}, and on later requests {@link #session}.
 */
public interface Identities {

    /** The profile when the password is right and the user may sign in (active); empty otherwise, without saying which. */
    Optional<UserProfile> verify(String username, String password);

    /** Sets a password (PBKDF2, see {@link Passwords}). */
    void setPassword(String username, String password, boolean mustChange);

    /** The profile as it is now; empty for an unknown or inactive user. */
    Optional<UserProfile> profile(String username);

    /** Opens a session for a user just verified. */
    AuthSession openSession(String username, Duration length);

    /** The session if it still stands (not ended, not expired, user still active). */
    Optional<AuthSession> session(String sessionId);

    /** Ends a session (sign-out). */
    void endSession(String sessionId);

    /**
     * Creates the first administrator when no account has a password yet (as Drishti's seed admin): the user, its password and its roles
     * over the whole installation. Safe when several nodes start at once: only one creates it. Returns true when it did.
     */
    default boolean seedIfEmpty(String username, String displayName, String password, java.util.List<String> roles) {
        return seedAccountsIfEmpty(java.util.List.of(new SeedAccount(username, displayName, password, roles)));
    }

    /** One account to seed: its password in the clear (hashed by the store), its roles over the whole installation. */
    record SeedAccount(String username, String displayName, String password, java.util.List<String> roles) {
    }

    /**
     * As {@link #seedIfEmpty} for several accounts in one transaction: all are created, or (some account already has a password) none.
     * The first administrator and the first approver must appear together, or a grant could wait for a second person who does not exist.
     */
    boolean seedAccountsIfEmpty(java.util.List<SeedAccount> accounts);

    /**
     * The usernames ever created by {@link #seedAccountsIfEmpty}, whatever names the configuration gave them (S9 gate 11): production
     * checks each of them, not only the two built-in names, for the published passwords.
     */
    default java.util.List<String> seededUsernames() {
        return java.util.List.of();
    }

    /** Whether the account still signs in with this password (the production profile refuses published passwords). */
    default boolean signsInWith(String username, String password) {
        return verify(username, password).isPresent();
    }

    /**
     * S18, the pilot kit: sets a password marked demo for an active user. It signs in only while the server runs under the demo mark
     * ({@code suci.demo}), which the production profile refuses; any later {@link #setPassword} clears the mark. Refused without the mark.
     */
    default void setDemoPassword(String username, String password) {
        throw new IdentityException("demo passwords are not kept by this store");
    }

    /** S18: the active users whose password is a demo password, sorted (the console's sign-in page lists them under the demo mark). */
    default java.util.List<String> demoUsernames() {
        return java.util.List.of();
    }
}
