// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import java.util.Objects;

/**
 * Who a document's tasks belong to (owner decision 2): the person or group named in {@code volume_owners}, or, with none, whoever holds
 * {@code content.curate} at the Volume. An agent is never an owner. Owning grants nothing: who sees a task is decided at read time. A pin task
 * has no owner here: it is for its Shelf's editors.
 */
public sealed interface Owner permits Owner.Person, Owner.Group, Owner.Curators {

    /** A person ({@code tasks.assignee_principal}). */
    record Person(String principal) implements Owner {
        public Person {
            Objects.requireNonNull(principal, "principal");
        }
    }

    /** A group ({@code tasks.assignee_group}). */
    record Group(String group) implements Owner {
        public Group {
            Objects.requireNonNull(group, "group");
        }
    }

    /** No owner named: the holders of {@link #PERMISSION} at the Volume ({@code tasks.by_permission}). */
    record Curators() implements Owner {
        public static final String PERMISSION = "content.curate";
    }
}
