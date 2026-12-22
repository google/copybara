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

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static com.google.copybara.util.FileUtil.CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Joiner;
import com.google.common.base.MoreObjects;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Sets;
import com.google.common.io.MoreFiles;
import com.google.common.io.RecursiveDeleteOption;
import com.google.copybara.TransformWork;
import com.google.copybara.Transformation;
import com.google.copybara.TransformationStatus;
import com.google.copybara.WorkflowValidationContext;
import com.google.copybara.exception.NonReversibleValidationException;
import com.google.copybara.exception.RepoException;
import com.google.copybara.exception.ValidationException;
import com.google.copybara.jj.JjRepository.CommitId;
import com.google.copybara.jj.JjRepository.RebaseResult;
import com.google.copybara.transform.patch.PatchTransformation;
import com.google.copybara.util.FileUtil;
import com.google.copybara.util.SymlinkException;
import com.google.copybara.util.console.Console;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Optional;
import java.util.stream.Stream;
import javax.annotation.Nullable;
import net.starlark.java.syntax.Location;

/**
 * Applies a stack of patches ({@code patch.apply} transformations) directly to the newly imported
 * files when possible, or falls back to rebasing them from a reconstructed baseline with a jj 3-way
 * merge.
 *
 * <p>On a primary pass:
 *
 * <ol>
 *   <li>Tries to apply all transformations sequentially to the new upstream files (V_new) with zero
 *       fuzz. If all patches apply cleanly, succeeds immediately without reading the destination or
 *       using jj.
 *   <li>If any patch fails to apply directly, reconstructs the unpatched baseline (V_old) by
 *       reading the destination files and applying the reverse of each transformation, in reverse
 *       order.
 *   <li>Checks that applying the transformations to V_old reproduces the destination files exactly,
 *       and fails otherwise, because then V_old is wrong.
 *   <li>Applies each transformation to V_old again, creating one commit per transformation
 *       (C_1..C_N).
 *   <li>Rebases C_1..C_N onto V_new.
 *   <li>If any rebased commit has conflicts, fails with {@link PatchConflictException} ({@link
 *       PatchConflictException.Kind#CONFLICT}). If the rebase is clean, fails with {@link
 *       PatchConflictException} ({@link PatchConflictException.Kind#STALE_PATCH}) so the stale
 *       patch files can be refreshed from the rebased jj commit stack.
 * </ol>
 *
 * <p>The checkout directory must use the same layout as the destination (for example, run this
 * after any {@code core.move} into the destination path) and this should be the last transformation
 * that modifies files, so that V_old matches what the previous migration wrote.
 *
 * <p>On a secondary pass ({@link TransformWork#isPrimaryPass()} is false, for example the baseline
 * pass of regenerate), the transformations are applied directly without rebasing.
 */
public final class JjRebaseTransformation implements Transformation {

  /** How many differing files the round-trip check names in its error message. */
  private static final int MAX_REPORTED_DIFFERENCES = 10;

  private final ImmutableList<PatchTransformation> transformations;

  /** The reverse of each transformation, in the same order as {@link #transformations}. */
  private final ImmutableList<Transformation> reversals;

  private final Location location;

  JjRebaseTransformation(ImmutableList<PatchTransformation> transformations, Location location) {
    this.transformations = transformations;
    this.reversals =
        transformations.stream().map(PatchTransformation::reverse).collect(toImmutableList());
    this.location = checkNotNull(location);
  }

