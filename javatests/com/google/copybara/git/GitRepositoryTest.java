/*
 * Copyright (C) 2016 Google LLC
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

package com.google.copybara.git;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static com.google.copybara.git.GitRepository.StatusCode.DELETED;
import static com.google.copybara.git.GitRepository.StatusCode.MODIFIED;
import static com.google.copybara.git.GitRepository.StatusCode.RENAMED;
import static com.google.copybara.git.GitRepository.StatusCode.UNMODIFIED;
import static com.google.copybara.git.GitRepository.StatusCode.UNTRACKED;
import static com.google.copybara.testing.git.GitTestUtil.getGitEnv;
import static com.google.copybara.testing.git.GitTestUtil.writeFile;
import static com.google.copybara.util.CommandRunner.DEFAULT_TIMEOUT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.copybara.authoring.Author;
import com.google.copybara.exception.CannotResolveRevisionException;
import com.google.copybara.exception.EmptyChangeException;
import com.google.copybara.exception.RepoException;
import com.google.copybara.exception.ValidationException;
import com.google.copybara.git.GitRepository.GitLogEntry;
import com.google.copybara.git.GitRepository.GitObjectType;
import com.google.copybara.git.GitRepository.PushCmd;
import com.google.copybara.git.GitRepository.StatusFile;
import com.google.copybara.git.GitRepository.TreeElement;
import com.google.copybara.git.GitRevision.GitHashAlgorithm;
import com.google.copybara.testing.OptionsBuilder;
import com.google.copybara.testing.git.GitTestUtil;
import com.google.copybara.util.CommandOutput;
import com.google.copybara.util.CommandOutputWithStatus;
import com.google.copybara.util.Glob;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(TestParameterInjector.class)
public class GitRepositoryTest {

  @TestParameter private GitHashAlgorithm repoFormat;

  private static final Author COMMITER = new Author("Commit Bara", "commitbara@example.com");
  private static final int SOME_LARGE_INPUT_SIZE = 256_000;
  private static final String TEST_TAG_NAME = "test_v1";

  private GitRepository repository;
  private Path workdir;
  private Path gitDir;
  private String defaultBranch;

  @Before
  public void setup() throws Exception {
    workdir = Files.createTempDirectory("workdir");
    gitDir = Files.createTempDirectory("gitdir");

    repository = GitRepository
        .newBareRepo(gitDir, getGitEnv(), /*verbose=*/true, DEFAULT_TIMEOUT, /*noVerify=*/ false)
        .withWorkTree(workdir);
    repository.init(repoFormat);
    defaultBranch = repository.simpleCommand("symbolic-ref", "--short", "HEAD")
        .getStdout().trim();
  }

  @Test
  public void testShowRef() throws RepoException, IOException {
    GitRepository repo = repository.withWorkTree(workdir);
    repo.init(repoFormat);
    ImmutableMap<String, GitRevision> before = repo.showRef();

    assertThat(before).isEmpty();

    Files.write(workdir.resolve("foo.txt"), new byte[]{});
    repository.add().files("foo.txt").run();
    repo.simpleCommand("commit", "foo.txt", "-m", "message");
    repo.branch("bar").run();
    ImmutableMap<String, GitRevision> after = repo.showRef();

    assertThat(after.keySet()).containsExactly("refs/heads/" + defaultBranch, "refs/heads/bar");

    // All the refs point to the same commit.
    assertThat(ImmutableSet.of(after.values())).hasSize(1);
  }

  @Test
  public void testShowDiff() throws Exception {
    GitRepository repo = repository.withWorkTree(workdir);
    repo.init(repoFormat);

    Files.write(workdir.resolve("foo.txt"), new byte[]{});
    repository.add().files("foo.txt").run();
    repo.simpleCommand("commit", "foo.txt", "-m", "message_a");
    ImmutableMap<String, GitRevision> revisionsFoo = repo.showRef();

    Files.write(workdir.resolve("bar.txt"), "change content".getBytes(UTF_8));
    repository.add().files("bar.txt").run();
    repo.simpleCommand("commit", "bar.txt", "-m", "message_s");
    ImmutableMap<String, GitRevision> revisionsBar = repo.showRef();

    String diff = repo.showDiff(revisionsFoo.values().asList().get(0).getHash(),
        revisionsBar.values().asList().get(0).getHash());
    assertThat("index 0000000..805c36b\n--- /dev/null\n").matches("(.*\n){2}");
    assertThat(diff).matches("(diff --git a/bar.txt b/bar.txt\nnew file mode 100644\n)"
        + "(.*\n){4}(\\+change content\n)(.*\n)");
  }

  @Test
  public void testCherrypick() throws Exception {
    GitRepository repo = repository.withWorkTree(workdir);
    repo.init(repoFormat);

    GitRevision one = simpleChange(repo, "foo.txt", "1", "message_a");
    GitRevision two = simpleChange(repo, "foo.txt", "2", "message_b");
    GitRevision three = simpleChange(repo, "foo.txt", "3", "message_c");
    GitRevision four = simpleChange(repo, "foo.txt", "4", "message_d");

    String primaryBranch = repo.getPrimaryBranch();

    repo.branch("test").withStartPoint(one.getHash()).run();
    repo.simpleCommand("checkout", "test");

    repo.cherryPick(ImmutableList.of("HEAD.." + primaryBranch)).addCommitOriginInfo(true).run();

    ImmutableList<GitLogEntry> head = repo.log("HEAD").run();

    assertThat(head.get(0).body()).containsMatch("message_d(.|\n)*"
        + "cherry picked from commit " + four.getHash());
    assertThat(head.get(1).body()).containsMatch("message_c(.|\n)*"
        + "cherry picked from commit " + three.getHash());
    assertThat(head.get(2).body()).containsMatch("message_b(.|\n)*"
        + "cherry picked from commit " + two.getHash());
    assertThat(head.get(3).body()).containsMatch("message_a");
    assertThat(head.get(3).body()).doesNotContain("cherry picked from commit");
  }

  @Test
  public void testBranch() throws Exception {
    GitRepository repo = repository.withWorkTree(workdir);
    repo.init(repoFormat);

    GitRevision headRef = simpleChange(repo, "foo.txt", "", "message_a");

    Files.write(workdir.resolve("bar.txt"), "change content".getBytes(UTF_8));
    repository.add().files("bar.txt").run();
    repo.simpleCommand("commit", "bar.txt", "-m", "message_s");

    repo.branch("test").withStartPoint(headRef.getHash()).run();

    assertThat(repo.showRef()).containsEntry("refs/heads/test", headRef);
  }

  private GitRevision simpleChange(GitRepository repo, String file, String content, String msg)
      throws IOException, RepoException, CannotResolveRevisionException {
    Files.write(workdir.resolve(file), content.getBytes(UTF_8));
    repository.add().files(file).run();
    repo.simpleCommand("commit", file, "-m", msg);
    GitRevision headRef = repo.getHeadRef();
    return headRef;
  }

  @Test
  public void testBadCommitInLog() throws RepoException, IOException {
    Files.write(workdir.resolve("foo.txt"), new byte[]{});
    repository.add().files("foo.txt").run();
    repository.simpleCommand("commit", "foo.txt", "-m", "message");
    GitLogEntry entry = Iterables.getOnlyElement(repository.log("HEAD").withLimit(1).run());

    String badCommit =
        """
        tree %s
        parent %s
        author Some User <example@example.com> 1528942829 --400
        committer Some User <example@example.com> 1528942829 --400

        Allow to check and resolve symlinks\
        """
            .formatted(entry.tree(), entry.commit().getHash());
    Files.write(workdir.resolve("commit"), badCommit.getBytes(UTF_8));
    String commitSha1 =
        repository
            .simpleCommand(
                "hash-object",
                "--literally",
                "-w",
                "-t",
                "commit",
                "--",
                workdir.resolve("commit").toAbsolutePath().toString())
            .getStdout()
            .trim();
    entry = Iterables.getOnlyElement(repository.log(commitSha1).withLimit(1).run());

    ZonedDateTime epoch = ZonedDateTime.ofInstant(Instant.EPOCH, ZoneOffset.UTC);

    assertThat(entry.authorDate()).isEquivalentAccordingToCompareTo(epoch);
    assertThat(entry.commitDate()).isEquivalentAccordingToCompareTo(epoch);
  }

  @Test
  public void testUnicodeFilename() throws RepoException, IOException {
    writeFile(workdir, "unrelated", "unrelated");
    repository.add().files("unrelated").run();
    repository.simpleCommand("commit", "-a", "-m", "unrelated change");

    writeFile(workdir, "test/hello_\360\237\214\220.isolate", "hi");
    writeFile(workdir, "test/foo", "bye");
    repository.add().files("test/hello_\360\237\214\220.isolate").run();
    repository.add().files("test/foo").run();
    //
    repository.simpleCommand("commit", "-a", "-m", "message");
    GitLogEntry entry = repository.log("HEAD")
        .includeFiles(true)
        .withLimit(2)
        .run().get(0);
    assertThat(entry.files())
        .containsExactly("test/hello_\360\237\214\220.isolate", "test/foo");
  }

  @Test
  public void testStatus() throws RepoException, IOException {
    GitRepository dest = GitRepository.newBareRepo(Files.createTempDirectory("destDir"),
        getGitEnv(), /*verbose=*/true, DEFAULT_TIMEOUT, /*noVerify=*/ false);
    dest.init(repoFormat);

    Files.write(workdir.resolve("renamed"), "renamed".getBytes(UTF_8));
    Files.write(workdir.resolve("deleted"), "deleted".getBytes(UTF_8));
    Files.write(workdir.resolve("deleted2"), "deleted2".getBytes(UTF_8));
    Files.write(workdir.resolve("modified1"), "modified".getBytes(UTF_8));
    Files.write(workdir.resolve("modified2"), "modified".getBytes(UTF_8));
    Files.write(workdir.resolve("modified3"), "modified".getBytes(UTF_8));
    Files.write(workdir.resolve("unmodified"), "unmodified".getBytes(UTF_8));

    repository.add().files(
        "renamed",
        "deleted", "deleted2",
        "modified1", "modified2", "modified3",
        "unmodified")
        .run();

    repository.simpleCommand("commit", "-a", "-m", "message");

    Files.delete(workdir.resolve("deleted"));
    repository.simpleCommand("rm", "deleted2");
    repository.simpleCommand("mv", "renamed", "renamed2");

    Files.write(workdir.resolve("modified1"), "modifiedxxx".getBytes(UTF_8));
    Files.write(workdir.resolve("modified2"), "modifiedxxx".getBytes(UTF_8));
    Files.write(workdir.resolve("modified3"), "modifiedxxx".getBytes(UTF_8));

    repository.add().files("modified1", "modified2").run();

    Files.write(workdir.resolve("modified2"), "modifiedyyy".getBytes(UTF_8));

    assertThat(repository.status()).containsExactly(
        new StatusFile("renamed", "renamed2", RENAMED, UNMODIFIED),
        new StatusFile("deleted", /*newFileName=*/null, UNMODIFIED, DELETED),
        new StatusFile("deleted2", /*newFileName=*/null, DELETED, UNMODIFIED),
        new StatusFile("modified1", /*newFileName=*/null, MODIFIED, UNMODIFIED),
        new StatusFile("modified2", /*newFileName=*/null, MODIFIED, MODIFIED),
        new StatusFile("modified3", /*newFileName=*/null, UNMODIFIED, MODIFIED)
    );

  }

  @Test
  public void testForceClean() throws RepoException, IOException {
    GitRepository dest = GitRepository.newBareRepo(Files.createTempDirectory("destDir"),
        getGitEnv(), /*verbose=*/true, DEFAULT_TIMEOUT, /*noVerify=*/ false);
    dest.init(repoFormat);

    Files.write(Files.createDirectories(workdir.resolve("some/folder")).resolve("file.txt"),
        "".getBytes(UTF_8));

    repository.add().all().run();

    repository.simpleCommand("commit", "-a", "-m", "message");

    Files.write(Files.createDirectories(workdir.resolve("other/folder")).resolve("file.txt"),
        "".getBytes(UTF_8));

    assertThat(repository.status()).containsExactly(
        new StatusFile("other/", /*newFileName=*/null, UNTRACKED, UNTRACKED));

    repository.forceClean();

    assertThat(repository.status()).isEmpty();
  }

  /**
   * Regression that tests that we convert the commit message to use only '\n' as line separator.
   * Many parts of the system use '\n' as separator.
   *
   * While this is contentious, Copybara already has an opinionated way of constructing messages
   * (For example labels).
   */
  @Test
  public void testLogCrlf() throws Exception {
    Files.write(workdir.resolve("foo.txt"), new byte[]{});
    repository.add().files("foo.txt").run();

    Path message = Files.createTempFile("message", "");
    Files.write(message, "message\r\nbar\r\n".getBytes(UTF_8));
    System.err.println("message " + message);
    repository.simpleCommand("commit", "-m", "fooo");
    String tree = repository.simpleCommand("log", "--format=%T", "-1").getStdout().trim();
    // Create a new commit using 'commit-tree' since 'commit' rewrites the message removing
    // \r in unix environment. No matter if you disable core.autocrlf, core.eol, etc.
    String change = repository.simpleCommand("commit-tree", tree, "-F", message.toString())
        .getStdout().trim();

    assertThat(Iterables.getLast(repository.log(change).run()).body())
        .isEqualTo("message\nbar\n");
  }

  @Test
  public void testLog() throws Exception {
    checkLog(/*body=*/true, /*includeFiles=*/true);
    checkLog(/*body=*/true, /*includeFiles=*/false);
    checkLog(/*body=*/false, /*includeFiles=*/true);
    checkLog(/*body=*/false, /*includeFiles=*/false);
  }

  @Test
  public void testMerge() throws Exception {
    Files.write(workdir.resolve("foo.txt"), "".getBytes(UTF_8));
    repository.add().all().run();
    repository.simpleCommand("commit", "-m", "first");
    repository.branch("foo").run();
    repository.forceCheckout("foo");
    Files.write(workdir.resolve("bar.txt"), "".getBytes(UTF_8));
    repository.add().all().run();
    repository.simpleCommand("commit", "-m", "branch change");
    repository.forceCheckout(defaultBranch);
    Files.write(workdir.resolve("foo.txt"), "modified".getBytes(UTF_8));
    repository.add().all().run();
    repository.simpleCommand("commit", "-m", "second");
    repository
        .merge("foo", ImmutableList.of())
        .withFFMode("--ff")
        .withMessage("")
        .run(ImmutableMap.of("google.foo", "true", "google.bar", "false"));

    ImmutableList<GitLogEntry> log =
        repository
            .log(defaultBranch)
            .includeFiles(true)
            .firstParent(true)
            .includeMergeDiff(true)
            .run();
    assertThat(log.get(0).body()).contains("Merge");
    assertThat(log.get(0).files()).containsExactly("bar.txt");

    log = repository.log(defaultBranch).includeFiles(true).includeMergeDiff(true).run();

    assertThat(log.get(0).body()).contains("Merge");
    assertThat(log.get(0).files()).containsExactly("bar.txt");
  }

  @Test
  public void tesTopo() throws Exception {
    Files.write(workdir.resolve("foo.txt"), "".getBytes(UTF_8));
    repository.add().all().run();
    repository.simpleCommand("commit", "-m", "first");
    repository.branch("foo").run();
    repository.forceCheckout("foo");
    Files.write(workdir.resolve("bar.txt"), "".getBytes(UTF_8));
    repository.add().all().run();
    repository.simpleCommand("commit", "-m", "branch change");
    repository.forceCheckout(defaultBranch);
    Files.write(workdir.resolve("foo.txt"), "modified".getBytes(UTF_8));
    repository.add().all().run();
    repository.simpleCommand("commit", "-m", "second");
    repository
        .merge("foo", ImmutableList.of())
        .withFFMode("--ff")
        .withMessage("")
        .run(ImmutableMap.of("google.foo", "true", "google.bar", "false"));
    ImmutableList<GitLogEntry> log =
        repository
            .log(defaultBranch)
            .includeFiles(true)
            .firstParent(false)
            .topoOrder(true)
            .run();
    assertThat(log.get(2).body()).contains("second");
    assertThat(log.get(3).body()).contains("first");
  }

  @Test
  public void testRebase() throws Exception {
    simpleChange(repository, "foo.txt", "", "first");
    repository.branch("foo").run();
    repository.forceCheckout("foo");
    simpleChange(repository, "bar.txt", "", "branch change");
    simpleChange(repository, "bar.txt", "modified", "other branch change");
    repository.forceCheckout(defaultBranch);
    GitRevision newParent = simpleChange(repository, "foo.txt", "modified", "second");
    repository.rebaseCmd(defaultBranch).branch("foo").run();

    ImmutableList<GitLogEntry> log =
        repository
            .log("foo")
            .includeFiles(true)
            .includeMergeDiff(true)
            .run();
    assertThat(log.get(0).body()).contains("other branch change");
    assertThat(log.get(0).files()).containsExactly("bar.txt");
    assertThat(log.get(1).body()).contains("branch change");
    assertThat(log.get(1).files()).containsExactly("bar.txt");
    assertThat(log.get(2).commit()).isEqualTo(newParent);
  }

  @Test
  public void testRebaseConflict() throws Exception {
    simpleChange(repository, "foo.txt", "", "first");
    repository.branch("foo").run();
    repository.forceCheckout("foo");
    simpleChange(repository, "foo.txt", "branch modified", "branch change");
    repository.forceCheckout(defaultBranch);
    simpleChange(repository, "foo.txt", "modified", "second");
    assertThat(assertThrows(RebaseConflictException.class, () ->
        repository.rebaseCmd(defaultBranch).branch("foo")
            .errorAdvice("Uninstall git and use folders as versioning system").run()))
        .hasMessageThat().containsMatch("Merge conflict in foo.txt(\n|.)*"
            + "Uninstall git and use folders as versioning system");
  }

  private void checkLog(boolean body, boolean includeFiles) throws IOException, RepoException,
      ValidationException {
    workdir = Files.createTempDirectory("workdir");
    this.repository =
        GitRepository.newBareRepo(
                Files.createTempDirectory("gitdir"),
                getGitEnv(),
                /* verbose= */ true,
                DEFAULT_TIMEOUT,
                /* noVerify= */ false)
            .withWorkTree(workdir)
            .init(repoFormat);

    Files.write(workdir.resolve("foo.txt"), "foo fooo fooo".getBytes(UTF_8));
    repository.add().files("foo.txt").run();
    ZonedDateTime date = ZonedDateTime.now(ZoneId.of("-07:00"))
        .truncatedTo(ChronoUnit.SECONDS);
    ZonedDateTime date2 = date.plus(1, ChronoUnit.SECONDS)
        .withZoneSameInstant(ZoneId.of("-05:00"));

    repository.commit("Foo <foo@bara.com>", date, "message");

    // Test rename to check that we use --name-only with --no-renames
    Files.move(workdir.resolve("foo.txt"), workdir.resolve("bar.txt"));
    Files.write(workdir.resolve("baz.txt"), "baz baz baz".getBytes(UTF_8));
    repository.add().all().run();
    repository.commit("Bar <bar@bara.com>", date2, "message\n\nand\nparagraph");
    ImmutableList<GitLogEntry> entries = repository.log(defaultBranch)
        .includeBody(body)
        .includeFiles(includeFiles)
        .run();

    assertThat(entries.size()).isEqualTo(2);

    assertThat(entries.get(0).body()).isEqualTo(body ? "message\n\nand\nparagraph\n" : null);
    assertThat(entries.get(1).body()).isEqualTo(body ? "message\n" : null);

    assertThat(entries.get(0).author()).isEqualTo(new Author("Bar", "bar@bara.com"));
    assertThat(entries.get(0).committer()).isEqualTo(COMMITER);

    assertThat(entries.get(0).authorDate()).isEqualTo(date2);
    assertThat(entries.get(1).author()).isEqualTo(new Author("FOO", "foo@bara.com"));
    assertThat(entries.get(1).committer()).isEqualTo(COMMITER);
    assertThat(entries.get(1).authorDate()).isEqualTo(date);
    assertThat(entries.get(0).parents()).containsExactly(entries.get(1).commit());
    assertThat(entries.get(1).parents()).isEmpty();

    assertThat(
        repository.simpleCommand("cat-file", "-t", entries.get(0).tree()).getStdout().trim())
        .isEqualTo("tree");

    if (includeFiles) {
      assertThat(entries.get(0).files()).containsExactly("foo.txt", "bar.txt", "baz.txt");
      assertThat(entries.get(1).files()).containsExactly("foo.txt");
    } else {
      assertThat(entries.get(0).files()).isNull();
      assertThat(entries.get(1).files()).isNull();
    }
  }

  @Test
  public void testListSubmodules_multipleLevels() throws Exception {
    String gitmodules =
        """
        [submodule "sub"]
          path = sub
          url = ../../other/repo
        """;
    Files.write(workdir.resolve(".gitmodules"), gitmodules.getBytes(UTF_8));

    repository.add().files(".gitmodules").run();
    repository.simpleCommand("commit", "-m", "add .gitmodules");
    GitRevision head = repository.getHeadRef();

    Iterable<GitRepository.Submodule> submodules =
        repository.listSubmodules("https://github.com/org/repo/main", head);
    GitRepository.Submodule sub = Iterables.getOnlyElement(submodules);

    assertThat(sub.url()).isEqualTo("https://github.com/org/other/repo");
  }

  @Test
  public void testListSubmodules_oneLevel() throws Exception {
    String gitmodules =
        """
        [submodule "sub"]
          path = sub
          url = ../other/repo
        """;
    Files.write(workdir.resolve(".gitmodules"), gitmodules.getBytes(UTF_8));

    repository.add().files(".gitmodules").run();
    repository.simpleCommand("commit", "-m", "add .gitmodules");
    GitRevision head = repository.getHeadRef();

    Iterable<GitRepository.Submodule> submodules =
        repository.listSubmodules("https://github.com/org/repo/main", head);
    GitRepository.Submodule sub = Iterables.getOnlyElement(submodules);

    assertThat(sub.url()).isEqualTo("https://github.com/org/repo/other/repo");
  }

  @Test
  public void testListSubmodules_failAboveRootLevel() throws Exception {
    String gitmodules =
        """
        [submodule "sub"]
          path = sub
          url = ../../other/repo
        """;
    Files.write(workdir.resolve(".gitmodules"), gitmodules.getBytes(UTF_8));

    repository.add().files(".gitmodules").run();
    repository.simpleCommand("commit", "-m", "add .gitmodules");
    GitRevision head = repository.getHeadRef();

    // Should be an error as it tries to go above host.
    assertThrows(RepoException.class, () -> repository.listSubmodules("rpc://fitbit", head));
  }

  @Test
  public void testListSubmodules_scpLike() throws Exception {
    String gitmodules =
        """
        [submodule "sub"]
          path = sub
          url = ../../other/repo
        """;
    Files.write(workdir.resolve(".gitmodules"), gitmodules.getBytes(UTF_8));

    repository.add().files(".gitmodules").run();
    repository.simpleCommand("commit", "-m", "add .gitmodules");
    GitRevision head = repository.getHeadRef();

    Iterable<GitRepository.Submodule> submodules =
        repository.listSubmodules("git@github.com:org/repo", head);
    GitRepository.Submodule sub = Iterables.getOnlyElement(submodules);

    assertThat(sub.url()).isEqualTo("git@github.com:other/repo");
  }

  @Test
  public void testMultipleEntriesForMergeDiff() throws Exception {
    createGraphOfCommits();

    ImmutableList<GitLogEntry> result = repository.log(defaultBranch)
        .includeFiles(true)
        .includeMergeDiff(true)
        .firstParent(false)
        .run();

    // Three entries for the same commit. One per each branch merged
    assertThat(result.get(0).commit()).isEqualTo(result.get(1).commit());
    assertThat(result.get(1).commit()).isEqualTo(result.get(2).commit());
    assertThat(result.get(2).commit()).isNotEqualTo(result.get(3).commit());

    // But the first entry is the difference with the current branch
    assertThat(result.get(0).files()).containsExactly("feature1.txt", "feature2.txt");

    // Amend the merge
    Files.write(workdir.resolve("other"), "content".getBytes(UTF_8));
    repository.add().files("other").run();
    repository.commit("Foo <bar@bara.com>", /*amend=*/true,
        ZonedDateTime.now(ZoneId.of("-07:00")).truncatedTo(ChronoUnit.SECONDS), "Merge");

    result = repository.log(defaultBranch)
        .includeFiles(true)
        .includeMergeDiff(true)
        .firstParent(false)
        .withLimit(1)
        .run();

    // Still three entries
    assertThat(result).hasSize(3);
    // But the first entry is the difference with the current branch
    assertThat(result.get(0).files()).containsExactly("feature1.txt", "feature2.txt", "other");
  }

  @Test
  public void testPagination() throws Exception {
    createGraphOfCommits();
    ImmutableList<GitLogEntry> singlePage = repository.log(defaultBranch)
        .firstParent(false)
        .run();
    List<GitLogEntry> paged = new ArrayList<>();
    int skip = 0;
    for (int i = 0; i < 1000; i++) {
      ImmutableList<GitLogEntry> page = repository.log(defaultBranch)
          .firstParent(false)
          .withLimit(3)
          .withSkip(skip)
          .run();
      if (page.size() == 0) {
        break;
      }
      paged.addAll(page);
      skip = paged.size();
    }
    assertThat(paged.toString()).isEqualTo(singlePage.toString());

    singlePage = repository.log(defaultBranch)
        .includeFiles(true)
        .includeMergeDiff(true)
        .firstParent(false)
        .run();
    paged = new ArrayList<>();
    skip = 0;
    for (int i = 0; i < 1000; i++) {
      ImmutableList<GitLogEntry> page = repository.log(defaultBranch)
          .includeFiles(true)
          .includeMergeDiff(true)
          .firstParent(false)
          .withLimit(3)
          .withSkip(skip)
          .run();
      if (page.size() == 0) {
        break;
      }
      paged.addAll(page);
      // Merge commit shows multiple entries when using -m and --name-only but first parent is
      // disabled. Each entry represents the parent file changes.
      skip += page.stream().map(e -> e.commit().getHash()).collect(Collectors.toSet()).size();
    }
    assertThat(paged.toString()).isEqualTo(singlePage.toString());
  }

  @Test
  public void testPagination_batchFeature() throws Exception {
    createGraphOfCommits();
    ImmutableList<GitLogEntry> singlePage = repository.log(defaultBranch)
        .firstParent(false)
        .run();
    ImmutableList<GitLogEntry> paged = repository.log(defaultBranch)
        .firstParent(false)
        .withBatchSize(5)
        .run();
    assertThat(paged.toString()).isEqualTo(singlePage.toString());
  }

  @Test
  public void testPagination_batchFeatureWithLimit() throws Exception {
    for (int i = 0; i < 5; i++) {
      singleFileCommit("main_" + i, "foo.txt", "foo_" + i);
    }
    ImmutableList<GitLogEntry> singlePage =
        repository.log(defaultBranch).firstParent(false).withLimit(5).run();
    ImmutableList<GitLogEntry> paged =
        repository.log(defaultBranch).firstParent(false).withLimit(5).withBatchSize(2).run();

    assertThat(paged).hasSize(5);
    assertThat(paged.toString()).isEqualTo(singlePage.toString());
  }

  @Test
  public void testPagination_batchFeatureWithSkipAndLimit() throws Exception {
    for (int i = 0; i < 6; i++) {
      singleFileCommit("main_" + i, "foo.txt", "foo_" + i);
    }
    ImmutableList<GitLogEntry> singlePage =
        repository.log(defaultBranch).firstParent(false).withSkip(2).withLimit(4).run();
    ImmutableList<GitLogEntry> paged =
        repository
            .log(defaultBranch)
            .firstParent(false)
            .withSkip(2)
            .withLimit(4)
            .withBatchSize(2)
            .run();

    assertThat(paged).hasSize(4);
    assertThat(paged.toString()).isEqualTo(singlePage.toString());
  }

  @Test
  public void testPagination_batchFeatureMergeCommit() throws Exception {
    createGraphOfCommits();
    ImmutableList<GitLogEntry> singlePage = repository.log(defaultBranch)
        .includeFiles(true)
        .includeMergeDiff(true)
        .firstParent(false)
        .run();
    ImmutableList<GitLogEntry> paged = repository.log(defaultBranch)
        .includeFiles(true)
        .includeMergeDiff(true)
        .firstParent(false)
        .withBatchSize(3)
        .run();

    assertThat(paged.toString()).isEqualTo(singlePage.toString());
  }

  @Test
  public void testPagination_batchFeatureMergeCommitWithSkipAndLimit() throws Exception {
    singleFileCommit("base", "foo.txt", "base");
    repository.simpleCommand("checkout", "-b", "feature");
    singleFileCommit("feature_1", "feature.txt", "feature_1");
    repository.forceCheckout(defaultBranch);
    singleFileCommit("main_1", "foo.txt", "main_1");
    singleFileCommit("main_2", "foo.txt", "main_2");
    repository.simpleCommand("merge", "feature");
    singleFileCommit("main_3", "foo.txt", "main_3");

    ImmutableList<GitLogEntry> singlePage =
        repository
            .log(defaultBranch)
            .includeFiles(true)
            .includeMergeDiff(true)
            .firstParent(false)
            .withSkip(1)
            .withLimit(4)
            .run();
    ImmutableList<GitLogEntry> paged =
        repository
            .log(defaultBranch)
            .includeFiles(true)
            .includeMergeDiff(true)
            .firstParent(false)
            .withSkip(1)
            .withLimit(4)
            .withBatchSize(2)
            .run();

    assertThat(paged).hasSize(5);
    assertThat(paged.stream().map(e -> e.commit().getHash()).distinct().count()).isEqualTo(4);
    assertThat(paged.toString()).isEqualTo(singlePage.toString());
  }

  private void createGraphOfCommits() throws Exception {
    for (int i = 0; i < 10; i++) {
      singleFileCommit("main_" + i, "foo.txt", "foo_" + i);
    }
    repository.simpleCommand("checkout", "-b", "feature1");
    singleFileCommit("feature1_first", "feature1.txt", "feature1_first");
    String feature1Second = repository.parseRef("HEAD");
    singleFileCommit("feature1_second", "feature1.txt", "feature1_second");
    for (int i = 0; i < 10; i++) {
      singleFileCommit("feature1_" + i, "feature1.txt", "feature1_" + i);
    }
    String feature1Head = repository.parseRef("HEAD");
    repository.forceCheckout(feature1Second);
    repository.simpleCommand("checkout", "-b", "feature2");
    for (int i = 0; i < 10; i++) {
      singleFileCommit("feature2_" + i, "feature2.txt", "feature2_" + i);
    }
    repository.simpleCommand("merge", feature1Head);
    for (int i = 10; i < 20; i++) {
      singleFileCommit("feature2_" + i, "feature2.txt", "feature2_" + i);
    }
    repository.forceCheckout("feature1");
    singleFileCommit("feature1_last", "feature1.txt", "feature1_last");
    repository.forceCheckout(defaultBranch);
    singleFileCommit("main_last", "foo.txt", "main_last");
    repository.simpleCommand("merge", "feature1", "feature2");
  }

  private void singleFileCommit(String message, String file, String content) throws Exception {
    Path path = workdir.resolve(file);
    Files.createDirectories(path.getParent());
    Files.write(path, content.getBytes(UTF_8));
    repository.add().files(file).run();
    repository.commit("Foo <bar@bara.com>",
        ZonedDateTime.now(ZoneId.of("-07:00")).truncatedTo(ChronoUnit.SECONDS), message);
  }

  @Test
  public void testLogContainingEquals() throws Exception {
    Files.write(workdir.resolve("foo.txt"), "foo".getBytes(UTF_8));
    repository.add().files("foo.txt").run();
    ZonedDateTime date = ZonedDateTime.now(ZoneId.of("-07:00"))
        .truncatedTo(ChronoUnit.SECONDS);
    repository.commit("= Foo = <bar@bara.com>", date, "adding foo");

    ImmutableList<GitLogEntry> entries = repository.log(defaultBranch).run();
    assertThat(entries.get(0).author()).isEqualTo(new Author("= Foo =", "bar@bara.com"));
  }

  @Test
  public void testFetch() throws Exception {
    GitRepository dest = GitRepository.newBareRepo(Files.createTempDirectory("destDir"),
        getGitEnv(), /*verbose=*/true, DEFAULT_TIMEOUT, /*noVerify=*/ false);
    dest.init(repoFormat);

    Files.write(workdir.resolve("foo.txt"), new byte[]{});
    repository.add().files("foo.txt").run();
    repository.simpleCommand("commit", "foo.txt", "-m", "message");
    repository.branch("deleted").run();
    repository.branch("unchanged").run();

    String fetchUrl = "file://" + repository.getGitDir();

    FetchResult result =
        dest.fetch(
            fetchUrl,
            ImmutableList.of("refs/*:refs/*"),
            GitFetchOptions.builder().setPrune(true).setForce(true).build());

    assertThat(result.getDeleted()).isEmpty();
    assertThat(result.getUpdated()).isEmpty();
    assertThat(result.getInserted().keySet()).containsExactly(
        "refs/heads/" + defaultBranch,
        "refs/heads/deleted",
        "refs/heads/unchanged");

    Files.write(workdir.resolve("foo.txt"), new byte[]{42});
    repository.simpleCommand("commit", "foo.txt", "-m", "message2");
    repository.simpleCommand("branch", "-D", "deleted");

    result =
        dest.fetch(
            fetchUrl,
            ImmutableList.of("refs/*:refs/*"),
            GitFetchOptions.builder().setPrune(true).setForce(true).build());

    assertThat(result.getDeleted().keySet()).containsExactly("refs/heads/deleted");
    assertThat(result.getUpdated().keySet()).containsExactly("refs/heads/" + defaultBranch);
    assertThat(result.getInserted()).isEmpty();
  }

  @Test
  public void testFetchRunsHooks() throws Exception {
    GitRepositoryHook testHook =
        new GitRepositoryHook() {
          @Override
          public void beforeCheckout() throws ValidationException {
            throw new ValidationException("test test test hook failed");
          }

          @Override
          public GitRepositoryHook.GitRepositoryData getGitRepositoryData() {
            return null;
          }
        };
    GitRepository dest =
        GitRepository.newBareRepo(
            Files.createTempDirectory("destDir"),
            getGitEnv(),
            /* verbose= */ true,
            DEFAULT_TIMEOUT,
            /* noVerify= */ false,
            /* pushOptionsValidator= */ new GitRepository.PushOptionsValidator(Optional.empty()),
            testHook);
    dest.init(repoFormat);

    ValidationException e =
        assertThrows(ValidationException.class, () -> dest.forceCheckout(dest.getPrimaryBranch()));

    assertThat(e).hasMessageThat().contains("test test test hook failed");
  }

  @Test
  public void testFetchPrune() throws Exception {
    GitRepository local =
        GitRepository.newBareRepo(
            Files.createTempDirectory("localDir"),
            getGitEnv(),
            /*verbose=*/ true,
            DEFAULT_TIMEOUT,
            /*noVerify=*/ false);
    local.init(repoFormat);
    local.replaceLocalConfigField("fetch", "prune", "false");
    local.replaceLocalConfigField("fetch", "prune", "false");
    CommandOutput commandOutput = local.simpleCommand("config", "--get-all", "fetch.prune");
    assertThat(commandOutput.getStdout().trim()).hasLength(5);

    assertThat(commandOutput.getStdout().contains("false")).isTrue();
  }

  @Test
  public void testHttpFollowRedirectsOption() throws Exception {
    GitRepository local =
        GitRepository.newBareRepo(
            Files.createTempDirectory("localDir"),
            getGitEnv(),
            /* verbose= */ true,
            DEFAULT_TIMEOUT,
            /* noVerify= */ false);
    local.init(repoFormat);

    local.withHttpFollowRedirectsOption("true");

    CommandOutput commandOutput =
        local.simpleCommand("config", "--get-all", "http.followRedirects");
    assertThat(commandOutput.getStdout().trim()).hasLength(4);
    assertThat(commandOutput.getStdout().contains("true")).isTrue();
  }

  @Test
  public void testFetchSingleRefWithTags_sha1Reference() throws Exception {
    GitRepository local =
        GitRepository.newBareRepo(
            Files.createTempDirectory("localDir"),
            getGitEnv(),
            /* verbose= */ true,
            DEFAULT_TIMEOUT,
            /* noVerify= */ false);
    local.init(repoFormat);
    GitTestUtil.writeFile(workdir, "a/foo.txt", "a");
    repository.add().files("a/foo.txt").run();
    repository.simpleCommand("commit", "a/foo.txt", "-m", "message");
    repository.simpleCommand("tag", "foo");
    repository.simpleCommand("tag", "bar");
    repository.simpleCommand("tag", "baz");

    // Get the sha1
    String fetchUrl = "file://" + repository.getGitDir();

    var unused =
        local.fetchSingleRefWithTags(
            fetchUrl, repository.getHeadRef().getHash(), true, false, Optional.empty());

    String gitTagStdOut = local.simpleCommand("tag").getStdout();
    assertThat(gitTagStdOut).contains("foo");
    assertThat(gitTagStdOut).contains("bar");
    assertThat(gitTagStdOut).contains("baz");
  }

  @Test
  public void testPartialFetch() throws Exception {
    GitRepository local = GitRepository.newBareRepo(Files.createTempDirectory("localDir"),
        getGitEnv(), /*verbose=*/true, DEFAULT_TIMEOUT, /*noVerify=*/ false);
    local.init(repoFormat);
    local = local.enablePartialFetch();
    GitTestUtil.writeFile(workdir, "a/foo.txt", "a");
    GitTestUtil.writeFile(workdir, "b/bar.txt", "b");
    repository.add().files("a/foo.txt").run();
    repository.add().files("b/bar.txt").run();
    repository.simpleCommand("commit", "a/foo.txt", "b/bar.txt", "-m", "message");
    String fetchUrl = "file://" + repository.getGitDir();

    local.fetch(
        fetchUrl,
        ImmutableList.of("refs/*:refs/*"),
        GitFetchOptions.builder().setPrune(true).setForce(true).setPartialFetch(true).build());
    CommandOutput commandOutput =
        local.simpleCommand("config", "--get-regexp", "remote..*.partialclonefilter");
    assertThat(commandOutput.getStdout()).contains("blob:none");
  }

  @Test
  public void returnSameObjectWithPartialFetchSet() throws Exception {
    GitRepository local = GitRepository.newBareRepo(Files.createTempDirectory("localDir"),
        getGitEnv(), /*verbose=*/true, DEFAULT_TIMEOUT, /*noVerify=*/ false);
    local.init(repoFormat);
    GitRepository sameLocal = local.enablePartialFetch();

    assertThat(sameLocal).isEqualTo(local);
  }

  @Test
  public void testSparseCheckout() throws Exception {
    GitRepository local = GitRepository.newBareRepo(Files.createTempDirectory("localDir"),
        getGitEnv(), /*verbose=*/true, DEFAULT_TIMEOUT, /*noVerify=*/ false);
    local.init(repoFormat);
    local = local.enablePartialFetch();

    local.withWorkTree(workdir).setSparseCheckout(ImmutableSet.of("foo", "bar"));
    String sparseCheckout =
        local.withWorkTree(workdir).simpleCommand("sparse-checkout", "list").getStdout();
    assertThat(Splitter.on("\n").trimResults().omitEmptyStrings().splitToList(sparseCheckout))
        .containsExactly("foo", "bar");
  }

  @Test
  public void testForceCheckout() throws Exception {

    Path localWorkdir = Files.createTempDirectory("workdir");
    GitRepository local = GitRepository.newBareRepo(Files.createTempDirectory("localDir"),
        getGitEnv(), /*verbose=*/true, DEFAULT_TIMEOUT, /*noVerify=*/ false);
    local.init(repoFormat);
    writeFile(workdir, "a/foo.txt", "a");
    writeFile(workdir, "b/bar.txt", "b");
    repository.add().files("a/foo.txt").run();
    repository.add().files("b/bar.txt").run();
    repository.simpleCommand("commit", "a/foo.txt", "b/bar.txt", "-m", "message");
    String fetchUrl = "file://" + repository.getGitDir();

    local.fetch(
        fetchUrl,
        ImmutableList.of("refs/*:refs/*"),
        GitFetchOptions.builder().setPrune(true).setForce(true).build());
    local
        .withWorkTree(localWorkdir)
        .forceCheckout(defaultBranch, ImmutableSet.of("a"), DEFAULT_TIMEOUT);

    assertThat(Files.exists(localWorkdir.resolve("a/foo.txt"))).isTrue();
    assertThat(Files.exists(localWorkdir.resolve("b/bar.txt"))).isFalse();
  }

  @Test
  public void testFetchWithDepth() throws Exception {
    Path localWorkdir = Files.createTempDirectory("workdir");
    GitRepository local =
        GitRepository.newBareRepo(
            Files.createTempDirectory("localDir"),
            getGitEnv(),
            /*verbose=*/ true,
            DEFAULT_TIMEOUT,
            /*noVerify=*/ false);
    local.init(repoFormat);

    writeFile(workdir, "a/foo.txt", "a");
    repository.add().files("a/foo.txt").run();
    repository.simpleCommand("commit", "a/foo.txt", "-m", "message for commit 1");

    writeFile(workdir, "b/bar.txt", "b");
    repository.add().files("b/bar.txt").run();
    repository.simpleCommand("commit", "b/bar.txt", "-m", "message for commit 2");

    writeFile(workdir, "c/baz.txt", "c");
    repository.add().files("c/baz.txt").run();
    repository.simpleCommand("commit", "c/baz.txt", "-m", "message for commit 3");

    String fetchUrl = "file://" + repository.getGitDir();
    local.fetch(
        fetchUrl,
        ImmutableList.of("refs/*:refs/*"),
        GitFetchOptions.builder().setPrune(true).setForce(true).setDepth(2).build());

    assertThat(local.simpleCommand("rev-list", "--count", "HEAD").getStdout().trim())
        .isEqualTo("2");
    assertThat(local.simpleCommand("log").getStdout()).contains("message for commit 3");
    assertThat(local.simpleCommand("log").getStdout()).contains("message for commit 2");
    assertThat(local.simpleCommand("log").getStdout()).doesNotContain("message for commit 1");
  }

  @Test
  public void testFetchNonHeadSHA1() throws Exception {
    List<Iterable<String>> requestedFetches = new ArrayList<>();

    GitRepository dest =
        new GitRepository(
            Files.createTempDirectory("destDir"),
            /* workTree= */ null,
            true,
            getGitEnv(),
            DEFAULT_TIMEOUT,
            /* noVerify= */ false,
            /* pushOptionsValidator= */ new GitRepository.PushOptionsValidator(Optional.empty()),
            /* gitRepositoryHook= */ null) {

          @Override
          public FetchResult fetch(
              String url, Iterable<String> refspecs, GitFetchOptions options)
              throws RepoException, ValidationException {
            requestedFetches.add(refspecs);
            return super.fetch(
                url, refspecs, options.toBuilder().setDepth(Optional.empty()).build());
          }
        }.init(repoFormat);

    Files.write(workdir.resolve("foo.txt"), "aaa".getBytes(UTF_8));
    repository.add().files("foo.txt").run();
    repository.simpleCommand("commit", "foo.txt", "-m", "message 1");

    assertThrows(
        CannotResolveRevisionException.class,
        () ->
            dest.fetchSingleRef(
                "file://" + repository.getGitDir(), "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                false, Optional.empty()));

    // This is the important part of the test: We do two fetches, the first ones for the default
    // head and if it fails we do one for the ref
    assertThat(requestedFetches)
        .isEqualTo(
            ImmutableList.of(
                ImmutableList.of(),
                ImmutableList.of(
                    "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa:refs/copybara_fetch/aaaaaaaaaa"
                        + "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"),
                ImmutableList.of(
                    "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa:refs/copybara_fetch/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")));
  }

  @Test
  public void fetchNonSha1Ref_finalRefspecAfterMultipleFailuresHasCopybaraFullRef()
      throws Exception {
    List<Iterable<String>> requestedFetches = new ArrayList<>();

    GitRepository dest =
        new GitRepository(
            Files.createTempDirectory("destDir"),
            /* workTree= */ null,
            /* verbose= */ true,
            getGitEnv(),
            DEFAULT_TIMEOUT,
            /* noVerify= */ false,
            /* pushOptionsValidator= */ new GitRepository.PushOptionsValidator(Optional.empty()),
            /* gitRepositoryHook= */ null) {

          @Override
          public FetchResult fetch(
              String url, Iterable<String> refspecs, GitFetchOptions options)
              throws RepoException, ValidationException {
            requestedFetches.add(refspecs);
            return super.fetch(
                url, refspecs, options.toBuilder().setDepth(Optional.empty()).build());
          }
        }.init(repoFormat);

    Files.write(workdir.resolve("foo.txt"), "aaa".getBytes(UTF_8));
    repository.add().files("foo.txt").run();
    repository.simpleCommand("commit", "foo.txt", "-m", "message 1");

    assertThrows(
        CannotResolveRevisionException.class,
        () ->
            dest.fetchSingleRef(
                "file://" + repository.getGitDir(), "capybara", false, Optional.empty()));

    // Ensure that after all the fetch attempts, we at least try to map the ref to
    // refs/*/<ref>_copybara_full_ref as it is not a SHA1.
    assertThat(requestedFetches)
        .containsExactly(
            ImmutableList.of(
                "capybara:refs/copybara_fetch/capybara",
                "refs/*/capybara:refs/copybara_fetch/refs/*/capybara_copybara_full_ref"),
            ImmutableList.of("capybara:refs/copybara_fetch/capybara"));
  }

  @Test
  public void testFetchRemoteNoHEAD() throws Exception {
    List<Iterable<String>> requestedFetches = new ArrayList<>();

    GitRepository dest =
        new GitRepository(
            Files.createTempDirectory("destDir"),
            /* workTree= */ null,
            true,
            getGitEnv(),
            DEFAULT_TIMEOUT,
            /* noVerify= */ false,
            /* pushOptionsValidator= */ new GitRepository.PushOptionsValidator(Optional.empty()),
            /* gitRepositoryHook= */ null) {

          @Override
          public FetchResult fetch(
              String url, Iterable<String> refspecs, GitFetchOptions options)
              throws RepoException, ValidationException {
            requestedFetches.add(refspecs);
            return super.fetch(
                url, refspecs, options.toBuilder().setDepth(Optional.empty()).build());
          }
        }.init(repoFormat);

    Files.write(workdir.resolve("foo.txt"), "aaa".getBytes(UTF_8));
    repository.add().files("foo.txt").run();
    repository.simpleCommand("commit", "foo.txt", "-m", "message 1");
    GitRevision rev = repository.resolveReference("HEAD");
    // Direct HEAD to another non-existent ref so that it fails fetching the default HEAD.
    // We don't delete because this makes it an invalid local repo.
    GitTestUtil.writeFile(repository.getGitDir(), "HEAD",
        "ref: refs/heads/other");
    dest.fetchSingleRef(
        "file://" + repository.getGitDir(), rev.getHash(), false, Optional.empty());
  }

  @Test
  public void testFetchInvalidGitRepo() throws Exception {
    GitRepository dest = GitRepository.newBareRepo(Files.createTempDirectory("destDir"),
        getGitEnv(), /*verbose=*/true, DEFAULT_TIMEOUT, /*noVerify=*/ false);
    dest.init(repoFormat);

    Path notAGitRepo = Files.createTempDirectory("not_a_git_repo");
    String fetchUrl = "file://" + notAGitRepo.toString();

    assertThrows(
        CannotResolveRevisionException.class,
        () ->
            dest.fetch(
                fetchUrl,
                ImmutableList.of("refs/*:refs/*"),
                GitFetchOptions.builder().setPrune(true).setForce(true).build()));
  }

  @Test
  public void testCheckoutLocalBranch() throws Exception {
    RepoException expected =
        assertThrows(RepoException.class, () -> repository.simpleCommand("checkout", "foo"));
    assertThat(expected).hasMessageThat().contains("Cannot find reference 'foo'");
  }

  @Test
  // Test the checkout used for destination reader
  public void testCheckoutSymlink() throws Exception {
    Files.write(workdir.resolve("target"), "target".getBytes(UTF_8));
    Files.createSymbolicLink(workdir.resolve("symlink"), workdir.resolve("target"));

    repository.simpleCommand("add", ".");
    repository.simpleCommand("commit", "-m", "create symlink");
    GitRevision rev = repository.getHeadRef();

    Path tempDir = Files.createTempDirectory("testDestination");
    repository.checkout(Glob.ALL_FILES, tempDir, rev);
    assertThat(Files.isSymbolicLink(tempDir.resolve("symlink"))).isTrue();
  }

  @Test
  public void testCheckoutBinaryFile() throws Exception {
    var contents = new byte[]{ (byte) 0, (byte) 1, (byte) 2, (byte) 127, (byte) 128, (byte) 254, (byte) 255};
    Files.write(workdir.resolve("binary"), contents);

    repository.simpleCommand("add", ".");
    repository.simpleCommand("commit", "-m", "add binary file");
    GitRevision rev = repository.getHeadRef();

    Path tempDir = Files.createTempDirectory("testDestination");
    repository.checkout(Glob.ALL_FILES, tempDir, rev);
    assertThat(Files.readAllBytes(tempDir.resolve("binary"))).isEqualTo(contents);
  }

  @Test
  public void validateUrl() throws Exception {
    doValidateUrl("ssh://git@github.com:foo/foo.git");
    doValidateUrl("https://github.com/foo/foo");
    doValidateUrl("https://localhost:33333/foo/bar");
    doValidateUrl("https://localhost:33333/foo/bar?some_arg=1&other_arg=2");
    doValidateUrl("protocol://some/url");
    doValidateUrl("git@github.com:foo/foo.git");
    doValidateUrl("ssh://git@private.com:foo/foo.git");
    doValidateUrl("ssh://git@private.com/foo/foo.git");
    doValidateUrl("git@internal-git.mycompany.net:client_repo/mobile-apps.git");
    doValidateUrl("git@internal-git.mycompany.net:9811/client_repo/mobile-apps.git");
    doValidateUrl("git@internal-git.mycompany.net:9811:client_repo/mobile-apps.git");
    doValidateUrl("https://internal-git.mycompany.net/client_repo/mobile-apps.git");
    doValidateUrl("https://internal-git.mycompany.net/client_repo/mobile-apps");
    doValidateUrl("https://internal-git.mycompany.net:8911/client_repo/mobile-apps");

    // A folder is a valid url. We do a sanity check internally that the directory exist. See
    // #invalidUrl test for a failure case.
    doValidateUrl(workdir.toFile().getAbsolutePath());
    doValidateUrl("file://" + workdir.toFile().getAbsolutePath());
    doValidateUrl("file:///tmp/copybara-test/");
    doValidateUrl("file:///tmp/localhost:3333/");
  }

  @Test
  public void invalidUrl() throws Exception {
    RepoException expected =
        assertThrows(RepoException.class, () -> GitRepository.validateUrl("lalala"));
    assertThat(expected).hasMessageThat().contains("URL 'lalala' is not valid");
  }

  @Test
  public void httpUrl() throws RepoException {
    ValidationException expected =
        assertThrows(
            ValidationException.class,
            () -> GitRepository.validateUrl("http://github.com/foo/foo"));
    assertThat(expected)
        .hasMessageThat()
        .contains("URL 'http://github.com/foo/foo' is not valid - should be using https");
  }

  private void doValidateUrl(String url) throws Exception {
    assertThat(GitRepository.validateUrl(url)).isEqualTo(url);
  }

  @Test
  public void testLsRemote() throws Exception {
    Files.write(workdir.resolve("foo.txt"), new byte[]{});
    repository.add().files("foo.txt").run();
    repository.simpleCommand("commit", "foo.txt", "-m", "message");
    repository.branch("b1").run();

    Map<String, String> refsToShas =
        GitRepository.lsRemote(
            "file://" + repository.getGitDir(),
            Collections.emptyList(),
            new GitEnvironment(System.getenv()), /*maxLogLines*/
            -1);
    assertThat(refsToShas.size()).isEqualTo(3);
    String headSha = refsToShas.get("HEAD");
    assertThat(refsToShas.get("refs/heads/b1")).isEqualTo(headSha);
    assertThat(refsToShas.get("refs/heads/" + defaultBranch)).isEqualTo(headSha);

    repository.simpleCommand("checkout", "b1");
    Files.write(workdir.resolve("boo.txt"), new byte[]{});
    repository.add().files("boo.txt").run();
    repository.simpleCommand("commit", "boo.txt", "-m", "message");
    refsToShas =
        GitRepository.lsRemote(
            "file://" + repository.getGitDir(),
            Collections.emptyList(),
            new GitEnvironment(System.getenv()), /*maxLogLines*/
            -1);
    assertThat(refsToShas.size()).isEqualTo(3);
    assertThat(refsToShas.get("refs/heads/b1")).isNotEqualTo(headSha);
  }

  @Test
  public void testLsRemote_withRowLimit_skipsOldestRefs() throws Exception {
    for (int i = 0; i < 10; i++) {
      Files.write(workdir.resolve(String.format("foo_%s.txt", i)), new byte[] {});
      repository.add().files(String.format("foo_%s.txt", i)).run();
      repository.simpleCommand("commit", String.format("foo_%s.txt", i), "-m", "message");
      repository.branch(String.format("b%s", i)).run();
    }

    Map<String, String> refsToShas =
        GitRepository.lsRemote(
            "file://" + repository.getGitDir(),
            Collections.emptyList(),
            new GitEnvironment(System.getenv()),
            Collections.emptyList(),
            /* maxLsRemoteLimit= */ 6);

    assertThat(refsToShas.keySet())
        .containsExactly(
            "HEAD",
            "refs/heads/b0",
            "refs/heads/b1",
            "refs/heads/b2",
            "refs/heads/b3",
            "refs/heads/b4");
  }

  @Test
  public void testLsRemoteNotExist() throws Exception {
    String url = "file://" + Files.createTempDirectory("foo");

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> GitRepository.lsRemote(
                url,
                Collections.emptyList(),
                new GitEnvironment(System.getenv()), /*maxLogLines*/
                -1));

    assertThat(e).hasMessageThat()
            .contains("Permission denied running ls-remote for '" + url + "'");
  }

  @Test
  public void testLsTreeWithReviewContext() throws Exception {
    Files.write(Files.createDirectories(workdir.resolve("foo")).resolve("foo.txt"), new byte[]{});
    repository.add().files("foo/foo.txt").run();
    repository.simpleCommand("commit", "foo/foo.txt", "-m", "message");
    GitRevision rev = new GitRevision(repository, repository.parseRef("HEAD"),
        "this is review text", /*reference=*/null, ImmutableListMultimap.of(), /*url=*/null);
    ImmutableList<TreeElement> result = repository.lsTree(rev, "foo/", false, false);
    assertThat(result).hasSize(1);
    assertThat(result.get(0).path()).isEqualTo("foo/foo.txt");
    assertThat(result.get(0).type()).isEqualTo(GitObjectType.BLOB);
  }

  @Test
  public void testLsTreeWithUnicodeChars() throws Exception {
    Files.write(Files.createDirectories(workdir.resolve("foo"))
        .resolve("someFile \320\263.test"), new byte[]{});
    repository.add().all().run();
    repository.simpleCommand("commit", "-m", "message");
    GitRevision rev = new GitRevision(repository, repository.parseRef("HEAD"),
        "this is review text", /*reference=*/null, ImmutableListMultimap.of(), /*url=*/null);
    ImmutableList<TreeElement> result = repository.lsTree(rev, "foo/", false, false);
    assertThat(result).hasSize(1);
    assertThat(result.get(0).path()).isEqualTo("foo/someFile \320\263.test");
    assertThat(result.get(0).type()).isEqualTo(GitObjectType.BLOB);
  }

  @Test
  public void testLsTreeDontDoubleEscape() throws Exception {
    Files.write(Files.createDirectories(workdir.resolve("foo"))
        .resolve("one\t.test"), new byte[]{});
    Files.write(Files.createDirectories(workdir.resolve("foo"))
        .resolve("two\\t.test"), new byte[]{});
    repository.add().all().run();
    repository.simpleCommand("commit", "-m", "message");
    GitRevision rev = new GitRevision(repository, repository.parseRef("HEAD"),
        "this is review text", /*reference=*/null, ImmutableListMultimap.of(), /*url=*/null);
    ImmutableList<TreeElement> result = repository.lsTree(rev, "foo/", false, false);
    assertThat(result.stream().map(TreeElement::path).collect(toImmutableList()))
        .containsExactly("foo/one\t.test", "foo/two\\t.test");
  }

  @Test
  public void commitWithLargeDescription() throws IOException, RepoException, ValidationException {
    String line = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789\n";
    int repeats = SOME_LARGE_INPUT_SIZE / line.getBytes(StandardCharsets.UTF_8).length;
    StringBuilder descBuilder = new StringBuilder();
    for (int i = 0; i < repeats; i++) {
      descBuilder.append(line);
    }
    Files.write(workdir.resolve("foo.txt"), new byte[]{});
    repository.add().files("foo.txt").run();
    ZonedDateTime date = ZonedDateTime.now(ZoneId.of("-07:00"))
        .truncatedTo(ChronoUnit.SECONDS);
    String description = descBuilder.toString();
    repository.commit("Foo <foo@bara.com>", date, description);

    ImmutableList<GitLogEntry> entries = repository.log(defaultBranch)
        .includeBody(true)
        .includeFiles(false)
        .run();
    assertThat(Iterables.getOnlyElement(entries).body())
        .isEqualTo(description);
  }

  @Test
  public void testPush() throws Exception {
    GitRepository remote =
        GitRepository.newBareRepo(
                Files.createTempDirectory("remote"),
                getGitEnv(),
                /* verbose= */ true,
                DEFAULT_TIMEOUT,
                /* noVerify= */ false)
            .init(repoFormat);
    Files.write(workdir.resolve("foo.txt"), new byte[]{});
    repository.add().files("foo.txt").run();
    repository.simpleCommand("commit", "-m", "message");

    String remoteUrl = "file:///" + remote.getGitDir();

    // Push the first version. Need to force because destination is empty
    repository.push()
        .withRefspecs(remoteUrl, ImmutableList.of(repository
            .createRefSpec("+" + defaultBranch + ":" + defaultBranch)))
        .run();

    assertThat(Iterables.transform(remote.log(defaultBranch).run(), GitLogEntry::body))
        .containsExactly("message\n");

    Files.write(workdir.resolve("foo.txt"), "a".getBytes(UTF_8));
    repository.add().files("foo.txt").run();
    repository.simpleCommand("commit", "-m", "message2");

    // Try a simple push that is fast-forward
    repository
        .push()
        .withRefspecs(
            remoteUrl,
            ImmutableList.of(repository.createRefSpec(defaultBranch + ":" + defaultBranch)))
        .run();
    assertThat(Iterables.transform(remote.log(defaultBranch).run(), GitLogEntry::body))
        .containsExactly("message2\n", "message\n");

    repository.simpleCommand("reset", "--hard", "HEAD~1");
    String sha1 = repository.getHeadRef().getHash();

    Files.write(workdir.resolve("foo.txt"), "a".getBytes(UTF_8));
    repository.add().files("foo.txt").run();
    repository.simpleCommand("commit", "-m", "message3");
    // We replaced the last commit. Should fail because we don't force
    NonFastForwardRepositoryException e =
        assertThrows(
            NonFastForwardRepositoryException.class,
            () ->
                repository
                    .push()
                    .withRefspecs(
                        remoteUrl, ImmutableList.of(
                            repository.createRefSpec(defaultBranch + ":" + defaultBranch)))
                    .run());
    assertThat(e).hasMessageThat().matches(".*Failed to push to .*"
        + "because local/origin history is behind destination.*");
    assertThat(e.getCause()).hasMessageThat().contains("[rejected]");
    // Now it fails because we expect a different sha
    NonFastForwardRepositoryException expectedFail =
        assertThrows(
            NonFastForwardRepositoryException.class,
            () ->
                repository
                    .push()
                    .withForceLease(ImmutableMap.of(defaultBranch, sha1))
                    .withRefspecs(
                        remoteUrl,
                        ImmutableList.of(
                            repository.createRefSpec(defaultBranch + ":" + defaultBranch)))
                    .run());
    assertThat(expectedFail.getCause()).hasMessageThat().contains("(stale info)");
    assertThat(expectedFail.getCause()).hasMessageThat().contains("[rejected]");
    // Now it works because we force the push
    repository.push()
        .withRefspecs(remoteUrl, ImmutableList.of(
            repository.createRefSpec("+" + defaultBranch + ":" + defaultBranch)))
        .run();

    assertThat(Iterables.transform(remote.log(defaultBranch).run(), GitLogEntry::body))
        .containsExactly("message3\n", "message\n");
  }

  @Test
  public void testPushPrune() throws Exception {
    GitRepository remote = GitRepository.newBareRepo(Files.createTempDirectory("remote"),
        getGitEnv(), /*verbose=*/true, DEFAULT_TIMEOUT, /*noVerify=*/ false);
    remote.init(repoFormat);
    Files.write(workdir.resolve("foo.txt"), new byte[]{});
    repository.add().files("foo.txt").run();
    repository.simpleCommand("commit", "-m", "message");
    repository.branch("other").run();

    String remoteUrl = "file:///" + remote.getGitDir();

    repository.push()
        .withRefspecs(remoteUrl, ImmutableList.of(repository.createRefSpec("+*:*")))
        .run();

    assertThat(remote.refExists(defaultBranch)).isTrue();
    assertThat(remote.refExists("other")).isTrue();

    repository.simpleCommand("branch", "-d", "other");

    repository.push()
        .withRefspecs(remoteUrl, ImmutableList.of(repository.createRefSpec("*:*")))
        .run();

    assertThat(remote.refExists(defaultBranch)).isTrue();
    assertThat(remote.refExists("other")).isTrue();

    repository.push().prune(true)
        .withRefspecs(remoteUrl, ImmutableList.of(repository.createRefSpec("*:*")))
        .run();

    assertThat(remote.refExists(defaultBranch)).isTrue();
    assertThat(remote.refExists("other")).isFalse();
  }

  @Test
  public void testPushWithZeroTimeout() throws Exception {
    GitRepository remote =
        GitRepository.newBareRepo(
                Files.createTempDirectory("remote"),
                getGitEnv(),
                /* verbose= */ true,
                DEFAULT_TIMEOUT,
                /* noVerify= */ false)
            .init(repoFormat);
    Files.writeString(workdir.resolve("foo.txt"), "");

    GitRepository origin =
        GitRepository.newBareRepo(
                gitDir, getGitEnv(), /* verbose= */ true, Duration.ZERO, /* noVerify= */ false)
            .withWorkTree(workdir)
            .init(repoFormat);
    origin.add().files("foo.txt").run();
    origin.simpleCommand("commit", "-m", "message");

    String remoteUrl = "file:///" + remote.getGitDir();

    RepoException expected =
        assertThrows(
            RepoException.class,
            () ->
                origin
                    .push()
                    .withRefspecs(remoteUrl, ImmutableList.of(origin.createRefSpec("+*:*")))
                    .run());
    assertThat(expected)
        .hasMessageThat()
        .contains(
            "Command 'git' killed by Copybara after timeout (0s). If this fails during a fetch or"
                + " push use --repo-timeout flag.");
  }

  @Test
  public void testPushWithHook() throws Exception {
    RepoException expected = assertThrows(RepoException.class, () -> doPushWithHook(repository));
    assertThat(expected).hasMessageThat().contains("Hook run");
  }

  @Test
  public void testPushWithHook_noVerify() throws Exception {
    GitRepository origin =
        GitRepository
            .newBareRepo(gitDir, getGitEnv(), /*verbose=*/true,
                DEFAULT_TIMEOUT, /*noVerify=*/ true)
            .withWorkTree(workdir);
    doPushWithHook(origin);
  }

  public void doPushWithHook(GitRepository origin) throws Exception {
    GitRepository remote = GitRepository.newBareRepo(Files.createTempDirectory("remote"),
        getGitEnv(), /*verbose=*/true, DEFAULT_TIMEOUT, /*noVerify=*/ false);
    remote.init(repoFormat);
    Files.createDirectories(gitDir.resolve("hooks"));
    Path hook = gitDir.resolve("hooks/pre-commit");
    Files.write(
        hook,
        """
        #!/bin/bash
        echo Hook run
        exit 1\
        """
            .getBytes(StandardCharsets.UTF_8));
    hook.toFile().setExecutable(true);

    Files.write(workdir.resolve("secret.txt"), "ya29.123456789fakeoauth".getBytes(
        StandardCharsets.UTF_8));
    origin.add().files("secret.txt").run();
    ZonedDateTime date = ZonedDateTime.now(ZoneId.of("-07:00"))
        .truncatedTo(ChronoUnit.SECONDS);
    origin.commit(COMMITER.toString(), date, "initial");
    new PushCmd(
            origin,
            "file://" + remote.getGitDir(),
            ImmutableList.of(repository.createRefSpec("+" + defaultBranch + ":" + defaultBranch)),
            false,
            false,
            ImmutableMap.of(),
            ImmutableList.of(),
            /* pushOptionsValidator= */ new GitRepository.PushOptionsValidator(Optional.empty()))
        .run();
  }

  @Test
  public void testPushWithDestinationOptions_onlyUserOptionsValidated() throws Exception {
    GitRepository localRepository =
        GitRepository.newBareRepo(
                gitDir,
                getGitEnv(),
                /* verbose= */ true,
                DEFAULT_TIMEOUT,
                /* noVerify= */ false,
                new GitRepository.PushOptionsValidator(
                    Optional.of(ImmutableList.of("allowed_push_option"))))
            .withWorkTree(workdir);

    PushCmd cmd =
        localRepository
            .push()
            .withPushOptions(
                ImmutableList.of("allowed_push_option"),
                ImmutableList.of("destination_push_option=value"));

    assertThat(cmd.pushOptions())
        .containsExactly("allowed_push_option", "destination_push_option=value")
        .inOrder();
    assertThrows(
        ValidationException.class,
        () ->
            localRepository
                .push()
                .withPushOptions(
                    ImmutableList.of("destination_push_option=value"),
                    ImmutableList.of("destination_push_option=value")));
    assertThrows(
        ValidationException.class,
        () ->
            localRepository
                .push()
                .withPushOptions(ImmutableList.of("destination_push_option=value")));
  }

  @Test
  public void testPushWithAllowedOptionsButUnsupportedRemote() throws Exception {
    GitRepository remote =
        GitRepository.newBareRepo(
                Files.createTempDirectory("remote"),
                getGitEnv(),
                /* verbose= */ true,
                DEFAULT_TIMEOUT,
                /* noVerify= */ false)
            .init(repoFormat);
    Files.writeString(workdir.resolve("foo.txt"), "test content");
    repository.add().files("foo.txt").run();
    ZonedDateTime date = ZonedDateTime.now(ZoneId.of("-07:00")).truncatedTo(ChronoUnit.SECONDS);
    repository.commit(COMMITER.toString(), date, "initial");

    GitRepository localRepository =
        GitRepository.newBareRepo(
                gitDir,
                getGitEnv(),
                /* verbose= */ true,
                DEFAULT_TIMEOUT,
                /* noVerify= */ false,
                new GitRepository.PushOptionsValidator(Optional.empty()))
            .withWorkTree(workdir);
    PushCmd cmd =
        localRepository
            .push()
            .withRefspecs(
                "file://" + remote.getGitDir(), ImmutableList.of(repository.createRefSpec("+*:*")))
            .withPushOptions(ImmutableList.of("example_push_option"))
            .prune(false);
    RepoException expectedException = assertThrows(RepoException.class, () -> cmd.run());
    assertThat(expectedException).hasMessageThat().contains("--push-option=example_push_option");
    // expected, this folder doesn't support push options
    assertThat(expectedException)
        .hasMessageThat()
        .contains("the receiving end does not support push options");
  }

  @Test
  public void testLightWeightTag() throws Exception {
    setUpForTagTest(null);
    CommandOutput commandOutput = repository.simpleCommand("tag", "-n9");
    assertThat(commandOutput.getStdout()).matches(".*" + TEST_TAG_NAME + ".*message_1.*\\n");
  }

  @Test
  public void testAnnotatedTag() throws Exception {
    setUpForTagTest("message_2");
    CommandOutput commandOutput = repository.simpleCommand("tag", "-n9");
    assertThat(commandOutput.getStdout()).matches(
        ".*" + TEST_TAG_NAME + ".*message_2.*\\n");
  }

  @Test
  public void testTagWithExistingTag() throws Exception {
    setUpForTagTest("message_2");
    RepoException e = assertThrows(RepoException.class, () -> repository.tag(TEST_TAG_NAME).run());
    assertThat(e).hasMessageThat().contains("Stderr: fatal: tag 'test_v1' already exists");
  }

  @Test
  public void testTagWithExistingTagAndForce() throws Exception {
    setUpForTagTest("message_2");
    repository.tag(TEST_TAG_NAME).withAnnotatedTag("message_3").force(true).run();
    CommandOutput commandOutput = repository.simpleCommand("tag", "-n9");
    assertThat(commandOutput.getStdout()).matches(
        ".*" + TEST_TAG_NAME + ".*message_3.*\\n");
  }

  @Test
  public void testLogWithTag() throws Exception {
    simpleChange(repository, "foo.txt", "1", "message_a");
    repository.tag("1.2.3").withAnnotatedTag("message_1").run();
    simpleChange(repository, "foo.txt", "2", "message_b");
    repository.tag("1.2.4").withAnnotatedTag("message_2").run();
    simpleChange(repository, "foo.txt", "3", "message_c");
    repository.tag("1.3.0").withAnnotatedTag("message_3").run();

    ImmutableList<GitLogEntry> result = repository.log("*").includeTags(true).run();
    ImmutableList<String> tags =
        result.stream()
            .map(e -> e.tag().contextReference())
            .collect(ImmutableList.toImmutableList());

    assertThat(tags).containsExactly("1.2.3", "1.2.4", "1.3.0");
  }

  @Test
  public void testLogWithNoWalk() throws Exception {
    simpleChange(repository, "foo.txt", "1", "message_a");
    simpleChange(repository, "foo.txt", "2", "message_b");
    simpleChange(repository, "foo.txt", "3", "message_c");

    ImmutableList<GitLogEntry> resultWithWalk = repository.log("*").run();
    ImmutableList<GitLogEntry> resultNoWalk = repository.log("*").noWalk(true).run();

    assertThat(resultWithWalk.size()).isEqualTo(3);
    assertThat(resultNoWalk.size()).isEqualTo(1);
  }

  @Test
  public void testReadFileBytes() throws Exception {
    Files.write(workdir.resolve("foo.txt"), "foo".getBytes(UTF_8));
    singleFileCommit("test", "foo.txt", "Hello");
    assertThat(
            new String(
                repository.readFileBytes("refs/heads/" + defaultBranch, "foo.txt"),
                StandardCharsets.UTF_8))
        .isEqualTo("Hello");
  }

  @Test
  public void testReadFile() throws Exception {
    Files.write(workdir.resolve("foo.txt"), "foo".getBytes(UTF_8));
    singleFileCommit("test", "foo.txt", "Hello");
    assertThat(repository.readFile("refs/heads/" + defaultBranch, "foo.txt")).isEqualTo("Hello");
  }

  @Test
  public void testLastModified() throws Exception {
    var change1 = simpleChange(repository, "bar.txt", "1", "1");
    var change2 = simpleChange(repository, "foo.txt", "2", "2");
    var change3 = simpleChange(repository, "bar.txt", "3", "3");
    var change4 = simpleChange(repository, "foo.txt", "4", "4");
    var change5 = simpleChange(repository, "bar.txt", "5", "5");

    assertThat(repository.lastModified("HEAD", "bar.txt")).isEqualTo(change5.getHash());
    assertThat(repository.lastModified("HEAD", "foo.txt")).isEqualTo(change4.getHash());
    assertThat(repository.lastModified(change4.getHash(), "foo.txt")).isEqualTo(change4.getHash());
    assertThat(repository.lastModified(change4.getHash(), "bar.txt")).isEqualTo(change3.getHash());
    assertThat(repository.lastModified(change2.getHash(), "bar.txt")).isEqualTo(change1.getHash());
  }

  @Test
  public void testEmptyCommitNoBaseline() throws Exception {
    GitRepository bare = GitRepository
        .newBareRepo(gitDir, getGitEnv(), /*verbose=*/true, DEFAULT_TIMEOUT, /*noVerify=*/ false);
    EmptyChangeException expected = assertThrows(EmptyChangeException.class, () ->
        bare.commit("Copybara", ZonedDateTime.now(ZoneId.of("-07:00")), "this should be empty"));
    assertThat(expected).hasMessageThat()
        .contains("Migration of the revision resulted in an empty change from baseline 'unknown'.");
  }

  @Test
  public void headRef() throws Exception {
    String branch = "test";
    GitRepository repo = repository.withWorkTree(workdir);
    repo.init(repoFormat);
    repo.simpleCommand("checkout", "-b", branch);
    Files.write(workdir.resolve("foo.txt"), new byte[]{});
    repository.add().files("foo.txt").run();
    repo.simpleCommand("commit", "foo.txt", "-m", "message_a");

    assertThat(repo.getHeadRef().contextReference()).isEqualTo(branch);
    assertThat(repo.getHeadRef().fixedReference()).isEqualTo(repository.getHeadRef().getHash());
  }

  @Test
  public void cheryPick() throws Exception {
    String branch = "test";
    GitRepository mockRemoteRepo = repository.withWorkTree(workdir);
    mockRemoteRepo.init(repoFormat);
    mockRemoteRepo.simpleCommand("checkout", "-b", branch);
    Files.write(workdir.resolve("foo.txt"), new byte[]{});
    repository.add().files("foo.txt").run();
    mockRemoteRepo.simpleCommand("commit", "foo.txt", "-m", "message_a");
    String sha1 =  mockRemoteRepo.resolveReference("HEAD").getHash();

    // mock local repo
    Path localWorkTree = Files.createTempDirectory("localWorkTree");
    Path localGitDir = Files.createTempDirectory("localGitDir");
    GitRepository localRepo = mockRepository(localGitDir, localWorkTree);

    GitRevision ignored = localRepo.fetchSingleRef(
        mockRemoteRepo.getGitDir().toString(), branch, false, Optional.empty());

    assertThat(localRepo.tryToCherryPick(sha1)).isTrue();
  }

  @Test
  public void testHasSameTreeTrue() throws Exception {
    //                     * +(baz.txt("baz"))
    //                     |
    // +(baz.txt("baz")) * * +(bar.txt("bar"))
    //                    \|
    //                     * +(foo.txt(""))
    repository.simpleCommand("checkout", "-b", defaultBranch);
    Files.writeString(workdir.resolve("foo.txt"), "");
    repository.add().files("foo.txt").run();
    repository.simpleCommand("commit", "-m", "add foo");
    String firstCommitSha1 = repository.resolveReference("HEAD").getHash();

    Files.writeString(workdir.resolve("bar.txt"), "bar");
    repository.add().files("bar.txt").run();
    repository.simpleCommand("commit", "-m", "add bar");

    Files.writeString(workdir.resolve("baz.txt"), "baz");
    repository.add().files("baz.txt").run();
    repository.simpleCommand("commit", "-m", "add baz");

    String lastCommitSha1 = repository.resolveReference("HEAD").getHash();

    // go to first commit of main branch and create branch "test"
    repository.simpleCommand("checkout", firstCommitSha1);
    repository.simpleCommand("checkout", "-b", "test");

    Files.writeString(workdir.resolve("baz.txt"), "baz");
    repository.add().files("baz.txt").run();
    repository.simpleCommand("commit", "-m", "add baz");
    String branchedCommitSha1 = repository.resolveReference("HEAD").getHash();

    // go back to tip of main branch
    repository.simpleCommand("checkout", lastCommitSha1);

    assertThat(repository.hasSameTree(branchedCommitSha1)).isTrue();
  }

  @Test
  public void testHasSameTreeFalse() throws Exception {
    //                         * +(baz.txt, "baz")
    //                         |
    // +(baz.txt("not baz")) * * +(bar.txt, "bar")
    //                        \|
    //                         * +(foo.txt(""))
    repository.simpleCommand("checkout", "-b", defaultBranch);
    Files.writeString(workdir.resolve("foo.txt"), "");
    repository.add().files("foo.txt").run();
    repository.simpleCommand("commit", "-m", "message_a");
    String firstCommitSha1 = repository.resolveReference("HEAD").getHash();

    Files.writeString(workdir.resolve("bar.txt"), "bar");
    repository.add().files("bar.txt").run();
    repository.simpleCommand("commit", "-m", "add bar");

    Files.writeString(workdir.resolve("baz.txt"), "baz");
    repository.add().files("baz.txt").run();
    repository.simpleCommand("commit", "-m", "add baz");

    String lastCommitSha1 = repository.resolveReference("HEAD").getHash();

    // go to first commit of main branch and create branch "test"
    repository.simpleCommand("checkout", firstCommitSha1);
    repository.simpleCommand("checkout", "-b", "test");

    Files.writeString(workdir.resolve("baz.txt"), "not baz");
    repository.add().files("baz.txt").run();
    repository.simpleCommand("commit", "-m", "add baz");
    String branchedCommitSha1 = repository.resolveReference("HEAD").getHash();

    // go back to tip of main branch
    repository.simpleCommand("checkout", lastCommitSha1);

    assertThat(repository.hasSameTree(branchedCommitSha1)).isFalse();
  }

  @Test
  public void testDescribeFirstParent() throws Exception {
    Files.write(workdir.resolve("foo.txt"), "".getBytes(UTF_8));
    repository.add().all().run();
    repository.simpleCommand("commit", "-m", "first");
    repository.branch("foo").run();
    repository.tag("main_tag").withAnnotatedTag("message").run();
    repository.forceCheckout("foo");
    Files.write(workdir.resolve("bar.txt"), "".getBytes(UTF_8));
    repository.add().all().run();
    repository.tag("branch_tag").withAnnotatedTag("message").run();
    repository.simpleCommand("commit", "-m", "branch change");
    repository.forceCheckout(defaultBranch);
    Files.write(workdir.resolve("foo.txt"), "modified".getBytes(UTF_8));
    repository.add().all().run();
    repository.simpleCommand("commit", "-m", "second");
    repository.simpleCommand("merge", "foo");
    GitRevision head = repository.resolveReference("HEAD");
    assertThat(repository.describe(head, false)).isNotEqualTo(repository.describe(head, true));
}

  @Test
  public void testDescribeExactMatch() throws Exception {
    Files.write(workdir.resolve("foo.txt"), "".getBytes(UTF_8));
    repository.add().all().run();
    repository.simpleCommand("commit", "-m", "first");
    String targetSha = repository.resolveReference("HEAD").getHash();
    repository.tag("main_tag").withAnnotatedTag("message").run();

    Files.write(workdir.resolve("bar.txt"), "".getBytes(UTF_8));
    repository.add().all().run();
    repository.simpleCommand("commit", "-m", "second");
    String targetSha2 = repository.resolveReference("HEAD").getHash();
    repository.tag("main_tag2").withAnnotatedTag("message").run();

    repository.branch("foo").run();
    GitRevision head = repository.resolveReference(targetSha);
    assertThat(repository.describeExactMatch(head)).isEqualTo("main_tag");
    assertThat(repository.describeExactMatch(repository.resolveReference(targetSha2)))
        .isEqualTo("main_tag2");
  }

  @Test
  public void testTagPointsAt() throws Exception {
    Files.writeString(workdir.resolve("foo.txt"), "");
    repository.add().all().run();
    repository.simpleCommand("commit", "-m", "first");
    repository.tag("tag_1.0").run();
    repository.tag("tag_1.1").run();
    repository.tag("tag_1.2").run();
    Files.writeString(workdir.resolve("foo.txt"), "modified");
    repository.add().all().run();
    repository.simpleCommand("commit", "-m", "second");
    repository.tag("tag_2.0").run();
    repository.tag("tag_2.1").run();
    repository.tag("tag_2.2").run();
    GitRevision head = repository.resolveReference("HEAD");
    GitRevision prev = repository.resolveReference("HEAD~1");
    assertThat(repository.tagPointsAt(prev)).containsExactly("tag_1.0", "tag_1.1", "tag_1.2");
    assertThat(repository.tagPointsAt(head)).containsExactly("tag_2.0", "tag_2.1", "tag_2.2");
  }

  @Test
  public void testFindRemotePrimaryBranch() throws Exception {
    Files.write(workdir.resolve("foo.txt"), new byte[]{});
    repository.add().files("foo.txt").run();
    repository.simpleCommand("commit", "foo.txt", "-m", "message");
    assertThat(repository.getPrimaryBranch("file://" + repository.getGitDir()))
        .matches("ma.*");
  }

  @Test
  public void testFindRemotePrimaryBranch_specialCharacters() throws Exception {
    repository.simpleCommand("symbolic-ref", "HEAD", "refs/heads/test-branch.1.x");
    Files.write(workdir.resolve("foo.txt"), new byte[] {});
    repository.add().files("foo.txt").run();
    repository.simpleCommand("commit", "foo.txt", "-m", "message");
    assertThat(repository.getPrimaryBranch("file://" + repository.getGitDir()))
        .isEqualTo("test-branch.1.x");
  }

  @Test
  public void testFindRemotePrimaryBranch_noHead() throws Exception {
    Files.write(workdir.resolve("foo.txt"), new byte[]{});
    repository.add().files("foo.txt").run();
    repository.simpleCommand("commit", "foo.txt", "-m", "message");
    repository.simpleCommand("symbolic-ref", "HEAD", "refs/heads/doesnotexist");
    assertThat(repository.getPrimaryBranch("file://" + repository.getGitDir()))
        .matches("ma.*");
  }

  @Test
  public void testGetCurrentBranch() throws Exception {
    repository.simpleCommand("checkout", "-b", "test");
    assertThat(repository.getCurrentBranch()).isEqualTo("test");
  }

  @Test
  public void init_withSha256_setsObjectFormat() throws Exception {
    Path newGitDir = Files.createTempDirectory("newgitdir");
    GitRepository newRepo =
        GitRepository.newBareRepo(
            newGitDir, getGitEnv(), /* verbose= */ true, DEFAULT_TIMEOUT, /* noVerify= */ false);

    newRepo = newRepo.init(GitHashAlgorithm.SHA256);

    String output = newRepo.simpleCommand("config", "extensions.objectformat").getStdout().trim();
    assertThat(output).isEqualTo("sha256");
    GitHashAlgorithm format = newRepo.getRemoteObjectFormat("file://" + newGitDir.toAbsolutePath());
    assertThat(format).isEqualTo(GitHashAlgorithm.SHA256);
  }

  @Test
  public void isInitialized_returnsTrueWhenInitialized() throws Exception {
    Path newGitDir = Files.createTempDirectory("newgitdir");
    GitRepository newRepo =
        GitRepository.newBareRepo(
            newGitDir, getGitEnv(), /* verbose= */ true, DEFAULT_TIMEOUT, /* noVerify= */ false);

    assertThat(newRepo.isInitialized()).isFalse();
    newRepo = newRepo.init(repoFormat);
    assertThat(newRepo.isInitialized()).isTrue();
  }

  @Test
  public void init_withFetchUrl_resolvesFormatAndInitializes() throws Exception {
    Path remoteGitDir = Files.createTempDirectory("remote-git");
    GitRepository remoteRepo =
        GitRepository.newBareRepo(
            remoteGitDir, getGitEnv(), /* verbose= */ true, DEFAULT_TIMEOUT, /* noVerify= */ false);
    Path localGitDir = Files.createTempDirectory("local-git");
    GitRepository localRepo =
        GitRepository.newBareRepo(
            localGitDir, getGitEnv(), /* verbose= */ true, DEFAULT_TIMEOUT, /* noVerify= */ false);

    remoteRepo.init(GitHashAlgorithm.SHA256);
    localRepo.init("file://" + remoteGitDir.toAbsolutePath());
    String localFormat =
        localRepo.simpleCommand("config", "extensions.objectformat").getStdout().trim();

    assertThat(localRepo.isInitialized()).isTrue();
    assertThat(localFormat).isEqualTo("sha256");
  }

  @Test
  public void init_withMismatchingFormat_wipesAndReinitializes() throws Exception {
    Path remoteGitDir = Files.createTempDirectory("remote-git");
    GitRepository remoteRepo =
        GitRepository.newBareRepo(
            remoteGitDir, getGitEnv(), /* verbose= */ true, DEFAULT_TIMEOUT, /* noVerify= */ false);
    Path localGitDir = Files.createTempDirectory("local-git");
    GitRepository localRepo =
        GitRepository.newBareRepo(
            localGitDir, getGitEnv(), /* verbose= */ true, DEFAULT_TIMEOUT, /* noVerify= */ false);

    remoteRepo.init(GitHashAlgorithm.SHA256);
    localRepo.init((GitHashAlgorithm) null);

    String localFormatBefore = "";
    try {
      localFormatBefore =
          localRepo.simpleCommand("config", "extensions.objectformat").getStdout().trim();
    } catch (RepoException e) {
      // extensions.objectformat might not be configured if its default is sha1
    }
    assertThat(localFormatBefore).isNotEqualTo("sha256");

    localRepo.init("file://" + remoteGitDir.toAbsolutePath());
    String localFormatAfter =
        localRepo.simpleCommand("config", "extensions.objectformat").getStdout().trim();

    assertThat(localFormatAfter).isEqualTo("sha256");
  }

  @Test
  public void init_withReftableFormat_createsReftableStorage() throws Exception {
    Path newGitDir = Files.createTempDirectory("reftable-repo");
    GitRepository newRepo =
        GitRepository.newBareRepo(
            newGitDir, getGitEnv(), /* verbose= */ true, DEFAULT_TIMEOUT, /* noVerify= */ false);

    newRepo.init((GitHashAlgorithm) null, GitRefFormat.REFTABLE);

    assertThat(newRepo.isInitialized()).isTrue();
    assertThat(Files.exists(newGitDir.resolve("reftable"))).isTrue();
  }

  @Test
  public void init_withSha256AndReftable_createsSha256ReftableStorage() throws Exception {
    Path newGitDir = Files.createTempDirectory("reftable-sha256-repo");
    GitRepository newRepo =
        GitRepository.newBareRepo(
            newGitDir, getGitEnv(), /* verbose= */ true, DEFAULT_TIMEOUT, /* noVerify= */ false);

    newRepo.init(GitHashAlgorithm.SHA256, GitRefFormat.REFTABLE);

    assertThat(newRepo.isInitialized()).isTrue();
    assertThat(Files.exists(newGitDir.resolve("reftable"))).isTrue();
    String output = newRepo.simpleCommand("config", "extensions.objectformat").getStdout().trim();
    assertThat(output).isEqualTo("sha256");
  }

  @Test
  public void createBareRepo_withReftableFormatOption() throws Exception {
    OptionsBuilder optionsBuilder = new OptionsBuilder();
    optionsBuilder.git.gitRefFormat = GitRefFormat.REFTABLE;
    Path repoDir = Files.createTempDirectory("reftable_options_repo");

    GitRepository repo = optionsBuilder.git.createBareRepo(optionsBuilder.general, repoDir);

    assertThat(repo.isInitialized()).isTrue();
    assertThat(Files.exists(repoDir.resolve("reftable"))).isTrue();
  }

  @Test
  public void init_withExplicitFilesFormat_doesNotCreateReftable() throws Exception {
    Path newGitDir = Files.createTempDirectory("files-repo");
    GitRepository newRepo =
        GitRepository.newBareRepo(
            newGitDir, getGitEnv(), /* verbose= */ true, DEFAULT_TIMEOUT, /* noVerify= */ false);

    newRepo.init(repoFormat, GitRefFormat.FILES);

    assertThat(newRepo.isInitialized()).isTrue();
    assertThat(Files.exists(newGitDir.resolve("reftable"))).isFalse();
    assertThat(Files.exists(newGitDir.resolve("refs"))).isTrue();
  }

  @Test
  public void init_withFetchUrlAndReftable_createsReftableStorage() throws Exception {
    Path newGitDir = Files.createTempDirectory("reftable-fetch-url-repo");
    GitRepository newRepo =
        GitRepository.newBareRepo(
            newGitDir, getGitEnv(), /* verbose= */ true, DEFAULT_TIMEOUT, /* noVerify= */ false);

    newRepo.init("https://example.com/repo.git", GitRefFormat.REFTABLE);

    assertThat(newRepo.isInitialized()).isTrue();
    assertThat(Files.exists(newGitDir.resolve("reftable"))).isTrue();
  }

  @Test
  public void init_switchesFromFilesToReftableAndInvalidatesCache() throws Exception {
    Path newGitDir = Files.createTempDirectory("switch-repo");
    GitRepository newRepo =
        GitRepository.newBareRepo(
            newGitDir, getGitEnv(), /* verbose= */ true, DEFAULT_TIMEOUT, /* noVerify= */ false);

    newRepo.init((GitHashAlgorithm) null, GitRefFormat.FILES);

    assertThat(newRepo.isReftable()).isFalse();
    assertThat(Files.exists(newGitDir.resolve("refs"))).isTrue();

    newRepo.init("https://example.com/repo.git", GitRefFormat.REFTABLE);

    assertThat(newRepo.isReftable()).isTrue();
    assertThat(Files.exists(newGitDir.resolve("reftable"))).isTrue();
  }

  @Test
  public void init_switchesFromReftableToFilesAndInvalidatesCache() throws Exception {
    Path newGitDir = Files.createTempDirectory("switch-back-repo");
    GitRepository newRepo =
        GitRepository.newBareRepo(
            newGitDir, getGitEnv(), /* verbose= */ true, DEFAULT_TIMEOUT, /* noVerify= */ false);

    newRepo.init((GitHashAlgorithm) null, GitRefFormat.REFTABLE);

    assertThat(newRepo.isReftable()).isTrue();

    newRepo.init("https://example.com/repo.git", GitRefFormat.FILES);

    assertThat(newRepo.isReftable()).isFalse();
    assertThat(Files.exists(newGitDir.resolve("refs"))).isTrue();
    assertThat(Files.exists(newGitDir.resolve("reftable"))).isFalse();
  }

  @Test
  public void gitFetchOptions_defaults() {
    GitFetchOptions defaults = GitFetchOptions.DEFAULT;
    assertThat(defaults.prune()).isFalse();
    assertThat(defaults.force()).isFalse();
    assertThat(defaults.partialFetch()).isFalse();
    assertThat(defaults.depth()).isEmpty();
    assertThat(defaults.tags()).isFalse();
    assertThat(defaults.recurseSubmodules()).isTrue();
    assertThat(GitFetchOptions.builder().build()).isEqualTo(defaults);
  }

  @Test
  public void gitFetchOptions_builderAndToBuilder() {
    GitFetchOptions options =
        GitFetchOptions.builder()
            .setPrune(true)
            .setForce(true)
            .setPartialFetch(true)
            .setDepth(5)
            .setTags(true)
            .setRecurseSubmodules(false)
            .build();
    assertThat(options.prune()).isTrue();
    assertThat(options.force()).isTrue();
    assertThat(options.partialFetch()).isTrue();
    assertThat(options.depth()).hasValue(5);
    assertThat(options.tags()).isTrue();
    assertThat(options.recurseSubmodules()).isFalse();

    GitFetchOptions modified =
        options.toBuilder().setDepth(Optional.empty()).setRecurseSubmodules(true).build();
    assertThat(modified.prune()).isTrue();
    assertThat(modified.force()).isTrue();
    assertThat(modified.partialFetch()).isTrue();
    assertThat(modified.depth()).isEmpty();
    assertThat(modified.tags()).isTrue();
    assertThat(modified.recurseSubmodules()).isTrue();
  }

  @Test
  public void gitFetchOptions_nullDepthThrowsNpe() {
    assertThrows(
        NullPointerException.class,
        () -> new GitFetchOptions(false, false, false, null, false, true));
    assertThrows(
        NullPointerException.class,
        () -> GitFetchOptions.builder().setDepth((Optional<Integer>) null).build());
  }

  @Test
  public void fetch_withGitFetchOptionsRecurseSubmodulesFalse_passesNoRecurseSubmodulesFlag()
      throws Exception {
    List<ImmutableList<String>> gitCommands = new ArrayList<>();
    GitRepository dest =
        new GitRepository(
            Files.createTempDirectory("destDir"),
            /* workTree= */ null,
            /* verbose= */ true,
            getGitEnv(),
            DEFAULT_TIMEOUT,
            /* noVerify= */ false,
            /* pushOptionsValidator= */ new GitRepository.PushOptionsValidator(Optional.empty()),
            /* gitRepositoryHook= */ null) {
          @Override
          protected CommandOutputWithStatus gitAllowNonZeroExit(
              byte[] stdin, Iterable<String> params, Duration defaultTimeout, int maxLogLines)
              throws RepoException {
            gitCommands.add(ImmutableList.copyOf(params));
            return super.gitAllowNonZeroExit(stdin, params, defaultTimeout, maxLogLines);
          }
        }.init(repoFormat);

    Files.write(workdir.resolve("foo.txt"), "aaa".getBytes(UTF_8));
    repository.add().files("foo.txt").run();
    repository.simpleCommand("commit", "foo.txt", "-m", "message 1");

    FetchResult result =
        dest.fetch(
            "file://" + repository.getGitDir(),
            ImmutableList.of("refs/heads/*:refs/heads/*"),
            GitFetchOptions.builder()
                .setPrune(true)
                .setForce(true)
                .setRecurseSubmodules(false)
                .build());

    assertThat(result.getInserted().keySet()).containsExactly("refs/heads/" + defaultBranch);
    assertThat(gitCommands.stream().anyMatch(cmd -> cmd.contains("--no-recurse-submodules")))
        .isTrue();
  }

  private record TestCredHarness(
      Path credentialsFile,
      String expectedHelper,
      Path recordedHelper,
      Path recordedFollowRedirects,
      Path recordedPassword,
      Map<String, String> env,
      GitEnvironment gitEnv) {}

  private TestCredHarness createTestCredHarness() throws Exception {
    Path credentialsFile = Files.createTempFile("credentials", "test");
    Files.writeString(credentialsFile, "https://user:secret@example.com");
    String expectedHelper = "store --file=" + credentialsFile;

    Path remoteGitDir = Files.createTempDirectory("remote-sha256-git");
    GitRepository remoteRepo =
        GitRepository.newBareRepo(
            remoteGitDir, getGitEnv(), /* verbose= */ true, DEFAULT_TIMEOUT, /* noVerify= */ false);
    remoteRepo.init(GitHashAlgorithm.SHA256);

    Path binDir = Files.createTempDirectory("git-remote-bin");
    Path recordedHelper = Files.createTempFile("recorded-helper", ".txt");
    Path recordedFollowRedirects = Files.createTempFile("recorded-redirects", ".txt");
    Path recordedPassword = Files.createTempFile("recorded-password", ".txt");
    Path helperScript = binDir.resolve("git-remote-testcred");
    Files.writeString(
        helperScript,
        "#!/bin/sh\n"
            + "git config --get credential.helper > \""
            + recordedHelper
            + "\"\n"
            + "git config --get http.followRedirects > \""
            + recordedFollowRedirects
            + "\"\n"
            + "printf 'protocol=https\\nhost=example.com\\n\\n'"
            + " | git credential fill | sed -n 's/^password=//p' > \""
            + recordedPassword
            + "\"\n"
            + "exec git-remote-ext \"$1\" \"git %s "
            + remoteGitDir.toAbsolutePath()
            + "\"\n");
    helperScript.toFile().setExecutable(true);

    Map<String, String> env = new HashMap<>(getGitEnv().getEnvironment());
    env.put("PATH", binDir + ":" + env.getOrDefault("PATH", ""));
    return new TestCredHarness(
        credentialsFile,
        expectedHelper,
        recordedHelper,
        recordedFollowRedirects,
        recordedPassword,
        env,
        new GitEnvironment(env));
  }

  @Test
  public void initRepo_withCredentialHelperStoreFile_configuresCredentialsBeforeRemoteFormatCheck()
      throws Exception {
    TestCredHarness harness = createTestCredHarness();

    OptionsBuilder optionsBuilder = new OptionsBuilder();
    optionsBuilder.setEnvironment(harness.env());
    optionsBuilder.git.credentialHelperStorePath = harness.credentialsFile().toString();
    optionsBuilder.git.httpFollowRedirects = "initial";

    Path localGitDir = Files.createTempDirectory("local-cred-git");
    Path detachedWorkTree = Files.createTempDirectory("detached-worktree");
    GitRepository localRepo =
        GitRepository.newBareRepo(
                localGitDir,
                harness.gitEnv(),
                /* verbose= */ true,
                DEFAULT_TIMEOUT,
                /* noVerify= */ false)
            .withWorkTree(detachedWorkTree);

    // Pre-initialize with SHA-1 so initRepo has to probe the SHA-256 remote, wipe, and re-init.
    localRepo.init(GitHashAlgorithm.SHA1);
    optionsBuilder.git.initRepo(localRepo, "testcred::https://example.com/repo.git");

    assertThat(Files.readString(harness.recordedHelper()).trim())
        .isEqualTo(harness.expectedHelper());
    assertThat(Files.readString(harness.recordedFollowRedirects()).trim()).isEqualTo("initial");
    assertThat(Files.readString(harness.recordedPassword()).trim()).isEqualTo("secret");
    // Even after wiping and re-initializing for SHA-256, credential.helper and http.followRedirects
    // remain configured.
    assertThat(localRepo.simpleCommand("config", "extensions.objectformat").getStdout().trim())
        .isEqualTo("sha256");
    assertThat(localRepo.simpleCommand("config", "--local", "credential.helper").getStdout().trim())
        .isEqualTo(harness.expectedHelper());
    assertThat(
            localRepo.simpleCommand("config", "--local", "http.followRedirects").getStdout().trim())
        .isEqualTo("initial");
    assertThat(localRepo.simpleCommand("config", "--local", "fetch.prune").getStdout().trim())
        .isEqualTo("false");
  }

  @Test
  public void getRemoteObjectFormat_uninitializedRepoWithDetachedWorkTree_passesConfigFlags()
      throws Exception {
    TestCredHarness harness = createTestCredHarness();

    Path localGitDir = Files.createTempDirectory("local-uninit-cred-git");
    Path detachedWorkTree = Files.createTempDirectory("detached-worktree");
    GitRepository localRepo =
        GitRepository.newBareRepo(
                localGitDir,
                harness.gitEnv(),
                /* verbose= */ true,
                DEFAULT_TIMEOUT,
                /* noVerify= */ false)
            .withCredentialHelper(harness.expectedHelper())
            .withHttpFollowRedirectsOption("always")
            .withWorkTree(detachedWorkTree);

    assertThat(localRepo.isInitialized()).isFalse();

    GitHashAlgorithm format =
        localRepo.getRemoteObjectFormat("testcred::https://example.com/repo.git");
    assertThat(format).isEqualTo(GitHashAlgorithm.SHA256);
    assertThat(Files.readString(harness.recordedHelper()).trim())
        .isEqualTo(harness.expectedHelper());
    assertThat(Files.readString(harness.recordedFollowRedirects()).trim()).isEqualTo("always");
    assertThat(Files.readString(harness.recordedPassword()).trim()).isEqualTo("secret");

    // Initializing the repo afterwards preserves both options across SHA-256 and reftable init.
    localRepo.init("testcred::https://example.com/repo.git", GitRefFormat.REFTABLE);
    assertThat(localRepo.isInitialized()).isTrue();
    assertThat(localRepo.isReftable()).isTrue();
    assertThat(localRepo.simpleCommand("config", "extensions.objectformat").getStdout().trim())
        .isEqualTo("sha256");
    assertThat(localRepo.simpleCommand("config", "--local", "credential.helper").getStdout().trim())
        .isEqualTo(harness.expectedHelper());
    assertThat(
            localRepo.simpleCommand("config", "--local", "http.followRedirects").getStdout().trim())
        .isEqualTo("always");
  }

  @Test
  public void getRemoteObjectFormat_invalidUrl_throwsRepoException() throws Exception {
    Path localGitDir = Files.createTempDirectory("local-invalid-url-git");
    GitRepository localRepo =
        GitRepository.newBareRepo(
            localGitDir, getGitEnv(), /* verbose= */ true, DEFAULT_TIMEOUT, /* noVerify= */ false);

    RepoException httpThrown =
        assertThrows(
            RepoException.class,
            () -> localRepo.getRemoteObjectFormat("http://example.com/repo.git"));
    assertThat(httpThrown).hasMessageThat().contains("Invalid url: http://example.com/repo.git");

    RepoException dashThrown =
        assertThrows(
            RepoException.class, () -> localRepo.getRemoteObjectFormat("--upload-pack=evil"));
    assertThat(dashThrown).hasMessageThat().contains("URL '--upload-pack=evil' is not valid");
  }

  @Test
  public void initRepo_withNoCredentialHelperStore_stillSetsHttpFollowRedirectsAndFetchPrune()
      throws Exception {
    OptionsBuilder optionsBuilder = new OptionsBuilder();
    optionsBuilder.git.noCredentialHelperStore = true;
    optionsBuilder.git.httpFollowRedirects = "initial";

    Path localGitDir = Files.createTempDirectory("local-nocred-git");
    GitRepository localRepo =
        GitRepository.newBareRepo(
            localGitDir, getGitEnv(), /* verbose= */ true, DEFAULT_TIMEOUT, /* noVerify= */ false);

    optionsBuilder.git.initRepo(localRepo, /* fetchUrl= */ null);

    assertThat(
            localRepo.simpleCommand("config", "--local", "http.followRedirects").getStdout().trim())
        .isEqualTo("initial");
    assertThat(localRepo.simpleCommand("config", "--local", "fetch.prune").getStdout().trim())
        .isEqualTo("false");
  }

  private GitRepository mockRepository(Path gitDir, Path workTree) throws RepoException {
    GitRepository repository =
        GitRepository.newBareRepo(
                gitDir, getGitEnv(), /* verbose= */ true, DEFAULT_TIMEOUT, /* noVerify= */ false)
            .withWorkTree(workTree);
    return repository.init(repoFormat);
  }

  private void setUpForTagTest(String tagMsg)
      throws Exception {
    Files.write(workdir.resolve("foo.txt"), new byte[]{});
    repository.add().files("foo.txt").run();
    repository.simpleCommand("commit", "-m", "message_1");
    if (tagMsg != null) {
      repository.tag(TEST_TAG_NAME).withAnnotatedTag(tagMsg).run();
    } else {
      repository.tag(TEST_TAG_NAME).run();
    }
  }
}
