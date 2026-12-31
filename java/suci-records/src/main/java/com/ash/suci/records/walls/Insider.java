// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.walls;

/** Who is inside a wall: a person or a group, never an agent (an agent is inside only when every person behind it is). */
public sealed interface Insider {
    record Person(String principalId) implements Insider {
    }

    record Group(String groupId) implements Insider {
    }
}
