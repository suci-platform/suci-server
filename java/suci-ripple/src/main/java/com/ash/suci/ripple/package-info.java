// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
/**
 * Impact Ripple (S16 §3, F-TRU-05): after an Edition is published, following {@code publication_log} by position, the documents that depend on
 * what changed (one hop: quoting facts, citations, pins; and Librarian answers, which get a notice) are found, and those whose owner can read
 * the new Edition get a task. This package holds the signatures the s16-ripple lane builds on: the vocabulary ({@link
 * com.ash.suci.ripple.RippleVocabulary}, {@link com.ash.suci.ripple.TaskKind}), the run ({@link com.ash.suci.ripple.RippleRun}), what a task
 * refers to ({@link com.ash.suci.ripple.Edge}, {@link com.ash.suci.ripple.TaskDetail}), who owns a document ({@link com.ash.suci.ripple.Owner})
 * and the three seams ({@link com.ash.suci.ripple.Dependents}, {@link com.ash.suci.ripple.Boundary}, {@link com.ash.suci.ripple.VolumeOwners}).
 *
 * <p>The implementations: {@link com.ash.suci.ripple.RippleMatcher} (follows the log, runs the jobs), {@link com.ash.suci.ripple.PgDependents},
 * {@link com.ash.suci.ripple.PgBoundary}, {@link com.ash.suci.ripple.PgVolumeOwners}, and the readers' side: {@link com.ash.suci.ripple.Tasks},
 * {@link com.ash.suci.ripple.AnswerNotices}, {@link com.ash.suci.ripple.RippleRuns} (ripple.oversee only), each given a
 * {@link com.ash.suci.ripple.Reader} built from the caller's Library Card now.
 *
 * <p>The rules every implementation keeps: a ripple runs after the publish, never inside it; no task crosses a read boundary, and an edge that
 * does not count is not stored, only counted ({@code ripple_runs.withheld}, read by {@code ripple.oversee} alone); the publisher sees no count,
 * total or hint of the dependents they cannot read; a run's tasks are written in one transaction at its end.
 */
package com.ash.suci.ripple;
