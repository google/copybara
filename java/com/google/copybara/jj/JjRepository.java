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
import com.google.copybara.exception.RepoException;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import javax.annotation.Nullable;

/**
 * A Jujutsu ({@code jj}) repository that can snapshot directories as commits and rebase a patch
 * stack onto a new base.
 *
 * <p>{@link CliJjRepository} implements this with a local {@code jj} binary.
 */
public interface JjRepository {

  /** A commit identifier in a Jujutsu (jj) repository. */
  record CommitId(String id) {
    public CommitId {
      checkNotNull(id, "Commit ID cannot be null");
      checkArgument(!id.isBlank(), "Commit ID cannot be blank");
    }
  }

  /**
   * Result of a 3-way rebase operation in a Jujutsu (jj) repository.
   *
   * @param hasConflicts whether any commit in the rebased stack contains conflicted files
   * @param tipCommitId the new commit identifier of the tip of the rebased stack
   * @param baseCommitId the new base commit identifier that the stack was rebased onto, if known
   * @param rebasedCommitIds all rebased patch commit identifiers in oldest-first order
   * @param conflictedCommitIds the subset of rebased commit identifiers that contain conflicts, in
   *     oldest-first order
   */
  record RebaseResult(
      boolean hasConflicts,
      CommitId tipCommitId,
      @Nullable CommitId baseCommitId,
      ImmutableList<CommitId> rebasedCommitIds,
      ImmutableList<CommitId> conflictedCommitIds) {
    public RebaseResult {
      checkNotNull(tipCommitId, "tipCommitId cannot be null");
      checkNotNull(rebasedCommitIds, "rebasedCommitIds cannot be null");
      checkNotNull(conflictedCommitIds, "conflictedCommitIds cannot be null");
    }

    public RebaseResult(boolean hasConflicts, CommitId tipCommitId) {
      this(
          hasConflicts,
          tipCommitId,
          /* baseCommitId= */ null,
          ImmutableList.of(),
          ImmutableList.of());
    }
  }

  /**
   * Snapshots the file tree in {@code sourceDir} as a new commit on top of the current working-copy
   * parent ({@code @-}).
   */
  @CanIgnoreReturnValue
  CommitId commitTree(Path sourceDir, String message) throws RepoException, IOException;

  /**
   * Snapshots the file tree in {@code sourceDir} as a new commit.
   *
   * @param sourceDir directory containing the files to snapshot
   * @param message commit description message
   * @param parent optional parent commit to branch from before snapshotting; if {@code null},
   *     commits on top of the current working-copy parent
   * @return the {@link CommitId} of the newly created commit
   */
  @CanIgnoreReturnValue
  CommitId commitTree(Path sourceDir, String message, @Nullable CommitId parent)
      throws RepoException, IOException;

  /**
   * Snapshots {@code dir} as a new base commit, rebases the patch stack {@code stackRoot::stackTip}
   * onto it, and, if the rebase has no conflicts, writes the resulting tip tree back into {@code
   * dir}.
   *
   * <p>The new base commit is created on top of the original base (the parent of {@code
   * stackRoot}), so a diff of the new base shows only the upstream changes. Each patch is 3-way
   * merged against its original parent.
   *
   * <p>If no rebased commit has conflicts, {@code dir} holds the full tree of the rebased tip on
   * return. Files that are not in the tip are removed from {@code dir}, and empty directories are
   * not preserved.
   *
   * <p>If any rebased commit has conflicts, {@code dir} is left unchanged: it still holds the new
   * base and does not contain the patches. Callers must check {@link RebaseResult#hasConflicts()}
   * before using {@code dir}. The conflicted stack stays in the repository, ending at {@link
   * RebaseResult#tipCommitId()}.
   *
   * @param dir directory holding the new base; overwritten with the rebased tip only if there are
   *     no conflicts
   * @param message description of the new base commit
   * @param stackRoot the first commit of the patch stack to rebase
   * @param stackTip the last commit of the patch stack to rebase
   * @return the {@link RebaseResult} with conflict status and the new tip {@link CommitId}
   * @throws RepoException if {@code stackRoot} is not an ancestor of {@code stackTip}, the stack
   *     contains a merge commit, or the backend fails
   */
  RebaseResult rebaseOnto(Path dir, String message, CommitId stackRoot, CommitId stackTip)
      throws RepoException, IOException;

  /**
   * Snapshots {@code dir} as a new base commit and rebases {@code stackRoot::stackTip} onto it,
   * optionally skipping materializing the rebased tip tree back into {@code dir}.
   *
   * <p>When {@code materializeTip} is {@code false}, implementations may leave {@code dir}
   * untouched even when the rebase has no conflicts, avoiding unnecessary file writes or tree reads
   * when the caller only needs the rebased commit stack for handoff.
   *
   * @implSpec The default implementation delegates to {@link #rebaseOnto(Path, String, CommitId,
   *     CommitId)}, which always materializes the rebased tip into {@code dir} when there are no
   *     conflicts.
   */
  default RebaseResult rebaseOnto(
      Path dir, String message, CommitId stackRoot, CommitId stackTip, boolean materializeTip)
      throws RepoException, IOException {
    return rebaseOnto(dir, message, stackRoot, stackTip);
  }

  /**
   * Returns a human-readable hint explaining how to inspect or resolve the rebased stack described
   * by {@code result} in this repository backend, if available.
   */
  default Optional<String> describeHandoff(RebaseResult result) {
    return Optional.empty();
  }
}
