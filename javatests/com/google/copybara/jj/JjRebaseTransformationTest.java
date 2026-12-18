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

import static com.google.common.truth.Truth.assertThat;
import static com.google.copybara.testing.FileSubjects.assertThatPath;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.copybara.DestinationReader;
import com.google.copybara.LazyResourceLoader;
import com.google.copybara.TransformWork;
import com.google.copybara.Workflow;
import com.google.copybara.WorkflowValidationContext;
import com.google.copybara.WriterContext;
import com.google.copybara.authoring.Author;
import com.google.copybara.exception.RepoException;
import com.google.copybara.exception.ValidationException;
import com.google.copybara.jj.JjRepository.CommitId;
import com.google.copybara.jj.JjRepository.RebaseResult;
import com.google.copybara.testing.DummyOrigin;
import com.google.copybara.testing.DummyRevision;
import com.google.copybara.testing.OptionsBuilder;
import com.google.copybara.testing.PathDestinationReader;
import com.google.copybara.testing.RecordsProcessCallDestination;
import com.google.copybara.testing.SkylarkTestExecutor;
import com.google.copybara.testing.TransformResults;
import com.google.copybara.testing.TransformWorks;
import com.google.copybara.util.FileUtil;
import com.google.copybara.util.FileUtil.CopySymlinkStrategy;
import com.google.copybara.util.Glob;
import com.google.copybara.util.console.Message.MessageType;
import com.google.copybara.util.console.testing.TestingConsole;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.annotation.Nullable;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class JjRebaseTransformationTest {

  private static final String PATCH_LINE_3 =
      """
      diff --git a/file.txt b/file.txt
      --- a/file.txt
      +++ b/file.txt
      @@ -1,3 +1,3 @@
       a
       b
      -c
      +patched
      """;

  private static final String PATCH_LINE_5 =
      """
      diff --git a/file.txt b/file.txt
      --- a/file.txt
      +++ b/file.txt
      @@ -3,3 +3,3 @@
       patched
       d
      -e
      +patched again
      """;

  private static final String PATCH_SECOND_FILE =
      """
      diff --git a/second.txt b/second.txt
      --- a/second.txt
      +++ b/second.txt
      @@ -1,3 +1,3 @@
       a
       b
      -c
      +patched second
      """;

  private static final String PATCH_NO_CONTEXT =
      """
      diff --git a/file.txt b/file.txt
      --- a/file.txt
      +++ b/file.txt
      @@ -1 +1 @@
      -c
      +X
      """;

  @Rule public final TemporaryFolder tempFolder = new TemporaryFolder();

  private OptionsBuilder options;
  private TestingConsole console;
  private SkylarkTestExecutor skylark;
  private Path workdir;
  private Path checkoutDir;
  private Path destinationDir;
  private RecordsProcessCallDestination destination;

  @Before
  public void setUp() throws Exception {
    destination = new RecordsProcessCallDestination();
    workdir = tempFolder.newFolder("workdir").toPath();
    checkoutDir = Files.createDirectories(workdir.resolve("checkout"));
    destinationDir = tempFolder.newFolder("destination").toPath();
    console = new TestingConsole();
    options =
        new OptionsBuilder()
            .setConsole(console)
            .setEnvironment(CliJjRepositoryTest.getJjEnv())
            .setHomeDir(tempFolder.newFolder("home").toString());
    options.jj.jjBin = CliJjRepositoryTest.setUpJjBin();
    options.patch.useGitApply = false;
    options.patch.skipVersionCheck = false;
    skylark =
        new SkylarkTestExecutor(options)
            .addConfigFile("line3.patch", PATCH_LINE_3)
            .addConfigFile("line5.patch", PATCH_LINE_5)
            .addConfigFile("second.patch", PATCH_SECOND_FILE)
            .addConfigFile("no_context.patch", PATCH_NO_CONTEXT)
            .addConfigFile("patches/series", "line3.patch\n")
            .addConfigFile("patches/line3.patch", PATCH_LINE_3);
  }

  @Test
  public void transform_upstreamChangeOutsidePatchContext_appliesDirectlyWithoutLoadingJjRepo()
      throws Exception {
    writeFile(checkoutDir, "header\na\nb\nc\n");
    JjRebaseTransformation transformation = create("[patch.apply(patches = ['line3.patch'])]");
    TransformWork work =
        TransformWorks.of(checkoutDir, "message", console, DestinationReader.NOT_IMPLEMENTED)
            .withJjRepository(_ -> {
              throw new AssertionError("jj repository must not be loaded on clean apply");
            })
            .withDestinationFiles(Glob.ALL_FILES);

    var _ = transformation.transform(work);

    assertThatPath(checkoutDir)
        .containsFile("file.txt", "header\na\nb\npatched\n")
        .containsNoMoreFiles();
  }

  @Test
  public void transform_refreshedPatchForNewUpstream_appliesDirectlyWithoutReversingOldDestination()
      throws Exception {
    // Destination still holds the old patched file, while the patch has been refreshed for the new
    // upstream. Plain-apply-first succeeds without trying to reverse the refreshed patch on old
    // destination.
    String refreshedPatch =
        """
        diff --git a/file.txt b/file.txt
        --- a/file.txt
        +++ b/file.txt
        @@ -1,3 +1,3 @@
         upstream a
         b
        -c
        +patched
        """;
    skylark.addConfigFile("refreshed.patch", refreshedPatch);
    writeFile(destinationDir, "a\nb\npatched\n");
    writeFile(checkoutDir, "upstream a\nb\nc\n");
    JjRebaseTransformation transformation = create("[patch.apply(patches = ['refreshed.patch'])]");

    var _ = transformation.transform(newWork());

    assertThatPath(checkoutDir)
        .containsFile("file.txt", "upstream a\nb\npatched\n")
        .containsNoMoreFiles();
    assertThat(Files.exists(workdir.resolve("jj_repo"))).isFalse();
  }

  @Test
  public void transform_upstreamChangesContextLine_throwsStalePatch() throws Exception {
    // Changing line 1 from 'a' to 'upstream a' is a fuzz-1 match for GNU patch, so zero-fuzz
    // plain apply rejects it while jj merges cleanly and hands off as STALE_PATCH.
    writeFile(destinationDir, "a\nb\npatched\n");
    writeFile(checkoutDir, "upstream a\nb\nc\n");
    JjRebaseTransformation transformation = create("[patch.apply(patches = ['line3.patch'])]");

    PatchConflictException e =
        assertThrows(PatchConflictException.class, () -> transformation.transform(newWork()));

    assertThat(e.getKind()).isEqualTo(PatchConflictException.Kind.STALE_PATCH);
    assertThat(e.getBaseCommitId()).isNotNull();
    assertThat(e.getRebasedCommitIds()).containsExactly(e.getTipCommitId());
    assertThat(e.getConflictedCommitIds()).isEmpty();
    assertThat(e).hasMessageThat().contains("line3.patch");
    assertThat(e).hasMessageThat().contains("ends at commit " + e.getTipCommitId().id() + ".");
    assertThat(e)
        .hasMessageThat()
        .contains(
            "jj --repository " + workdir.resolve("jj_repo") + " edit " + e.getTipCommitId().id());
    assertThatPath(checkoutCommit(e.getTipCommitId()))
        .containsFile("file.txt", "upstream a\nb\npatched\n")
        .containsNoMoreFiles();
  }

  @Test
  public void transform_twoPatchesWithStaleFirstPatch_throwsStalePatchWithBothCommits()
      throws Exception {
    writeFile(destinationDir, "a\nb\npatched\nd\npatched again\n");
    writeFile(checkoutDir, "upstream a\nb\nc\nd\ne\n");
    JjRebaseTransformation transformation =
        create("[patch.apply(patches = ['line3.patch']), patch.apply(patches = ['line5.patch'])]");

    PatchConflictException e =
        assertThrows(PatchConflictException.class, () -> transformation.transform(newWork()));

    assertThat(e.getKind()).isEqualTo(PatchConflictException.Kind.STALE_PATCH);
    assertThat(e.getRebasedCommitIds()).hasSize(2);
    assertThat(e.getRebasedCommitIds().get(1)).isEqualTo(e.getTipCommitId());
    assertThat(e.getConflictedCommitIds()).isEmpty();
    assertThat(e).hasMessageThat().contains("line3.patch");
    assertThatPath(checkoutCommit(e.getTipCommitId()))
        .containsFile("file.txt", "upstream a\nb\npatched\nd\npatched again\n")
        .containsNoMoreFiles();
  }

  @Test
  public void transform_secondPatchStale_throwsStalePatchNamingSecondPatch() throws Exception {
    writeFile(destinationDir, "a\nb\npatched\n");
    Files.writeString(destinationDir.resolve("second.txt"), "a\nb\npatched second\n", UTF_8);
    writeFile(checkoutDir, "a\nb\nc\n");
    Files.writeString(checkoutDir.resolve("second.txt"), "upstream a\nb\nc\n", UTF_8);
    JjRebaseTransformation transformation =
        create("[patch.apply(patches = ['line3.patch']), patch.apply(patches = ['second.patch'])]");

    PatchConflictException e =
        assertThrows(PatchConflictException.class, () -> transformation.transform(newWork()));

    assertThat(e.getKind()).isEqualTo(PatchConflictException.Kind.STALE_PATCH);
    assertThat(e.getRebasedCommitIds()).hasSize(2);
    assertThat(e.getConflictedCommitIds()).isEmpty();
    assertThat(e).hasMessageThat().contains("second.patch");
    assertThatPath(checkoutCommit(e.getBaseCommitId()))
        .containsFile("file.txt", "a\nb\nc\n")
        .containsFile("second.txt", "upstream a\nb\nc\n")
        .containsNoMoreFiles();
    assertThatPath(checkoutCommit(e.getTipCommitId()))
        .containsFile("file.txt", "a\nb\npatched\n")
        .containsFile("second.txt", "upstream a\nb\npatched second\n")
        .containsNoMoreFiles();
  }

  @Test
  public void transform_multiPatchTransformation_namesFailingPatchFile() throws Exception {
    writeFile(destinationDir, "a\nb\npatched\n");
    Files.writeString(destinationDir.resolve("second.txt"), "a\nb\npatched second\n", UTF_8);
    writeFile(checkoutDir, "a\nb\nc\n");
    Files.writeString(checkoutDir.resolve("second.txt"), "upstream a\nb\nc\n", UTF_8);
    JjRebaseTransformation transformation =
        create("[patch.apply(patches = ['line3.patch', 'second.patch'])]");

    PatchConflictException e =
        assertThrows(PatchConflictException.class, () -> transformation.transform(newWork()));

    assertThat(e.getKind()).isEqualTo(PatchConflictException.Kind.STALE_PATCH);
    assertThat(e).hasMessageThat().contains("'second.patch'");
  }

  @Test
  public void transform_patchAlreadyUpstream_throwsStalePatch() throws Exception {
    // patch.apply on its own fails here: GNU patch with --forward rejects the hunk as "Reversed
    // (or previously applied)". The jj merge sees the same change on both sides and is clean, so
    // it hands off as STALE_PATCH to drop or refresh the redundant patch file.
    writeFile(destinationDir, "a\nb\npatched\n");
    writeFile(checkoutDir, "a\nb\npatched\n");
    JjRebaseTransformation transformation = create("[patch.apply(patches = ['line3.patch'])]");

    PatchConflictException e =
        assertThrows(PatchConflictException.class, () -> transformation.transform(newWork()));

    assertThat(e.getKind()).isEqualTo(PatchConflictException.Kind.STALE_PATCH);
    assertThat(e.getConflictedCommitIds()).isEmpty();
    assertThat(e).hasMessageThat().contains("line3.patch");
    assertThatPath(checkoutCommit(e.getTipCommitId()))
        .containsFile("file.txt", "a\nb\npatched\n")
        .containsNoMoreFiles();
  }

  @Test
  public void transform_withGitApply_cleanUpgradeAppliesDirectly() throws Exception {
    options.patch.useGitApply = true;
    writeFile(checkoutDir, "a\nb\nc\n");
    Files.writeString(checkoutDir.resolve("other.txt"), "upstream\n", UTF_8);
    JjRebaseTransformation transformation = create("[patch.apply(patches = ['line3.patch'])]");

    var _ = transformation.transform(newWork());

    assertThatPath(checkoutDir)
        .containsFile("file.txt", "a\nb\npatched\n")
        .containsFile("other.txt", "upstream\n")
        .containsNoMoreFiles();
    assertThat(Files.exists(workdir.resolve("jj_repo"))).isFalse();
  }

  @Test
  public void transform_withGitApply_stalePatchThrowsStalePatch() throws Exception {
    options.patch.useGitApply = true;
    writeFile(destinationDir, "a\nb\npatched\n");
    writeFile(checkoutDir, "upstream a\nb\nc\n");
    JjRebaseTransformation transformation = create("[patch.apply(patches = ['line3.patch'])]");

    PatchConflictException e =
        assertThrows(PatchConflictException.class, () -> transformation.transform(newWork()));

    assertThat(e.getKind()).isEqualTo(PatchConflictException.Kind.STALE_PATCH);
    assertThat(e.getConflictedCommitIds()).isEmpty();
    assertThat(e).hasMessageThat().contains("line3.patch");
    assertThatPath(checkoutCommit(e.getTipCommitId()))
        .containsFile("file.txt", "upstream a\nb\npatched\n")
        .containsNoMoreFiles();
  }

  @Test
  public void transform_staleFirstPatchAndConflictingSecondPatch_throwsConflict() throws Exception {
    writeFile(destinationDir, "a\nb\npatched\nd\npatched again\n");
    writeFile(checkoutDir, "upstream a\nb\nc\nd\nupstream e\n");
    JjRebaseTransformation transformation =
        create("[patch.apply(patches = ['line3.patch']), patch.apply(patches = ['line5.patch'])]");

    PatchConflictException e =
        assertThrows(PatchConflictException.class, () -> transformation.transform(newWork()));

    assertThat(e.getKind()).isEqualTo(PatchConflictException.Kind.CONFLICT);
    assertThat(e.getConflictedCommitIds()).isNotEmpty();
  }

  @Test
  public void transform_upstreamChangesPatchedLine_throwsPatchConflictException() throws Exception {
    writeFile(destinationDir, "a\nb\npatched\n");
    writeFile(checkoutDir, "a\nb\nupstream c\n");
    JjRebaseTransformation transformation = create("[patch.apply(patches = ['line3.patch'])]");

    PatchConflictException e =
        assertThrows(PatchConflictException.class, () -> transformation.transform(newWork()));

    assertThat(e.getKind()).isEqualTo(PatchConflictException.Kind.CONFLICT);
    assertThat(e.getBaseCommitId()).isNotNull();
    assertThat(e.getRebasedCommitIds()).containsExactly(e.getTipCommitId());
    assertThat(e.getConflictedCommitIds()).containsExactly(e.getTipCommitId());
    assertThat(e).hasMessageThat().contains("ends at commit " + e.getTipCommitId().id() + ".");
    assertThat(e)
        .hasMessageThat()
        .contains(
            "jj --repository " + workdir.resolve("jj_repo") + " edit " + e.getTipCommitId().id());
  }

  @Test
  public void transform_conflictWithNoHandoffHint_formatsMessageWithoutTrailingSpace()
      throws Exception {
    writeFile(destinationDir, "a\nb\npatched\n");
    writeFile(checkoutDir, "a\nb\nupstream c\n");
    JjRebaseTransformation transformation = create("[patch.apply(patches = ['line3.patch'])]");
    CommitId base = new CommitId("base0001");
    CommitId tip = new CommitId("tip0001");
    JjRepository stubRepo =
        new JjRepository() {
          private int commits = 0;

          @Override
          public CommitId commitTree(Path sourceDir, String message) {
            return new CommitId("c" + (++commits));
          }

          @Override
          public CommitId commitTree(Path sourceDir, String message, @Nullable CommitId parent) {
            return new CommitId("c" + (++commits));
          }

          @Override
          public RebaseResult rebaseOnto(
              Path dir, String message, CommitId stackRoot, CommitId stackTip) {
            return new RebaseResult(
                /* hasConflicts= */ true, tip, base, ImmutableList.of(tip), ImmutableList.of(tip));
          }
        };
    TransformWork work =
        TransformWorks.of(
                checkoutDir, "message", console, new PathDestinationReader(destinationDir))
            .withJjRepository(LazyResourceLoader.memoized(c -> stubRepo))
            .withDestinationFiles(Glob.ALL_FILES);

    PatchConflictException e =
        assertThrows(PatchConflictException.class, () -> transformation.transform(work));

    assertThat(e.getKind()).isEqualTo(PatchConflictException.Kind.CONFLICT);
    assertThat(e.getTipCommitId()).isEqualTo(tip);
    assertThat(e.getBaseCommitId()).isEqualTo(base);
    assertThat(e)
        .hasMessageThat()
        .isEqualTo(
            "Rebasing the transformations onto the imported upstream produced conflicts. The"
                + " conflicted jj commit stack ends at commit tip0001.");
  }

  @Test
  public void transform_destinationLacksPatchOutput_throwsWithGuidance() throws Exception {
    // The destination doesn't contain the patch's output, as if the patch was added (or changed)
    // since the last migration, so reversing it on the destination fails.
    writeFile(destinationDir, "a\nb\nc\n");
    writeFile(checkoutDir, "upstream a\nb\nc\n");
    JjRebaseTransformation transformation = create("[patch.apply(patches = ['line3.patch'])]");

    ValidationException e =
        assertThrows(ValidationException.class, () -> transformation.transform(newWork()));

    assertThat(e).hasMessageThat().contains("Cannot reconstruct the baseline");
    assertThat(e).hasMessageThat().contains("move it out of jj.patch_on_baseline_and_rebase");
  }

  @Test
  public void transform_reappliedDoesNotMatchDestination_throwsBeforeCreatingJjCommits()
      throws Exception {
    // The patch has no context lines. Reversing it matches the patched line one line lower than
    // the hunk header says, while applying it forward again matches the first line, so the
    // re-applied files don't reproduce the destination.
    writeFile(destinationDir, "c\nX\n");
    writeFile(checkoutDir, "upstream c\nX\n");
    JjRebaseTransformation transformation = create("[patch.apply(patches = ['no_context.patch'])]");

    ValidationException e =
        assertThrows(ValidationException.class, () -> transformation.transform(newWork()));

    assertThat(e).hasMessageThat().contains("doesn't reproduce the destination files");
    assertThat(e).hasMessageThat().contains("Files that differ: file.txt.");
    assertThat(Files.exists(workdir.resolve("jj_repo"))).isFalse();
  }

  @Test
  public void checkReproducesDestination_fileOnlyOnOneSide_reportsIt() throws Exception {
    Path reapplied = tempFolder.newFolder("reapplied").toPath();
    Files.writeString(reapplied.resolve("moved.txt"), "a\n", UTF_8);
    Files.writeString(destinationDir.resolve("file.txt"), "a\n", UTF_8);

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> JjRebaseTransformation.checkReproducesDestination(reapplied, destinationDir));

    assertThat(e).hasMessageThat().contains("Files that differ: file.txt, moved.txt.");
  }

  @Test
  public void checkReproducesDestination_symlinkVersusFile_reportsIt() throws Exception {
    Path reapplied = tempFolder.newFolder("reapplied").toPath();
    Files.writeString(reapplied.resolve("target.txt"), "a\n", UTF_8);
    Files.createSymbolicLink(reapplied.resolve("link.txt"), Path.of("target.txt"));
    Files.writeString(destinationDir.resolve("target.txt"), "a\n", UTF_8);
    Files.writeString(destinationDir.resolve("link.txt"), "a\n", UTF_8);

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> JjRebaseTransformation.checkReproducesDestination(reapplied, destinationDir));

    assertThat(e).hasMessageThat().contains("Files that differ: link.txt.");
  }

  @Test
  public void checkReproducesDestination_manyFilesDiffer_reportsFirstTenAndCount()
      throws Exception {
    Path reapplied = tempFolder.newFolder("reapplied").toPath();
    for (int i = 0; i < 12; i++) {
      Files.writeString(destinationDir.resolve("f" + i + ".txt"), "content\n", UTF_8);
    }

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> JjRebaseTransformation.checkReproducesDestination(reapplied, destinationDir));

    assertThat(e).hasMessageThat().contains(" and 2 more.");
  }

  @Test
  public void checkReproducesDestination_sameFiles_passes() throws Exception {
    Path reapplied = tempFolder.newFolder("reapplied").toPath();
    Files.writeString(reapplied.resolve("file.txt"), "a\n", UTF_8);
    Files.writeString(destinationDir.resolve("file.txt"), "a\n", UTF_8);

    JjRebaseTransformation.checkReproducesDestination(reapplied, destinationDir);
  }

  @Test
  public void transform_noDestinationFiles_appliesPatchToUpstream() throws Exception {
    writeFile(checkoutDir, "a\nb\nc\n");
    JjRebaseTransformation transformation = create("[patch.apply(patches = ['line3.patch'])]");

    var _ = transformation.transform(newWork());

    assertThatPath(checkoutDir).containsFile("file.txt", "a\nb\npatched\n").containsNoMoreFiles();
  }

  @Test
  public void transform_noDestinationFilesPatchFails_throwsPlainValidationException()
      throws Exception {
    writeFile(checkoutDir, "upstream a\nb\nc\n");
    JjRebaseTransformation transformation = create("[patch.apply(patches = ['line3.patch'])]");

    ValidationException e =
        assertThrows(ValidationException.class, () -> transformation.transform(newWork()));

    assertThat(e).isNotInstanceOf(PatchConflictException.class);
    assertThat(e).hasMessageThat().contains("line3.patch");
  }

  @Test
  public void transform_noDestinationFilesAfterPreviousMigration_throwsValidationException()
      throws Exception {
    writeFile(checkoutDir, "upstream a\nb\nc\n");
    JjRebaseTransformation transformation = create("[patch.apply(patches = ['line3.patch'])]");
    TransformWork work = newWork().withLastRev(new DummyRevision("0"));

    ValidationException e =
        assertThrows(ValidationException.class, () -> transformation.transform(work));

    assertThat(e).hasMessageThat().contains("found no destination files");
  }

  @Test
  public void transform_destinationWithOutsideSymlink_throwsValidationException() throws Exception {
    Path outsideFile = tempFolder.newFile("outside.txt").toPath();
    Files.writeString(outsideFile, "secret\n", UTF_8);
    writeFile(destinationDir, "a\nb\npatched\n");
    Files.createSymbolicLink(destinationDir.resolve("outside_link"), outsideFile);
    writeFile(checkoutDir, "upstream a\nb\nc\n");
    JjRebaseTransformation transformation = create("[patch.apply(patches = ['line3.patch'])]");
    DestinationReader symlinkCopyingReader =
        new PathDestinationReader(destinationDir) {
          @Override
          public void copyDestinationFilesToDirectory(Glob glob, Path directory)
              throws RepoException {
            try {
              FileUtil.copyFilesRecursively(
                  destinationDir,
                  directory.toAbsolutePath(),
                  CopySymlinkStrategy.IGNORE_INVALID_SYMLINKS,
                  glob);
            } catch (IOException e) {
              throw new RepoException("Cannot copy destination files", e);
            }
          }
        };

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> transformation.transform(newWork(symlinkCopyingReader)));

    assertThat(e).hasMessageThat().contains("outside or broken symlink");
  }

  @Test
  public void transform_checkoutWithOutsideSymlink_throwsValidationException() throws Exception {
    Path outsideFile = tempFolder.newFile("outside.txt").toPath();
    Files.writeString(outsideFile, "secret\n", UTF_8);
    writeFile(destinationDir, "a\nb\npatched\n");
    writeFile(checkoutDir, "upstream a\nb\nc\n");
    Files.createSymbolicLink(checkoutDir.resolve("outside_link"), outsideFile);
    JjRebaseTransformation transformation = create("[patch.apply(patches = ['line3.patch'])]");

    ValidationException e =
        assertThrows(ValidationException.class, () -> transformation.transform(newWork()));

    assertThat(e).hasMessageThat().contains("outside or broken symlink");
  }

  @Test
  public void transform_nonPrimaryPass_appliesTransformationsDirectlyWithoutLoadingJjRepo()
      throws Exception {
    // Destination content intentionally differs from the patch, and both destination reading and
    // jj repo loading throw if touched, proving the secondary pass skips baseline reconstruction
    // and rebase entirely.
    writeFile(destinationDir, "unrelated destination content\n");
    writeFile(checkoutDir, "upstream a\nb\nc\n");
    JjRebaseTransformation transformation = create("[patch.apply(patches = ['line3.patch'])]");
    TransformWork work =
        TransformWorks.of(checkoutDir, "message", console, DestinationReader.NOT_IMPLEMENTED)
            .withJjRepository(
                _ -> {
                  throw new AssertionError("jj repository must not be loaded in non-primary pass");
                })
            .withDestinationFiles(Glob.ALL_FILES)
            .withLastRev(new DummyRevision("0"))
            .withPrimaryPass(false);

    var _ = transformation.transform(work);

    assertThatPath(checkoutDir)
        .containsFile("file.txt", "upstream a\nb\npatched\n")
        .containsNoMoreFiles();
    console.assertThat().onceInLog(MessageType.INFO, ".*non-primary pass.*");
  }

  @Test
  public void workflow_appliesPatchOntoNewUpstreamCleanly() throws Exception {
    Path upstream = tempFolder.newFolder("upstream").toPath();
    writeFile(upstream, "header\na\nb\nc\n");
    Workflow<?, ?> workflow =
        loadTwoChangeWorkflow(
            "a\nb\npatched\n",
            upstream,
            "jj.patch_on_baseline_and_rebase(transformations = [patch.apply(patches ="
                + " ['line3.patch'])], baseline_reconstruction_method = 'REVERSE_APPLY')");

    workflow.run(tempFolder.newFolder("workflow_workdir").toPath(), ImmutableList.of("1"));

    assertThat(destination.processed).hasSize(2);
    assertThat(destination.processed.get(1).getContent("file.txt"))
        .isEqualTo("header\na\nb\npatched\n");
  }

  @Test
  public void workflow_notifyingReplaceBeforeRebase_doesNotUseStaleTreeState() throws Exception {
    // The first core.replace notifies the TreeState, so the enclosing Sequence keeps its cached
    // file list, which includes new.txt. new.txt is not in the destination baseline.
    Path upstream = tempFolder.newFolder("upstream").toPath();
    writeFile(upstream, "upstream a\nb\nc\n");
    Files.writeString(upstream.resolve("new.txt"), "new file\n", UTF_8);
    Workflow<?, ?> workflow =
        loadTwoChangeWorkflow(
            "a\nb\npatched\n",
            upstream,
            """
            core.replace(before = 'new file', after = 'fresh file'),
            jj.patch_on_baseline_and_rebase(
                transformations = [patch.apply(patches = ['line3.patch'])],
                baseline_reconstruction_method = 'REVERSE_APPLY',
            )\
            """);
    Path workflowWorkdir = tempFolder.newFolder("workflow_workdir").toPath();

    PatchConflictException e =
        assertThrows(
            PatchConflictException.class,
            () -> workflow.run(workflowWorkdir, ImmutableList.of("1")));

    assertThat(e.getKind()).isEqualTo(PatchConflictException.Kind.STALE_PATCH);
    assertThatPath(checkoutCommit(workflowWorkdir, e.getTipCommitId()))
        .containsFile("file.txt", "upstream a\nb\npatched\n")
        .containsFile("new.txt", "fresh file\n")
        .containsNoMoreFiles();
  }

  @Test
  public void workflow_changeRequestWithReversibleCheck_failsToLoad() throws Exception {
    options.testingOptions.origin = new DummyOrigin();
    options.testingOptions.destination = destination;
    String config =
        """
        core.workflow(
            name = 'default',
            origin = testing.origin(),
            destination = testing.destination(),
            authoring = authoring.overwrite('Foo <foo@example.com>'),
            mode = 'CHANGE_REQUEST',
            transformations = [
                jj.patch_on_baseline_and_rebase(
                    transformations = [patch.apply(patches = ['line3.patch'])],
                    baseline_reconstruction_method = 'REVERSE_APPLY',
                ),
            ],
        )
        """;

    assertThrows(ValidationException.class, () -> loadWorkflow(config));

    console.assertThat().onceInLog(MessageType.ERROR, "(.|\n)*Set reversible_check = False(.|\n)*");
  }

  @Test
  public void create_coreReverse_failsWithGuidance() {
    skylark.evalFails(
        "core.reverse([jj.patch_on_baseline_and_rebase(transformations ="
            + " [patch.apply(patches = ['line3.patch'])],"
            + " baseline_reconstruction_method = 'REVERSE_APPLY')])",
        "pass its inner transformations to core.reverse\\(\\) instead");
  }

  @Test
  public void create_nonPatchTransformation_fails() {
    skylark.evalFails(
        "jj.patch_on_baseline_and_rebase(transformations = [core.replace(before = 'c', after ="
            + " 'patched')], baseline_reconstruction_method = 'REVERSE_APPLY')",
        "only supports patch.apply transformations, but got 'Replace c'");
  }

  @Test
  public void create_quiltApply_fails() {
    skylark.evalFails(
        "jj.patch_on_baseline_and_rebase(transformations = [patch.quilt_apply(series ="
            + " 'patches/series')], baseline_reconstruction_method = 'REVERSE_APPLY')",
        "only supports patch.apply transformations");
  }

  @Test
  public void create_missingBaselineReconstructionMethod_fails() {
    skylark.evalFails(
        "jj.patch_on_baseline_and_rebase(transformations = [patch.apply(patches ="
            + " ['line3.patch'])])",
        "missing 1 required positional argument: baseline_reconstruction_method");
  }

  @Test
  public void create_unknownBaselineReconstructionMethod_fails() {
    skylark.evalFails(
        "jj.patch_on_baseline_and_rebase(transformations = [patch.apply(patches ="
            + " ['line3.patch'])], baseline_reconstruction_method = 'ORIGIN_BASELINE')",
        "Invalid value 'ORIGIN_BASELINE' for field 'baseline_reconstruction_method'. Valid"
            + " values are: REVERSE_APPLY");
  }

  @Test
  public void create_emptyTransformations_fails() {
    skylark.evalFails(
        "jj.patch_on_baseline_and_rebase(transformations = [],"
            + " baseline_reconstruction_method = 'REVERSE_APPLY')",
        "'transformations' cannot be empty");
  }

  @Test
  public void validate_defaultContext_succeeds() throws Exception {
    JjRebaseTransformation t = create("[patch.apply(patches = ['line3.patch'])]");
    t.validate(WorkflowValidationContext.builder().build());
  }

  @Test
  public void validate_smartPrune_fails() throws Exception {
    JjRebaseTransformation t = create("[patch.apply(patches = ['line3.patch'])]");
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> t.validate(WorkflowValidationContext.builder().setSmartPrune(true).build()));
    assertThat(e)
        .hasMessageThat()
        .contains("jj.patch_on_baseline_and_rebase cannot be used with smart_prune");
  }

  @Test
  public void validate_mergeImport_fails() throws Exception {
    JjRebaseTransformation t = create("[patch.apply(patches = ['line3.patch'])]");
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> t.validate(WorkflowValidationContext.builder().setMergeImport(true).build()));
    assertThat(e)
        .hasMessageThat()
        .contains("jj.patch_on_baseline_and_rebase cannot be used with merge_import");
  }

  private JjRebaseTransformation create(String transformations) throws Exception {
    return skylark.eval(
        "t",
        "t = jj.patch_on_baseline_and_rebase(transformations = "
            + transformations
            + ", baseline_reconstruction_method = 'REVERSE_APPLY')");
  }

  /**
   * Returns a SQUASH workflow whose destination was migrated from origin revision 0 with {@code
   * destinationContent} in file.txt, and whose origin revision 1 has the files in {@code upstream}.
   */
  private Workflow<?, ?> loadTwoChangeWorkflow(
      String destinationContent, Path upstream, String transformations) throws Exception {
    DummyOrigin origin = new DummyOrigin().setAuthor(new Author("Foo", "foo@example.com"));
    options.testingOptions.origin = origin;
    options.testingOptions.destination = destination;
    options.setForce(true);
    writeFile(destinationDir, destinationContent);
    destination
        .newWriter(
            new WriterContext(
                "default", null, false, new DummyRevision("0"), Glob.ALL_FILES.roots()))
        .write(
            TransformResults.of(destinationDir, new DummyRevision("0")), Glob.ALL_FILES, console);
    Path oldUpstream = tempFolder.newFolder("old_upstream").toPath();
    writeFile(oldUpstream, "a\nb\nc\n");
    origin.addChange(0, oldUpstream, "Old upstream", /* matchesGlob= */ true);
    origin.addChange(1, upstream, "New upstream", /* matchesGlob= */ true);
    return loadWorkflow(
        String.format(
            """
            core.workflow(
                name = 'default',
                origin = testing.origin(),
                destination = testing.destination(),
                destination_files = glob(['**']),
                authoring = authoring.overwrite('Foo <foo@example.com>'),
                mode = 'SQUASH',
                transformations = [
                    %s,
                ],
            )
            """,
            transformations));
  }

  private Workflow<?, ?> loadWorkflow(String config) throws Exception {
    return (Workflow<?, ?>) skylark.loadConfig(config).getMigration("default");
  }

  private TransformWork newWork() {
    return newWork(new PathDestinationReader(destinationDir));
  }

  private TransformWork newWork(DestinationReader destinationReader) {
    return TransformWorks.of(checkoutDir, "message", console, destinationReader)
        .withJjRepository(
            LazyResourceLoader.memoized(
                c ->
                    options
                        .jj
                        .createRepo(workdir, c, Glob.ALL_FILES, "testing.destination")
                        .repo()))
        .withDestinationFiles(Glob.ALL_FILES);
  }

  private Path checkoutCommit(CommitId commitId) throws Exception {
    return checkoutCommit(workdir, commitId);
  }

  private Path checkoutCommit(Path jjWorkdir, CommitId commitId) throws Exception {
    Path outDir = tempFolder.newFolder().toPath();
    CliJjRepository repo =
        new CliJjRepository(
            jjWorkdir.resolve("jj_repo"),
            options.jj.jjBin,
            options.general.getEnvironment(),
            options.general.isVerbose(),
            options.general.repoTimeout);
    repo.checkout(commitId, outDir);
    return outDir;
  }

  private static void writeFile(Path dir, String content) throws IOException {
    Files.writeString(dir.resolve("file.txt"), content, UTF_8);
  }
}
