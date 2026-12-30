// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records;

import java.util.List;

/**
 * The names S17 adds, as the schema has them: permissions, the role, maker-checker kinds, task kinds, work kinds, the lease, the cache epoch
 * and the audit actions. One place, so a lane never spells one twice.
 */
public final class RecordsVocabulary {

    // ------------------------------------------------------------------------------------------------------------------ permissions
    public static final String WALL_MANAGE = "wall.manage";
    public static final String WALL_CROSS_APPROVE = "wall.cross.approve";
    public static final String BREAKGLASS_REQUEST = "breakglass.request";
    public static final String BREAKGLASS_APPROVE = "breakglass.approve";
    public static final String BREAKGLASS_REVIEW = "breakglass.review";
    public static final String HOLD_MANAGE = "hold.manage";
    public static final String RETENTION_MANAGE = "retention.manage";
    public static final String DISPOSITION_DECIDE = "disposition.decide";
    public static final String KEYS_MANAGE = "keys.manage";
    public static final String DSAR_MANAGE = "dsar.manage";
    public static final String ERASURE_PROPOSE = "erasure.propose";
    public static final String WORKFLOW_MANAGE = "workflow.manage";
    public static final String AUDIT_READ = "audit.read";

    /** The platform role S17 adds: dsar.manage and erasure.propose, and no content.read. */
    public static final String PRIVACY_OFFICER = "privacy-officer";

    // ------------------------------------------------------------------------------------------- maker-checker kinds (admin_changes.kind)
    public static final String CHANGE_WALL_OPEN = "wall.open";
    public static final String CHANGE_WALL_INSIDER_ADD = "wall.insider.add";
    public static final String CHANGE_WALL_NODE_REMOVE = "wall.node.remove";
    public static final String CHANGE_WALL_CLOSE = "wall.close";
    public static final String CHANGE_WALL_CROSS = "wall.cross";
    public static final String CHANGE_BREAKGLASS_OPEN = "breakglass.open";
    public static final String CHANGE_MATTER_RELEASE = "matter.release";
    public static final String CHANGE_RETENTION_SCHEDULE_SET = "retention.schedule.set";
    public static final String CHANGE_RETENTION_BIND = "retention.bind";
    public static final String CHANGE_DISPOSITION_APPROVE = "disposition.approve";
    public static final String CHANGE_ERASURE_APPROVE = "erasure.approve";
    public static final String CHANGE_DSAR_OPEN = "dsar.open";
    public static final String CHANGE_WORKFLOW_BIND = "workflow.bind";
    /** R1's: the key custodian's crypto-shred, which disposition and erasure carry out. */
    public static final String CHANGE_KEY_SHRED = "key.shred";

    /** Every maker-checker kind S17 adds. */
    public static final List<String> CHANGE_KINDS = List.of(CHANGE_WALL_OPEN, CHANGE_WALL_INSIDER_ADD, CHANGE_WALL_NODE_REMOVE, CHANGE_WALL_CLOSE,
            CHANGE_WALL_CROSS, CHANGE_BREAKGLASS_OPEN, CHANGE_MATTER_RELEASE, CHANGE_RETENTION_SCHEDULE_SET, CHANGE_RETENTION_BIND,
            CHANGE_DISPOSITION_APPROVE, CHANGE_ERASURE_APPROVE, CHANGE_DSAR_OPEN, CHANGE_WORKFLOW_BIND);

    // ------------------------------------------------------------------------------------------------------------ tasks (tasks.kind)
    public static final String TASK_REVIEW_STEP = "review.step";
    public static final String TASK_DISPOSITION_REVIEW = "disposition.review";
    public static final String TASK_DSAR_REVIEW = "dsar.review";
    public static final String TASK_HOLD_NOTICE = "hold.notice";
    public static final String TASK_BREAKGLASS_REVIEW = "breakglass.review";
    public static final String TASK_CROSSING_REVIEW = "crossing.review";

    /** The task kinds S17 adds; each is about a subject_id, never a ripple's columns. */
    public static final List<String> TASK_KINDS = List.of(TASK_REVIEW_STEP, TASK_DISPOSITION_REVIEW, TASK_DSAR_REVIEW, TASK_HOLD_NOTICE,
            TASK_BREAKGLASS_REVIEW, TASK_CROSSING_REVIEW);

    // ------------------------------------------------------------------------------------------------------ background work and caches
    public static final String WORK_RETENTION_SWEEP = "retention.sweep";
    public static final String WORK_DSAR_SEARCH = "dsar.search";
    public static final String WORK_DISPOSITION_DESTROY = "disposition.destroy";
    /** The lease the retention sweep runs under (named in the schema since R1). */
    public static final String LEASE_RETENTION_SWEEP = "retention-sweep";
    /** The cache epoch walls, crossings and break-glass bump (with acl and library-card-scope). */
    public static final String EPOCH_WALLS = "walls";

    // ----------------------------------------------------------------------------------------------------------------- audit actions
    public static final String AUDIT_WALL_OPEN = "wall.open";
    public static final String AUDIT_WALL_CHANGE = "wall.change";
    public static final String AUDIT_WALL_CROSS = "wall.cross";
    public static final String AUDIT_WALL_CROSS_END = "wall.cross.end";
    public static final String AUDIT_BREAKGLASS_OPEN = "breakglass.open";
    public static final String AUDIT_BREAKGLASS_CLOSE = "breakglass.close";
    public static final String AUDIT_BREAKGLASS_REVIEW = "breakglass.review";
    public static final String AUDIT_MATTER_OPEN = "matter.open";
    public static final String AUDIT_MATTER_SCOPE = "matter.scope";
    public static final String AUDIT_MATTER_RELEASE = "matter.release";
    public static final String AUDIT_RETENTION_EVENT = "retention.event";
    public static final String AUDIT_DISPOSITION = "disposition";
    public static final String AUDIT_CERTIFICATE = "certificate";
    public static final String AUDIT_DSAR = "dsar";
    public static final String AUDIT_ERASURE = "erasure";
    public static final String AUDIT_WORKFLOW = "workflow";

    // --------------------------------------------------------------------------------------------------------------------- sentences
    /** What the person who asked hears when a hold refuses a destruction, whichever matter holds (PgEditionKeys.LEGAL_HOLD says the same). */
    public static final String REFUSED_HOLD = "Refused: under legal hold.";
    /** The certificate's one sentence from LIMITS: what a destruction does not reach. */
    public static final String CERTIFICATE_LIMITS = "This certifies the Edition's key and Sūci's own copies; backups, WAL archives and an external graph store's "
            + "logs keep what they hold until their own retention ends.";

    private RecordsVocabulary() {
    }
}
