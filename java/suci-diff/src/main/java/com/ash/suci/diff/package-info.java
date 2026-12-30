// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
/**
 * Semantic Diff (S16 §1, F-DIFF-01): two Editions of one Volume compared, numbers first, then triples, then text. This package holds the
 * signatures the s16-diff lane builds on: {@link com.ash.suci.diff.SemanticDiff} (the algorithm, {@code semantic-diff-1}: pure Java, no model,
 * no setting that changes its result), what it reads ({@link com.ash.suci.diff.Side}, {@link com.ash.suci.diff.Terms}) and what it gives
 * ({@link com.ash.suci.diff.DiffResult}, {@link com.ash.suci.diff.DiffItem}, {@link com.ash.suci.diff.Ref}, {@link com.ash.suci.diff.Counts}).
 * A stored diff holds references only, never text, a value or a label (ruling 1): the schema's {@code edition_diffs} and
 * {@code edition_diff_items} have no column that could hold one, and these types carry none out of the computation.
 */
package com.ash.suci.diff;