  @Override
  public TransformationStatus transform(TransformWork work)
      throws IOException, ValidationException, RepoException {
    Path checkoutDir = work.getCheckoutDir();
    Console console = work.getConsole();
    if (!work.isPrimaryPass()) {
      console.info(
          "jj.patch_on_baseline_and_rebase: non-primary pass, applying transformations without"
              + " rebasing.");
      return applyTransformationsDirectly(work);
    }
    // Save an untouched copy of V_new before attempting direct zero-fuzz application in
    // checkoutDir. If all patches apply cleanly, no baseline reconstruction or jj rebase is needed.
    Path upstreamDir = Files.createTempDirectory(checkoutDir.getParent(), "jj_upstream");
    Path destinationDir = null;
    Path baselineDir = null;
    try {
      copyFiles(checkoutDir, upstreamDir);
      Optional<String> stalePatch = tryApplyAllStrictly(checkoutDir);
      if (stalePatch.isEmpty()) {
        FileUtil.deleteRecursively(upstreamDir);
        upstreamDir = null;
        work.getTreeState().clearCache();
        return TransformationStatus.success();
      }
      String failingPatch = stalePatch.get();

      // Read the destination into its own directory so an untouched copy of the destination files
      // is kept for the round-trip check below.
      destinationDir = Files.createTempDirectory(checkoutDir.getParent(), "jj_destination");
      work.getDestinationReader()
          .copyDestinationFilesToDirectory(work.getDestinationFiles(), destinationDir);
      if (isEmptyDirectory(destinationDir)) {
        if (work.getLastRev() != null) {
          throw new ValidationException(
              "jj.patch_on_baseline_and_rebase found no destination files to rebuild the baseline"
                  + " from, but a previous migration exists. Make sure it runs after the files are"
                  + " moved to their destination paths, and that destination_files matches them.");
        }
        // lastRev is null on a first migration and in every CHANGE_REQUEST run.
        throw new ValidationException(
            String.format(
                "jj.patch_on_baseline_and_rebase: no destination files to rebase from, and patch"
                    + " '%s' failed to apply directly.",
                failingPatch));
      }

      baselineDir = Files.createTempDirectory(checkoutDir.getParent(), "jj_baseline");
      clearDirectory(checkoutDir);
      copyFiles(destinationDir, checkoutDir);

      console.progress("jj: Reconstructing the baseline by reversing the transformations");
      for (int i = transformations.size() - 1; i >= 0; i--) {
        reverseOnDestination(work, transformations.get(i), reversals.get(i));
      }

      // Check the baseline before creating any jj commits: applying the patches is cheap compared
      // to committing every intermediate tree, and a wrong baseline fails here.
      copyFiles(checkoutDir, baselineDir);
      reapplyOnBaseline(work);
      checkReproducesDestination(checkoutDir, destinationDir);
      // Delete each copy as soon as it is no longer needed, to keep fewer copies of the files on
      // disk at once.
      FileUtil.deleteRecursively(destinationDir);
      destinationDir = null;
      clearDirectory(checkoutDir);
      copyFiles(baselineDir, checkoutDir);
      FileUtil.deleteRecursively(baselineDir);
      baselineDir = null;

      JjRepository repo = work.getJjRepository();
      repo.commitTree(checkoutDir, "Reconstructed baseline");
      CommitId firstPatch = null;
      CommitId lastPatch = null;
      for (Transformation transformation : transformations) {
        runInner(work, transformation);
        CommitId patch = repo.commitTree(checkoutDir, transformation.describe());
        if (firstPatch == null) {
          firstPatch = patch;
        }
        lastPatch = patch;
      }

      console.progress("jj: Rebasing the transformations onto the imported upstream");
      // Always throws PatchConflictException (CONFLICT or STALE_PATCH), so skip materializing the
      // rebased tip tree back to disk.
      RebaseResult result =
          repo.rebaseOnto(
              upstreamDir, "Imported upstream", firstPatch, lastPatch, /* materializeTip= */ false);
      Optional<String> handoff = repo.describeHandoff(result);
      if (result.hasConflicts()) {
        String baseMessage =
            String.format(
                "Rebasing the transformations onto the imported upstream produced conflicts. The"
                    + " conflicted jj commit stack ends at commit %s.",
                result.tipCommitId().id());
        throw new PatchConflictException(
            appendHandoffHint(baseMessage, handoff), PatchConflictException.Kind.CONFLICT, result);
      }
      String baseMessage =
          String.format(
              "Rebasing the transformations onto the imported upstream succeeded cleanly, but"
                  + " patch '%s' no longer applies directly and must be refreshed. The rebased jj"
                  + " commit stack ends at commit %s.",
              failingPatch, result.tipCommitId().id());
      throw new PatchConflictException(
          appendHandoffHint(baseMessage, handoff), PatchConflictException.Kind.STALE_PATCH, result);
    } finally {
      deleteIfPresent(destinationDir);
      deleteIfPresent(upstreamDir);
      deleteIfPresent(baselineDir);
    }
  }

