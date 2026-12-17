/*
 * Copyright (C) 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.copybara.jj;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.collect.ImmutableList;
import com.google.copybara.exception.ValidationException;
import com.google.copybara.jj.JjRepository.CommitId;
import com.google.copybara.jj.JjRepository.RebaseResult;
import javax.annotation.Nullable;

/**
 * Thrown when rebasing a patch stack onto a new upstream requires manual resolution or patch
 * refresh before the migration can complete.
 */
public final class PatchConflictException extends ValidationException {

  /** Reason the rebased patch stack is handed off for resolution. */
  public enum Kind {
    /** Rebasing the patch stack onto the new upstream produced merge conflicts. */
    CONFLICT,
    /**
     * Rebasing succeeded without merge conflicts, but one or more patches no longer apply cleanly
     * without rebasing and need to be refreshed.
     */
    STALE_PATCH,
  }

  private final Kind kind;
  private final CommitId tipCommitId;
  @Nullable private final CommitId baseCommitId;
  private final ImmutableList<CommitId> rebasedCommitIds;
  private final ImmutableList<CommitId> conflictedCommitIds;

  public PatchConflictException(
      String message,
      Kind kind,
      CommitId tipCommitId,
      @Nullable CommitId baseCommitId,
      ImmutableList<CommitId> rebasedCommitIds,
      ImmutableList<CommitId> conflictedCommitIds) {
    super(message);
    this.kind = checkNotNull(kind, "kind cannot be null");
    this.tipCommitId = checkNotNull(tipCommitId, "tipCommitId cannot be null");
    this.baseCommitId = baseCommitId;
    this.rebasedCommitIds = checkNotNull(rebasedCommitIds, "rebasedCommitIds cannot be null");
    this.conflictedCommitIds =
        checkNotNull(conflictedCommitIds, "conflictedCommitIds cannot be null");
    if (kind == Kind.STALE_PATCH) {
      checkArgument(
          conflictedCommitIds.isEmpty(),
          "STALE_PATCH cannot have conflicted commits: %s",
          conflictedCommitIds);
    }
    if (!rebasedCommitIds.isEmpty()) {
      checkArgument(
          rebasedCommitIds.containsAll(conflictedCommitIds),
          "conflictedCommitIds %s must be a subset of rebasedCommitIds %s",
          conflictedCommitIds,
          rebasedCommitIds);
    }
  }

  public PatchConflictException(String message, Kind kind, RebaseResult rebaseResult) {
    this(
        message,
        kind,
        checkNotNull(rebaseResult, "rebaseResult cannot be null").tipCommitId(),
        rebaseResult.baseCommitId(),
        rebaseResult.rebasedCommitIds(),
        rebaseResult.conflictedCommitIds());
  }

  /** Returns why the rebased stack was handed off. */
  public Kind getKind() {
    return kind;
  }

  /** Returns the tip commit ID of the rebased stack. */
  public CommitId getTipCommitId() {
    return tipCommitId;
  }

  /** Returns the new upstream base commit ID that the stack was rebased onto, if known. */
  @Nullable
  public CommitId getBaseCommitId() {
    return baseCommitId;
  }

  /** Returns all rebased patch commit IDs in oldest-first order, or empty if unavailable. */
  public ImmutableList<CommitId> getRebasedCommitIds() {
    return rebasedCommitIds;
  }

  /** Returns the subset of rebased commit IDs that contain conflicts, in oldest-first order. */
  public ImmutableList<CommitId> getConflictedCommitIds() {
    return conflictedCommitIds;
  }
}
