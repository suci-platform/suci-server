// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records;

import java.util.Objects;

/**
 * The three seats of a destruction (ruling 5): who proposed or decided it, who approved it, and the key custodian who carries it out. Three
 * different people, compared as four eyes compares them (an agent and its sponsor are one person: the schema's same_person). A seat not yet
 * taken is null and compares with nobody. The schema refuses the same (three_people), so this is the early answer, not the only one.
 */
public record Seats(String proposer, String approver, String executor) {

    /** Whether two principals are one person (the schema's same_person). */
    @FunctionalInterface
    public interface SamePerson {
        boolean test(String a, String b);

        /** Only a principal is itself: for callers that have no agents to fold. */
        SamePerson IDENTITY = Objects::equals;
    }

    /** The sentence a refused seat gets. */
    public static final String THREE_PEOPLE = "The proposer, the approver and the destroyer must be three different people.";

    /** Refuses seats that share a person. */
    public Seats check(SamePerson same) {
        if (clash(proposer, approver, same) || clash(proposer, executor, same) || clash(approver, executor, same)) {
            throw new RecordsException(RecordsException.Kind.REFUSED, THREE_PEOPLE);
        }
        return this;
    }

    /** These seats with the approver taken, checked. */
    public Seats approvedBy(String who, SamePerson same) {
        return new Seats(proposer, who, executor).check(same);
    }

    /** These seats with the executor taken, checked. */
    public Seats executedBy(String who, SamePerson same) {
        return new Seats(proposer, approver, who).check(same);
    }

    /** Whether all three seats are taken. */
    public boolean full() {
        return proposer != null && approver != null && executor != null;
    }

    private static boolean clash(String a, String b, SamePerson same) {
        return a != null && b != null && same.test(a, b);
    }
}