  private Optional<String> tryApplyAllStrictly(Path dir) throws IOException, ValidationException {
    for (PatchTransformation transformation : transformations) {
      Optional<String> failedPatch = transformation.tryApplyStrictly(dir);
      if (failedPatch.isPresent()) {
        return failedPatch;
      }
    }
    return Optional.empty();
  }

  private static String appendHandoffHint(String baseMessage, Optional<String> handoff) {
    return handoff.map(hint -> baseMessage + " " + hint).orElse(baseMessage);
  }

  private static void copyFiles(Path from, Path to) throws IOException, ValidationException {
    try {
      FileUtil.copyFilesRecursively(from, to, FAIL_OUTSIDE_SYMLINKS);
    } catch (SymlinkException e) {
      throw new ValidationException(
          "Cannot copy files because of an outside or broken symlink: " + e.getMessage(), e);
    }
  }

  private static void deleteIfPresent(@Nullable Path dir) throws IOException {
    if (dir != null) {
      FileUtil.deleteRecursively(dir);
    }
  }

  /**
   * Checks that applying the transformations to the reconstructed baseline reproduced the
   * destination files exactly.
   *
   * <p>If it didn't, the baseline is wrong, for example because a patch was reversed at a different
   * offset or with fuzz, and rebasing onto it could write wrong content without any conflict.
   */
  @VisibleForTesting
  static void checkReproducesDestination(Path reapplied, Path destination)
      throws IOException, ValidationException {
    ImmutableSortedSet<String> differences = findDifferences(reapplied, destination);
    if (differences.isEmpty()) {
      return;
    }
    String reported = Joiner.on(", ").join(Iterables.limit(differences, MAX_REPORTED_DIFFERENCES));
    if (differences.size() > MAX_REPORTED_DIFFERENCES) {
      reported += String.format(" and %d more", differences.size() - MAX_REPORTED_DIFFERENCES);
    }
    throw new ValidationException(
        String.format(
            "Cannot reconstruct the baseline: applying the transformations in"
                + " jj.patch_on_baseline_and_rebase to the reconstructed baseline doesn't"
                + " reproduce the destination files. Files that differ: %s. This happens if a"
                + " transformation is new or was changed since the last migration, if the"
                + " destination was edited in the lines a transformation changes, or if a patch"
                + " was reversed with fuzz. For a new or changed transformation, move it out of"
                + " jj.patch_on_baseline_and_rebase for one migration and then move it back in.",
            reported));
  }

  /** Returns the relative paths of the files that differ between two directory trees. */
  private static ImmutableSortedSet<String> findDifferences(Path left, Path right)
      throws IOException {
    ImmutableSet<Path> leftFiles = listFiles(left);
    ImmutableSet<Path> rightFiles = listFiles(right);
    ImmutableSortedSet.Builder<String> differences = ImmutableSortedSet.naturalOrder();
    for (Path file : Sets.symmetricDifference(leftFiles, rightFiles)) {
      differences.add(file.toString());
    }
    for (Path file : Sets.intersection(leftFiles, rightFiles)) {
      if (!sameContent(left.resolve(file), right.resolve(file))) {
        differences.add(file.toString());
      }
    }
    return differences.build();
  }

  /** Returns the paths, relative to {@code dir}, of every file and symlink under {@code dir}. */
  private static ImmutableSet<Path> listFiles(Path dir) throws IOException {
    try (Stream<Path> paths = Files.walk(dir)) {
      return paths
          .filter(path -> !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
          .map(dir::relativize)
          .collect(toImmutableSet());
    }
  }

  private static boolean sameContent(Path left, Path right) throws IOException {
    boolean leftIsLink = Files.isSymbolicLink(left);
    if (leftIsLink != Files.isSymbolicLink(right)) {
      return false;
    }
    if (leftIsLink) {
      return Files.readSymbolicLink(left).equals(Files.readSymbolicLink(right));
    }
    return Files.mismatch(left, right) == -1;
  }

  private TransformationStatus applyTransformationsDirectly(TransformWork work)
      throws IOException, ValidationException, RepoException {
    applyAll(work);
    // Inner transformations may have notified the TreeState; don't let the enclosing
    // Sequence keep a cache that was built inside this transformation.
    work.getTreeState().clearCache();
    return TransformationStatus.success();
  }

  /**
   * Runs an inner transformation on the checkout directory.
   *
   * <p>The checkout directory is replaced several times during this transformation, and inner
   * transformations may notify the {@link com.google.copybara.treestate.TreeState}, so the cached
   * file list is cleared before each run.
   */
  private static void runInner(TransformWork work, Transformation transformation)
      throws IOException, ValidationException, RepoException {
    work.getTreeState().clearCache();
    // patch.apply doesn't report no-ops, so the status carries no information here.
    var _ = transformation.transform(work);
  }

  /** Applies every transformation, in order, to the checkout directory. */
  private void applyAll(TransformWork work) throws IOException, ValidationException, RepoException {
    for (Transformation transformation : transformations) {
      runInner(work, transformation);
    }
  }

  /**
   * Applies every transformation to the reconstructed baseline in the checkout directory.
   *
   * <p>This only fails if a patch was reversed at a different place than where it now applies, so
   * the baseline is wrong.
   */
  private void reapplyOnBaseline(TransformWork work)
      throws IOException, ValidationException, RepoException {
    try {
      applyAll(work);
    } catch (ValidationException e) {
      throw new ValidationException(
          "Cannot reconstruct the baseline: the transformations in"
              + " jj.patch_on_baseline_and_rebase reversed cleanly on the destination files but"
              + " don't apply again to the reconstructed baseline. This happens if the destination"
              + " was edited near the lines a transformation changes, so that a patch was reversed"
              + " at a different place than where it applies.",
          e);
    }
  }

  /**
   * Applies {@code reversal}, the reverse of {@code transformation}, to the destination files in
   * the checkout directory.
   */
  private static void reverseOnDestination(
      TransformWork work, Transformation transformation, Transformation reversal)
      throws IOException, ValidationException, RepoException {
    try {
      runInner(work, reversal);
    } catch (ValidationException e) {
      throw new ValidationException(
          String.format(
              "Cannot reconstruct the baseline: reversing '%s' failed on the destination files."
                  + " Every patch in jj.patch_on_baseline_and_rebase must reverse cleanly"
                  + " on the destination files. This fails if the patch is new or was"
                  + " changed since the last migration, if the destination was not produced by"
                  + " this workflow (for example, the first migration with --init-history or"
                  + " --last-rev), if the destination was edited in the lines the transformation"
                  + " changes, if a later transformation changes the same lines, or if this runs"
                  + " before the files are moved to their destination paths. For a new or changed"
                  + " transformation, move it out of jj.patch_on_baseline_and_rebase for one"
                  + " migration and then move it back in.",
              transformation.describe()),
          e);
    }
  }

  private static void clearDirectory(Path dir) throws IOException {
    MoreFiles.deleteDirectoryContents(dir, RecursiveDeleteOption.ALLOW_INSECURE);
  }

  private static boolean isEmptyDirectory(Path dir) throws IOException {
    try (Stream<Path> entries = Files.list(dir)) {
      return entries.findAny().isEmpty();
    }
  }

  @Override
  public void validate(WorkflowValidationContext context) throws ValidationException {
    if (context.smartPrune()) {
      throw new ValidationException(
          "jj.patch_on_baseline_and_rebase cannot be used with smart_prune. Remove one or the"
              + " other.");
    }
    if (context.mergeImport()) {
      throw new ValidationException(
          "jj.patch_on_baseline_and_rebase cannot be used with merge_import. Remove one or the"
              + " other.");
    }
  }

  @Override
  public Transformation reverse() throws NonReversibleValidationException {
    throw new NonReversibleValidationException(
        "jj.patch_on_baseline_and_rebase is not reversible. Set reversible_check = False, or"
            + " pass its inner transformations to core.reverse() instead.");
  }

  @Override
  public String describe() {
    return "jj.patch_on_baseline_and_rebase";
  }

  @Override
  public Location location() {
    return location;
  }

  @Override
  public String toString() {
    return MoreObjects.toStringHelper(this)
        .add("transformations", transformations)
        .add("location", location)
        .toString();
  }
}
