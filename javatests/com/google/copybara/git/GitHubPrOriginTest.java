/*
 * Copyright (C) 2017 Google LLC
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

import static com.google.common.truth.Truth.assertThat;
import static com.google.copybara.git.GitHubPrOrigin.GITHUB_BASE_BRANCH;
import static com.google.copybara.git.GitHubPrOrigin.GITHUB_BASE_BRANCH_SHA1;
import static com.google.copybara.git.GitHubPrOrigin.GITHUB_PR_ASSIGNEE;
import static com.google.copybara.git.GitHubPrOrigin.GITHUB_PR_BODY;
import static com.google.copybara.git.GitHubPrOrigin.GITHUB_PR_HEAD_SHA;
import static com.google.copybara.git.GitHubPrOrigin.GITHUB_PR_NUMBER_LABEL;
import static com.google.copybara.git.GitHubPrOrigin.GITHUB_PR_TITLE;
import static com.google.copybara.git.GitHubPrOrigin.GITHUB_PR_URL;
import static com.google.copybara.git.GitHubPrOrigin.GITHUB_PR_USER;
import static com.google.copybara.git.GitHubPrOrigin.GITHUB_PR_USE_MERGE;
import static com.google.copybara.testing.git.GitTestUtil.getGitEnv;
import static com.google.copybara.testing.git.GitTestUtil.mockResponse;
import static com.google.copybara.testing.git.GitTestUtil.mockResponseAndValidateRequest;
import static com.google.copybara.util.CommandRunner.DEFAULT_TIMEOUT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.google.api.client.http.LowLevelHttpRequest;
import com.google.api.client.json.gson.GsonFactory;
import com.google.common.base.Joiner;
import com.google.common.base.Strings;
import com.google.common.collect.HashMultimap;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.common.collect.Multimap;
import com.google.copybara.Origin.Baseline;
import com.google.copybara.Origin.Reader;
import com.google.copybara.Origin.Reader.ChangesResponse;
import com.google.copybara.Workflow;
import com.google.copybara.approval.ApprovalsProvider.ApprovalsResult;
import com.google.copybara.approval.ChangeWithApprovals;
import com.google.copybara.approval.StatementPredicate;
import com.google.copybara.approval.UserPredicate;
import com.google.copybara.authoring.Author;
import com.google.copybara.authoring.Authoring;
import com.google.copybara.authoring.Authoring.AuthoringMappingMode;
import com.google.copybara.config.MapConfigFile;
import com.google.copybara.exception.CannotResolveRevisionException;
import com.google.copybara.exception.EmptyChangeException;
import com.google.copybara.exception.MissingPreconditionException;
import com.google.copybara.exception.RepoException;
import com.google.copybara.exception.ValidationException;
import com.google.copybara.git.GitCredential.UserPassword;
import com.google.copybara.git.github.util.GitHubUtil;
import com.google.copybara.revision.Change;
import com.google.copybara.testing.FileSubjects;
import com.google.copybara.testing.OptionsBuilder;
import com.google.copybara.testing.SkylarkTestExecutor;
import com.google.copybara.testing.git.GitTestUtil;
import com.google.copybara.testing.git.GitTestUtil.CompleteRefValidator;
import com.google.copybara.testing.git.GitTestUtil.MockRequestAssertion;
import com.google.copybara.util.Glob;
import com.google.copybara.util.console.testing.TestingConsole;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

@RunWith(JUnit4.class)
public class GitHubPrOriginTest {

  private Path repoGitDir;
  private OptionsBuilder options;
  private TestingConsole console;
  private SkylarkTestExecutor skylark;
  private static final String sha = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

  private final Authoring authoring = new Authoring(new Author("foo", "default@example.com"),
      AuthoringMappingMode.PASS_THRU, ImmutableSet.of());

  private Path workdir;
  private GitTestUtil gitUtil;

  @Before
  public void setup() throws Exception {
    repoGitDir = Files.createTempDirectory("GitHubPrDestinationTest-repoGitDir");
    workdir = Files.createTempDirectory("workdir");

    git("init", "--bare", repoGitDir.toString());
    console = new TestingConsole();
    options = new OptionsBuilder()
        .setConsole(console)
        .setOutputRootToTmpDir();
    gitUtil = new GitTestUtil(options);
    gitUtil.mockRemoteGitRepos(new CompleteRefValidator());

    Path credentialsFile = Files.createTempFile("credentials", "test");
    Files.write(credentialsFile, "https://user:SECRET@github.com".getBytes(UTF_8));
    options.git.credentialHelperStorePath = credentialsFile.toString();

    skylark = new SkylarkTestExecutor(options);
  }

  private String git(String... argv) throws RepoException {
    return repo()
        .git(repoGitDir, argv)
        .getStdout();
  }

  private GitRepository repo() {
    return repoForPath(repoGitDir);
  }

  private GitRepository repoForPath(Path path) {
    return GitRepository
        .newBareRepo(path, getGitEnv(), /*verbose=*/true, DEFAULT_TIMEOUT, /*noVerify*/ false);
  }

  @Test
  public void testNoCommandLineReference() throws Exception {
    ValidationException thrown =
        assertThrows(
            ValidationException.class,
            () ->
                githubPrOrigin(
                        "url = 'https://github.com/google/example'",
                        "required_labels = ['foo: yes', 'bar: yes']")
                    .resolve(null));
    assertThat(thrown).hasMessageThat().contains("A pull request reference is expected");
  }

  @Test
  public void testGitResolvePullRequest() throws Exception {
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrNumber(123)
        .addLabels("foo: yes", "bar: yes")
        .mock();
    checkResolve(
        githubPrOrigin(
            "url = 'https://github.com/google/example'",
            "required_labels = ['foo: yes', 'bar: yes']"),
        "https://github.com/google/example/pull/123",
        123);
  }

  @Test
  public void testGitResolveWithGitDescribe() throws Exception {
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrNumber(123)
        .addLabels("foo: yes", "bar: yes")
        .mock();
    GitRepository remote = gitUtil.mockRemoteRepo("github.com/google/example");
    addFiles(
        remote,
        "first change",
        ImmutableMap.<String, String>builder().put(123 + ".txt", "").buildOrThrow());
    String sha1 = remote.parseRef("HEAD");
    remote.simpleCommand("update-ref", GitHubUtil.asHeadRef(123), sha1);

    remote.simpleCommand("tag", "-m", "This is a tag", "1.0");

    GitRevision rev = githubPrOrigin(
        "url = 'https://github.com/google/example'",
        "required_labels = ['foo: yes', 'bar: yes']")
        .resolve("https://github.com/google/example/pull/123");

    assertThat(rev.associatedLabels().get("GIT_DESCRIBE_REQUESTED_VERSION")).containsExactly("1.0");
  }

  @Test
  public void testGitResolvePullRequestNumber() throws Exception {
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrNumber(123)
        .addLabels("foo: yes", "bar: yes")
        .mock();
    checkResolve(
        githubPrOrigin(
            "url = 'https://github.com/google/example'",
            "required_labels = ['foo: yes', 'bar: yes']"),
        "123",
        123);
  }

  @Test
  public void testEmptyUrl() {
    skylark.evalFails("git.github_pr_origin( url = '')", "Invalid empty field 'url'");
  }

  @Test
  public void testGitResolvePullRequestRawRef() throws Exception {
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrNumber(123)
        .addLabels("foo: yes", "bar: yes")
        .mock();
    checkResolve(
        githubPrOrigin(
            "url = 'https://github.com/google/example'",
            "required_labels = ['foo: yes', 'bar: yes']"),
        "refs/pull/123/head",
        123);
  }

  @Test
  public void testGitResolveSha1() throws Exception {
    MockPullRequest.create(gitUtil).setState("open").setPrNumber(123).mock();

    GitHubPrOrigin origin = githubPrOrigin(
        "url = 'https://github.com/google/example'");
    checkResolve(origin, "refs/pull/123/head", 123);

    // Test that we can resolve SHA-1 as long as they were fetched by the PR + base branch fetch.
    String sha1 = gitUtil.mockRemoteRepo("github.com/google/example").parseRef("HEAD");
    GitRevision rev = origin.resolveLastRev(sha1 + " not important review data");

    assertThat(rev.getHash()).isEqualTo(sha1);
  }

  @Test
  public void testGitResolveNoLabelsRequired() throws Exception {
    MockPullRequest.create(gitUtil).setState("open").setPrNumber(125).addLabels("bar: yes").mock();
    checkResolve(
        githubPrOrigin("url = 'https://github.com/google/example'", "required_labels = []"),
        "125",
        125);

    MockPullRequest.create(gitUtil).setState("open").setPrNumber(126).mock();

    checkResolve(
        githubPrOrigin("url = 'https://github.com/google/example'", "required_labels = []"),
        "126",
        126);
  }

  @Test
  public void testGitResolveRequiredLabelsNotFound() throws Exception {
    MockPullRequest.create(gitUtil).setState("open").setPrNumber(125).addLabels("bar: yes").mock();
    MissingPreconditionException thrown =
        assertThrows(
            MissingPreconditionException.class,
            () ->
                checkResolve(
                    githubPrOrigin(
                        "url = 'https://github.com/google/example'",
                        "required_labels = ['foo: yes', 'bar: yes']"),
                    "125",
                    125));
    assertThat(thrown)
        .hasMessageThat()
        .contains("Missing labels: [foo: yes] - Cannot migrate http://github.com/google/example/pull/125");
  }

  @Test
  public void gitResolveRequiredStatusContextNamesFail() throws Exception {
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrNumber(125)
        .addLabels("bar: yes")
        .addCommitStatus("foo/one", "success")
        .addCommitStatus("foo/two", "failure")
        .mock();

    MissingPreconditionException thrown =
        assertThrows(
            MissingPreconditionException.class,
            () ->
                checkResolve(
                    githubPrOrigin(
                        "url = 'https://github.com/google/example'",
                        "required_status_context_names = ['foo/one', 'foo/two']"),
                    sha,
                    125));

    assertThat(thrown)
        .hasMessageThat()
        .contains(
            "Missing statuses: [foo/two] - Cannot migrate https://github.com/google/example/pull/125");
  }

  @Test
  public void gitResolveRequiredCheckRunsFail() throws Exception {
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrNumber(125)
        .addLabels("bar: yes")
        .addCheckRun("foo/one", "success")
        .addCheckRun("foo/two", "failure")
        .mock();

    MissingPreconditionException thrown =
        assertThrows(
            MissingPreconditionException.class,
            () ->
                checkResolve(
                    githubPrOrigin(
                        "url = 'https://github.com/google/example'",
                        "required_check_runs = ['foo/one', 'foo/two']"),
                    sha,
                    125));

    assertThat(thrown)
        .hasMessageThat()
        .contains(
            "Missing checks: [foo/two] - Cannot migrate https://github.com/google/example/pull/125");
    assertThat(thrown.getRefs()).containsExactly(sha, "125");
  }

  @Test
  public void gitResolveRequiredCheckRunsWithSpecialCharacters() throws Exception {
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrNumber(125)
        .addLabels("bar: yes")
        .addCheckRun("All Blocking Tests (fork)", "success")
        .mock();

    checkResolve(
        githubPrOrigin(
            "url = 'https://github.com/google/example'",
            "required_check_runs = ['All Blocking Tests (fork)']"),
        sha,
        125);
  }

  @Test
  public void gitResolveRequiredCheckRunsNotFoundOpenPR() throws Exception {
    MockPullRequest.create(gitUtil)
        .setState("closed")
        .setPrNumber(125)
        .addLabels("bar: yes")
        .mock();

    MissingPreconditionException thrown =
        assertThrows(
            MissingPreconditionException.class,
            () ->
                checkResolve(
                    githubPrOrigin(
                        "url = 'https://github.com/google/example'",
                        "required_check_runs = ['foo/one', 'foo/two']"),
                    sha,
                    125));

    assertThat(thrown)
        .hasMessageThat()
        .contains("Could not find a pr with OPEN state and head being equal to sha " + sha);
    assertThat(thrown.getRefs()).containsExactly(sha, "125");
  }

  @Test
  public void gitResolveRequiredStatusContextNamesFail_forceMigrate() throws Exception {
    options.githubPrOrigin.forceImport = true;
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrNumber(125)
        .addLabels("bar: yes")
        .addCommitStatus("foo/one", "success")
        .addCommitStatus("foo/two", "failure")
        .mock();

    checkResolve(
        githubPrOrigin(
            "url = 'https://github.com/google/example'",
            "required_status_context_names = ['foo/one', 'foo/two']"),
        sha,
        125);
  }

  @Test
  public void gitResolveRequiredCheckRunsFail_forceMigrate() throws Exception {
    options.githubPrOrigin.forceImport = true;
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrNumber(125)
        .addLabels("bar: yes")
        .addCheckRun("foo/one", "success")
        .addCheckRun("foo/two", "failure")
        .mock();

    checkResolve(
        githubPrOrigin(
            "url = 'https://github.com/google/example'",
            "required_check_runs = ['foo/one', 'foo/two']"),
        sha,
        125);
  }

  @Test
  public void gitResolveRequiredStatusContextNamesPass() throws Exception {
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrNumber(125)
        .addLabels("bar: yes")
        .addCommitStatus("foo/one", "success")
        .addCommitStatus("foo/two", "success")
        .mock();

    checkResolve(
        githubPrOrigin(
            "url = 'https://github.com/google/example'",
            "required_status_context_names = ['foo/one', 'foo/two']"),
        sha,
        125);
  }

  @Test
  public void gitResolveRequiredStatusContextNamesPass_prNumber() throws Exception {
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrNumber(125)
        .addLabels("bar: yes")
        .addCommitStatus("foo/one", "success")
        .addCommitStatus("foo/two", "success")
        .mock();

    checkResolve(
        githubPrOrigin(
            "url = 'https://github.com/google/example'",
            "required_status_context_names = ['foo/one', 'foo/two']"),
        "125",
        125);
  }

  @Test
  public void gitResolveRequiredCheckRunsPass() throws Exception {
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrNumber(125)
        .addLabels("bar: yes")
        .addCheckRun("foo/one", "success")
        .addCheckRun("foo/two", "success")
        .mock();

    checkResolve(
        githubPrOrigin(
            "url = 'https://github.com/google/example'",
            "required_check_runs = ['foo/one', 'foo/two']"),
        sha,
        125);
  }

  @Test
  public void resolve_hasAllRequiredCheckRunsPassing_graphqlReturnsPassingChecks()
      throws Exception {
    options.general.setTemporaryFeaturesForTest(
        ImmutableMap.of("use_graphql_api_for_check_runs", "true"));
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrNumber(125)
        .addLabels("bar: yes")
        .addCheckRun("foo/one", "success")
        .addCheckRun("foo/two", "success")
        .mock();

    checkResolve(
        githubPrOrigin(
            "url = 'https://github.com/google/example'",
            "required_check_runs = ['foo/one', 'foo/two']"),
        sha,
        125);

    verify(gitUtil.httpTransport(), times(1))
        .buildRequest("POST", "https://api.github.com/graphql");
    verify(gitUtil.httpTransport(), never()).buildRequest(eq("GET"), contains("/check-runs"));
  }

  @Test
  public void resolve_hasAllRequiredCheckRunsFailing_graphqlReturnsFailingChecks()
      throws Exception {
    options.general.setTemporaryFeaturesForTest(
        ImmutableMap.of("use_graphql_api_for_check_runs", "true"));
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrNumber(125)
        .addLabels("bar: yes")
        .addCheckRun("foo/one", "success")
        .addCheckRun("foo/two", "failure")
        .mock();

    MissingPreconditionException thrown =
        assertThrows(
            MissingPreconditionException.class,
            () ->
                checkResolve(
                    githubPrOrigin(
                        "url = 'https://github.com/google/example'",
                        "required_check_runs = ['foo/one', 'foo/two']"),
                    sha,
                    125));

    assertThat(thrown)
        .hasMessageThat()
        .contains(
            "Missing checks: [foo/two] - Cannot migrate https://github.com/google/example/pull/125");
    assertThat(thrown.getRefs()).containsExactly(sha, "125");
    verify(gitUtil.httpTransport(), times(1))
        .buildRequest("POST", "https://api.github.com/graphql");
    verify(gitUtil.httpTransport(), never()).buildRequest(eq("GET"), contains("/check-runs"));
  }

  @Test
  public void testGitResolve_thresholdExceeded_requiredCheckRunsPass() throws Exception {
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrNumber(125)
        .addLabels("bar: yes")
        .addCheckRun("foo/one", "success")
        .addCheckRun("foo/two", "success")
        .addCheckRun("foo/three", "success")
        .addCheckRun("foo/four", "success")
        .addCheckRun("foo/five", "success")
        .addCheckRun("foo/six", "success")
        .mock();

    checkResolve(
        githubPrOrigin(
            "url = 'https://github.com/google/example'",
            "required_check_runs = "
                + "['foo/one', 'foo/two', 'foo/three', 'foo/four', 'foo/five', 'foo/six']"),
        sha,
        125);

    verify(gitUtil.httpTransport(), times(1))
        .buildRequest(
            "GET",
            "https://api.github.com/repos/google/example/commits/"
                + sha
                + "/check-runs?per_page=100");
  }

  @Test
  public void testGitResolve_thresholdExceeded_requiredCheckRunsFail() throws Exception {
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrNumber(125)
        .addLabels("bar: yes")
        .addCheckRun("foo/one", "success")
        .addCheckRun("foo/two", "success")
        .addCheckRun("foo/three", "success")
        .addCheckRun("foo/four", "success")
        .addCheckRun("foo/five", "success")
        .addCheckRun("foo/six", "failure")
        .mock();

    GitHubPrOrigin origin =
        githubPrOrigin(
            "url = 'https://github.com/google/example'",
            "required_check_runs = ['foo/one', 'foo/two', 'foo/three', 'foo/four',"
                + " 'foo/five', 'foo/six']");
    MissingPreconditionException thrown =
        assertThrows(MissingPreconditionException.class, () -> checkResolve(origin, sha, 125));

    assertThat(thrown)
        .hasMessageThat()
        .contains(
            "Missing checks: [foo/six] - Cannot migrate https://github.com/google/example/pull/125");
    assertThat(thrown.getRefs()).containsExactly(sha, "125");
  }

  @Test
  public void testGitResolve_requiredCheckRuns_warnsOnAmbiguity() throws Exception {
    MockPullRequest.create(gitUtil).setState("open").setPrNumber(125).addLabels("bar: yes").mock();
    JsonObject response = new JsonObject();
    JsonArray testStatuses = new JsonArray();
    JsonObject status1 = new JsonObject();
    status1.addProperty("name", "foo/warn");
    status1.addProperty("conclusion", "success");
    testStatuses.add(status1);
    JsonObject status2 = new JsonObject();
    status2.addProperty("name", "foo/warn");
    status2.addProperty("conclusion", "success");
    testStatuses.add(status2);
    response.add("check_runs", testStatuses);
    gitUtil.mockApi(
        "GET",
        "https://api.github.com/repos/google/example/commits/" + sha + "/check-runs?per_page=100",
        mockResponse(response.toString()));
    gitUtil.mockApi(
        "GET",
        "https://api.github.com/repos/google/example/commits/"
            + sha
            + "/check-runs?per_page=100&check_name=foo/warn",
        mockResponse(response.toString()));

    checkResolve(
        githubPrOrigin(
            "url = 'https://github.com/google/example'", "required_check_runs = ['foo/warn']"),
        sha,
        125);

    assertThat(
            console.getMessages().stream()
                .anyMatch(
                    message ->
                        message.getText().contains("Matching check run with name 'foo/warn' seen 2")
                            && message
                                .getText()
                                .contains(
                                    "Consider using a more specific name to avoid ambiguity")))
        .isTrue();
    verify(gitUtil.httpTransport(), times(1))
        .buildRequest(
            "GET",
            "https://api.github.com/repos/google/example/commits/"
                + sha
                + "/check-runs?per_page=100&check_name=foo/warn");
  }

  @Test
  public void testGitResolveRequiredLabelsNotFound_forceMigrate() throws Exception {
    options.githubPrOrigin.forceImport = true;
    MockPullRequest.create(gitUtil).setState("open").setPrNumber(125).addLabels("bar: yes").mock();
    checkResolve(
        githubPrOrigin(
            "url = 'https://github.com/google/example'",
            "required_labels = ['foo: yes', 'bar: yes']"),
        "125",
        125);
  }

  @Test
  public void testLimitByBranch() throws Exception {
    // This should work since it returns a PR for main.
    MockPullRequest.create(gitUtil).setState("open").setPrNumber(125).addLabels("bar: yes").mock();
    checkResolve(
        githubPrOrigin("url = 'https://github.com/google/example'", "branch = 'main'"),
        "125",
        125);

    MockPullRequest.create(gitUtil).setState("open").setPrNumber(126).addLabels("bar: yes").mock();
    MissingPreconditionException e =
        assertThrows(
            MissingPreconditionException.class,
            () ->
                checkResolve(
                    githubPrOrigin("url = 'https://github.com/google/example'", "branch = 'other'"),
                    "126",
                    126));
    assertThat(e)
        .hasMessageThat()
        .contains(
            "Invalid base branch: main, but expected other. Cannot migrate"
                + " http://github.com/google/example/pull/126");
    assertThat(e.getRefs()).containsExactly(sha, "126");
  }

  @Test
  public void testGitResolveRequiredLabelsRetried() throws Exception {
    MockPullRequest.create(gitUtil)
        .setPrNumber(125)
        .setState("open")
        .setPrimaryBranch("main")
        .addLabels(1, "foo: yes")
        .addLabels(2, "foo: yes", "bar: yes")
        .mock();

    checkResolve(
        githubPrOrigin(
            "url = 'https://github.com/google/example'",
            "required_labels = ['foo: yes', 'bar: yes']",
            "retryable_labels = ['foo: yes', 'bar: yes']"),
        "125",
        125);

    verify(gitUtil.httpTransport(), times(3))
        .buildRequest("GET", "https://api.github.com/repos/google/example/issues/125");
  }

  @Test
  public void testGitResolveRequiredLabelsNotRetryable() throws Exception {
    MockPullRequest.create(gitUtil).setState("open").setPrNumber(125).mock();
    MissingPreconditionException thrown =
        assertThrows(
            MissingPreconditionException.class,
            () ->
                checkResolve(
                    githubPrOrigin(
                        "url = 'https://github.com/google/example'",
                        "required_labels = ['foo: yes']"),
                    "125",
                    125));
    assertThat(thrown)
        .hasMessageThat()
        .contains("Missing labels: [foo: yes] - Cannot migrate http://github.com/google/example/pull/125");
    assertThat(thrown.getRefs()).containsExactly(sha, "125");
  }

  @Test
  public void testAlreadyClosed_default() throws Exception {
    MockPullRequest.create(gitUtil)
        .setState("closed")
        .setPrNumber(125)
        .addLabels("foo: yes")
        .mock();
    EmptyChangeException thrown =
        assertThrows(
            EmptyChangeException.class,
            () ->
                checkResolve(
                    githubPrOrigin("url = 'https://github.com/google/example'"), "125", 125));
    assertThat(thrown).hasMessageThat().contains("Pull Request 125 is closed");
  }

  @Test
  public void testAlreadyClosed_requestClosedPRs() throws Exception {
    MockPullRequest.create(gitUtil)
        .setState("closed")
        .setPrNumber(125)
        .addLabels("foo: yes")
        .mock();

    checkResolve(
        githubPrOrigin("url = 'https://github.com/google/example', state = 'CLOSED'"), "125", 125);
  }

  @Test
  public void testAlreadyClosed_only_open() throws Exception {
    MockPullRequest.create(gitUtil)
        .setState("closed")
        .setPrNumber(125)
        .addLabels("foo: yes")
        .mock();
    EmptyChangeException thrown =
        assertThrows(
            EmptyChangeException.class,
            () ->
                checkResolve(
                    githubPrOrigin("url = 'https://github.com/google/example', state = 'OPEN'"),
                    "125",
                    125));
    assertThat(thrown).hasMessageThat().contains("Pull Request 125 is closed");
  }

  @Test
  public void testAlreadyClosed_only_open_forceMigration() throws Exception {
    options.githubPrOrigin.forceImport = true;
    MockPullRequest.create(gitUtil)
        .setState("closed")
        .setPrNumber(125)
        .addLabels("foo: yes")
        .mock();
    checkResolve(
        githubPrOrigin("url = 'https://github.com/google/example', state = 'OPEN'"), "125", 125);
  }

  @Test
  public void testAlreadyClosed_only_closed() throws Exception {
    MockPullRequest.create(gitUtil).setState("open").setPrNumber(125).addLabels("foo: yes").mock();
    EmptyChangeException thrown =
        assertThrows(
            EmptyChangeException.class,
            () ->
                checkResolve(
                    githubPrOrigin("url = 'https://github.com/google/example', state = 'CLOSED'"),
                    "125",
                    125));
    assertThat(thrown).hasMessageThat().contains("Pull Request 125 is open");
  }

  @Test
  public void testGitResolveRequiredLabelsMixed() throws Exception {
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrNumber(125)
        .addLabels("foo: yes", "bar: yes")
        .mock();
    checkResolve(
        githubPrOrigin(
            "url = 'https://github.com/google/example'",
            "required_labels = ['foo: yes', 'bar: yes']",
            "retryable_labels = ['foo: yes']"),
        "125",
        125);
  }

  @Test
  public void testGitResolveInvalidReference() throws Exception {
    ValidationException thrown =
        assertThrows(
            ValidationException.class,
            () ->
                checkResolve(
                    githubPrOrigin("url = 'https://github.com/google/example'"), "main", 125));
    assertThat(thrown)
        .hasMessageThat()
        .contains("'main' is not a valid reference for a GitHub Pull Request");
  }

  @Test
  public void testChanges() throws Exception {
    GitRepository remote = gitUtil.mockRemoteRepo("github.com/google/example");
    addFiles(
        remote, "base", ImmutableMap.<String, String>builder().put("test.txt", "a").buildOrThrow());
    String base = remote.parseRef("HEAD");
    addFiles(
        remote, "one", ImmutableMap.<String, String>builder().put("test.txt", "b").buildOrThrow());
    addFiles(
        remote, "two", ImmutableMap.<String, String>builder().put("test.txt", "c").buildOrThrow());
    String prHeadSha1 = remote.parseRef("HEAD");
    remote.simpleCommand("update-ref", GitHubUtil.asHeadRef(123), prHeadSha1);

    withTmpWorktree(remote).simpleCommand("reset", "--hard", "HEAD~2"); // main = base commit.

    addFiles(
        remote,
        "main change",
        ImmutableMap.<String, String>builder().put("other.txt", "").buildOrThrow());
    remote.simpleCommand("update-ref", GitHubUtil.asMergeRef(123), remote.parseRef("HEAD"));

    MockPullRequest.create(gitUtil).setState("open").setPrNumber(123).mock();

    GitHubPrOrigin origin = githubPrOrigin(
        "url = 'https://github.com/google/example'");

    Reader<GitRevision> reader = origin.newReader(Glob.ALL_FILES, authoring);

    GitRevision prHead = origin.resolve("123");
    assertThat(prHead.getHash()).isEqualTo(prHeadSha1);
    ImmutableList<Change<GitRevision>> changes =
        reader.changes(origin.resolveLastRev(base), prHead).getChanges();

    assertThat(Lists.transform(changes, Change::getMessage))
        .isEqualTo(Lists.newArrayList("one\n", "two\n"));
    // Non-found baseline. We return all the changes between baseline and PR head.
    changes = reader.changes(origin.resolveLastRev(remote.parseRef("HEAD")), prHead).getChanges();

    // Even if the PR is outdated it should return only the changes in the PR by finding the
    // common ancestor.
    assertThat(Lists.transform(changes, Change::getMessage))
        .isEqualTo(Lists.newArrayList("one\n", "two\n"));
    assertThat(changes.stream()
        .map(c -> c.getRevision().getUrl())
        .allMatch(c -> c.startsWith("https://github.com/")))
        .isTrue();
  }

  @Test
  public void testChanges_withMergeCommit() throws Exception {
    GitRepository remote = withTmpWorktree(gitUtil.mockRemoteRepo("github.com/google/example"));
    addFiles(
        remote,
        "first commit",
        ImmutableMap.<String, String>builder().put("foo.txt", "").buildOrThrow());

    remote.branch("pr_branch").run();
    remote.forceCheckout("pr_branch");
    addFiles(
        remote,
        "second commit",
        ImmutableMap.<String, String>builder()
            .put("foo.txt", "")
            .put("bar.txt", "")
            .buildOrThrow());

    remote.forceCheckout("main");
    remote.simpleCommand("merge", "pr_branch", "--no-ff");

    GitHubPrOrigin origin =
        githubPrOrigin(
            "url = 'https://github.com/google/example'", "branch = 'main'", "use_merge = True");

    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrimaryBranch("main")
        .setPrNumber(123)
        .setMergeable(true)
        .mock();

    remote.simpleCommand("update-ref", GitHubUtil.asHeadRef(123), remote.parseRef("pr_branch"));
    remote.simpleCommand("update-ref", GitHubUtil.asMergeRef(123), remote.parseRef("main"));

    Reader<GitRevision> reader = origin.newReader(Glob.ALL_FILES, authoring);
    origin.newReader(Glob.ALL_FILES, authoring).checkout(origin.resolve("123"), workdir);
    ChangesResponse<GitRevision> c = reader.changes(null, origin.resolve("123"));
    GitRevision mergeRevision = origin.resolve("123");

    List<String> msgs =
        Lists.transform(
            reader.changes(/* fromRef= */ null, mergeRevision).getChanges(), Change::getMessage);
    assertThat(mergeRevision.getHash()).isEqualTo(remote.parseRef("HEAD"));
    assertThat(msgs)
        .containsExactly("first commit\n", "second commit\n", "Merge branch 'pr_branch'\n");
    assertThat(
            c.getChanges().stream()
                .allMatch(
                    a -> a.getRevision().getUrl().equals("https://github.com/google/example")))
        .isTrue();
  }

  @Test
  public void testChangesLabelsProgagateToPRHead() throws Exception {
    GitRepository remote = gitUtil.mockRemoteRepo("github.com/google/example");
    addFiles(
        remote,
        "base",
        ImmutableMap.<String, String>builder().put("test1.txt", "a").buildOrThrow());
    String base = remote.parseRef("HEAD");

    addFiles(
        remote, "one", ImmutableMap.<String, String>builder().put("test2.txt", "b").buildOrThrow());
    addFiles(
        remote, "two", ImmutableMap.<String, String>builder().put("test3.txt", "b").buildOrThrow());
    String prHeadSha1 = remote.parseRef("HEAD");
    remote.simpleCommand("update-ref", GitHubUtil.asHeadRef(123), prHeadSha1);

    MockPullRequest.create(gitUtil).setState("open").setPrNumber(123).mock();

    GitHubPrOrigin origin = githubPrOrigin("url = 'https://github.com/google/example'");
    Reader<GitRevision> reader = origin.newReader(Glob.ALL_FILES, authoring);
    GitRevision prHead = origin.resolve("123");

    ImmutableList<Change<GitRevision>> changes =
        reader
            .changes(
                origin.resolveLastRev(base),
                prHead.withLabels(ImmutableListMultimap.of("MY_LABEL_KEY", "MY_LABEL_VALUE")))
            .getChanges();
    ImmutableList<Change<GitRevision>> headChange =
        changes.stream()
            .filter(change -> change.getRevision().getHash().equals(prHeadSha1))
            .collect(ImmutableList.toImmutableList());
    ImmutableList<Change<GitRevision>> notHeadChanges =
        changes.stream()
            .filter(change -> !change.getRevision().getHash().equals(prHeadSha1))
            .collect(ImmutableList.toImmutableList());

    assertThat(prHead.getHash()).isEqualTo(prHeadSha1);
    assertThat(Iterables.getOnlyElement(headChange).getRevision().associatedLabel("MY_LABEL_KEY"))
        .isEqualTo(ImmutableList.of("MY_LABEL_VALUE"));
    assertThat(notHeadChanges).isNotEmpty();
    assertThat(
            notHeadChanges.stream()
                .allMatch(
                    change -> !change.getRevision().associatedLabels().containsKey("MY_LABEL_KEY")))
        .isTrue();
  }

  @Test
  public void testCheckout() throws Exception {
    GitRepository remote = gitUtil.mockRemoteRepo("github.com/google/example");
    String baseline1 =
        addFiles(
            remote,
            "base",
            ImmutableMap.<String, String>builder().put("test.txt", "a").buildOrThrow());
    addFiles(
        remote, "one", ImmutableMap.<String, String>builder().put("test.txt", "b").buildOrThrow());
    addFiles(
        remote, "two", ImmutableMap.<String, String>builder().put("test.txt", "c").buildOrThrow());
    String prHeadSha1 = remote.parseRef("HEAD");
    remote.simpleCommand("update-ref", GitHubUtil.asHeadRef(123), prHeadSha1);

    withTmpWorktree(remote).simpleCommand("reset", "--hard", "HEAD~2"); // main = base commit.

    String baselineMerge =
        addFiles(
            remote,
            "main change",
            ImmutableMap.<String, String>builder().put("other.txt", "").buildOrThrow());
    remote.simpleCommand("update-ref", GitHubUtil.asMergeRef(123), remote.parseRef("HEAD"));

    MockPullRequest.create(gitUtil).setState("open").setPrNumber(123).mock();

    GitHubPrOrigin origin = githubPrOrigin(
        "url = 'https://github.com/google/example'",
        "baseline_from_branch = True");

    GitRevision headPrRevision = origin.resolve("123");
    assertThat(headPrRevision.associatedLabels()).containsEntry(GITHUB_BASE_BRANCH, "main");
    assertThat(headPrRevision.associatedLabels()).containsEntry(GITHUB_BASE_BRANCH_SHA1, baseline1);
    assertThat(headPrRevision.associatedLabels()).containsEntry(GITHUB_PR_NUMBER_LABEL, "123");
    assertThat(headPrRevision.associatedLabels()).containsEntry(GITHUB_PR_TITLE, "test summary");
    assertThat(headPrRevision.associatedLabels()).containsEntry(GITHUB_PR_USER, "some_user");
    assertThat(headPrRevision.associatedLabels()).containsEntry(GITHUB_PR_ASSIGNEE, "assignee1");
    assertThat(headPrRevision.associatedLabels()).containsEntry(GITHUB_PR_ASSIGNEE, "assignee2");
    assertThat(headPrRevision.associatedLabels())
        .containsEntry(GITHUB_PR_HEAD_SHA, headPrRevision.getHash());
    assertThat(headPrRevision.associatedLabels()).containsEntry(GITHUB_PR_BODY,
        "test summary\n\nMore text");

    Reader<GitRevision> reader = origin.newReader(Glob.ALL_FILES, authoring);
    Optional<Baseline<GitRevision>> baselineObj = reader.findBaseline(headPrRevision, "RevId");
    assertThat(baselineObj.isPresent()).isTrue();
    assertThat(baselineObj.get().getBaseline())
        .isEqualTo(baselineObj.get().getOriginRevision().getHash());

    assertThat(baselineObj.get().getBaseline()).isEqualTo(baseline1);

    assertThat(
            reader
                .changes(baselineObj.get().getOriginRevision(), headPrRevision).getChanges()
                .size())
        .isEqualTo(2);

    assertThat(reader.findBaselinesWithoutLabel(headPrRevision, /* limit= */ 1).get(0).getHash())
        .isEqualTo(baseline1);

    reader.checkout(headPrRevision, workdir);

    FileSubjects.assertThatPath(workdir)
        .containsFile("test.txt", "c")
        .containsNoMoreFiles();

    // Now try with merge ref
    origin = githubPrOrigin(
        "url = 'https://github.com/google/example'",
        "use_merge = True",
        "baseline_from_branch = True");

    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrimaryBranch("main")
        .setPrNumber(123)
        .setMergeable(true)
        .mock();

    GitRevision mergePrRevision = origin.resolve("123");

    assertThat(mergePrRevision.associatedLabels()).containsEntry(GITHUB_BASE_BRANCH, "main");
    assertThat(mergePrRevision.associatedLabels())
        .containsEntry(GITHUB_BASE_BRANCH_SHA1, baselineMerge);
    assertThat(mergePrRevision.associatedLabels()).containsEntry(GITHUB_PR_NUMBER_LABEL, "123");
    assertThat(mergePrRevision.associatedLabels()).containsEntry(GITHUB_PR_TITLE, "test summary");
    assertThat(mergePrRevision.associatedLabels()).containsEntry(GITHUB_PR_BODY,
        "test summary\n\nMore text");
    assertThat(mergePrRevision.associatedLabels()).containsEntry(GITHUB_PR_URL,
        "http://some/pr/url/123");

    reader = origin.newReader(Glob.ALL_FILES, authoring);
    baselineObj = reader.findBaseline(mergePrRevision, "RevId");
    assertThat(baselineObj.isPresent()).isTrue();
    assertThat(baselineObj.get().getBaseline())
        .isEqualTo(baselineObj.get().getOriginRevision().getHash());

    assertThat(baselineObj.get().getBaseline()).isEqualTo(baselineMerge);

    assertThat(
            reader
                .changes(baselineObj.get().getOriginRevision(), headPrRevision).getChanges()
                .size())
        .isEqualTo(2);

    assertThat(reader.findBaselinesWithoutLabel(mergePrRevision, /* limit= */ 1).get(0).getHash())
        .isEqualTo(baselineMerge);

    reader.checkout(mergePrRevision, workdir);

    FileSubjects.assertThatPath(workdir)
        .containsFile("other.txt", "")
        .containsNoMoreFiles();
  }

  @Test
  public void testCheckoutLocalRepo() throws Exception {
    GitRepository remote = gitUtil.mockRemoteRepo("github.com/random/repo");
        addFiles(
            remote,
            "base",
            ImmutableMap.<String, String>builder().put("test.txt", "a").buildOrThrow());
    options.githubPrOrigin.repo = "https://github.com/random/repo " + remote.getPrimaryBranch();
    GitOrigin origin =
        skylark.eval(
            "r",
            """
            r = git.github_pr_origin(
                url = 'https://github.com/google/example'
            )
            """);
    origin.newReader(Glob.ALL_FILES, authoring)
            .checkout(origin.resolve("refs/heads/" + remote.getPrimaryBranch()), workdir);
    FileSubjects.assertThatPath(workdir)
            .containsFile("test.txt", "a")
            .containsNoMoreFiles();
  }

  @Test
  public void testHookForGitHubPr() throws Exception {
    GitRepository remote = gitUtil.mockRemoteRepo("github.com/google/example");
    GitRepository destination = gitUtil.mockRemoteRepo("github.com/destination");
    addFiles(
        remote, "base", ImmutableMap.<String, String>builder().put("test.txt", "a").buildOrThrow());
    String lastRev = remote.parseRef("HEAD");
    addFiles(
        remote, "one", ImmutableMap.<String, String>builder().put("test.txt", "b").buildOrThrow());
    addFiles(
        remote, "two", ImmutableMap.<String, String>builder().put("test.txt", "c").buildOrThrow());

    String prHeadSha1 = remote.parseRef("HEAD");
    remote.simpleCommand("update-ref", GitHubUtil.asHeadRef(123), prHeadSha1);

    MockPullRequest.create(gitUtil).setState("open").setPrNumber(123).mock();
    gitUtil.mockApi(
        eq("POST"),
        startsWith("https://api.github.com/repos/google/example/statuses/"),
        mockResponseAndValidateRequest(
            "{ \"state\" : \"success\", \"context\" : \"the_context\" }",
            MockRequestAssertion.contains("Migration success at")));

    Path dest = Files.createTempDirectory("");
    options.folderDestination.localFolder = dest.toString();
    options.setWorkdirToRealTempDir();
    options.setForce(true);
    options.setLastRevision(lastRev);
    options.gitDestination.committerEmail = "commiter@email";
    options.gitDestination.committerName = "Bara Kopi";

    Workflow<GitRevision, ?> workflow =
        workflow(
            """
            def update_commit_status(ctx):
                for effect in ctx.effects:
                    for origin_change in effect.origin_refs:
                        if effect.type == 'CREATED' or effect.type == 'UPDATED':
                            status = ctx.origin.create_status(
                                sha = origin_change.ref,
                                state = 'success',
                                context = 'copybara/import',
                                description = 'Migration success at ' + effect.destination_ref.id,
                            )
            core.workflow(
                name = 'default',
                origin = git.github_pr_origin(
                    url = 'https://github.com/google/example',
                    branch = 'main',
                ),
                authoring = authoring.pass_thru('foo <foo@foo.com>'),
                destination = git.destination(
                    url = '%s'
                ),
                after_migration = [
                    update_commit_status
                ]
            )\
            """
                .formatted(destination.getGitDir()));

    workflow.run(workdir, ImmutableList.of("123"));

    verify(gitUtil.httpTransport(), times(2))
        .buildRequest(
            eq("POST"), startsWith("https://api.github.com/repos/google/example/statuses/"));
  }

  @Test
  public void testReviewApproversDescription() throws ValidationException {
    assertThat(createGitHubPrOrigin().describe(Glob.ALL_FILES)).containsExactly(
        "type", "git.github_pr_origin",
        "url", "https://github.com/google/example"
    );

    assertThat(createGitHubPrOrigin(
        "review_state = 'ANY'"
    ).describe(Glob.ALL_FILES)).containsExactly(
        "type", "git.github_pr_origin",
        "url", "https://github.com/google/example",
        "review_state", "ANY",
        "review_approvers", "MEMBER",
        "review_approvers", "OWNER",
        "review_approvers", "COLLABORATOR"
    );

    assertThat(createGitHubPrOrigin(
        "review_state = 'HEAD_COMMIT_APPROVED'",
        "review_approvers = ['MEMBER', 'OWNER']"
    ).describe(Glob.ALL_FILES)).containsExactly(
        "type", "git.github_pr_origin",
        "url", "https://github.com/google/example",
        "review_state", "HEAD_COMMIT_APPROVED",
        "review_approvers", "MEMBER",
        "review_approvers", "OWNER"
    );
  }

  @Test
  public void testReviewApprovers() throws Exception {
    GitRevision noReviews = checkReviewApprovers();
    assertThat(noReviews.associatedLabels())
        .doesNotContainKey(GitHubPrOrigin.GITHUB_PR_REVIEWER_APPROVER);
    assertThat(noReviews.associatedLabels())
        .doesNotContainKey(GitHubPrOrigin.GITHUB_PR_REVIEWER_OTHER);

    GitRevision any = checkReviewApprovers("review_state = 'ANY'");

    assertThat(any.associatedLabels().get(GitHubPrOrigin.GITHUB_PR_REVIEWER_APPROVER))
        .containsExactly("APPROVED_MEMBER", "COMMENTED_OWNER", "APPROVED_COLLABORATOR");
    assertThat(any.associatedLabels().get(GitHubPrOrigin.GITHUB_PR_REVIEWER_OTHER))
        .containsExactly("COMMENTED_OTHER");

    MissingPreconditionException e =
        assertThrows(
            MissingPreconditionException.class,
            () ->
                checkReviewApprovers(
                    "review_state = 'HEAD_COMMIT_APPROVED'",
                    "review_approvers = [\"MEMBER\", \"OWNER\"]"));
    assertThat(e).hasMessageThat().contains("Missing approvals");
    assertThat(e).hasMessageThat().contains("MEMBER");
    assertThat(e).hasMessageThat().contains("OWNER");
    assertThat(e).hasMessageThat()
        .contains("User APPROVED_COLLABORATOR - Association: COLLABORATOR");
    assertThat(e).hasMessageThat().contains("User COMMENTED_OTHER - Association: NONE");
    assertThat(e.getRefs()).hasSize(2);
    assertThat(e.getRefs().get(0)).matches("[a-f0-9]{40}");
    assertThat(e.getRefs().get(1)).isEqualTo("123");

    GitRevision hasReviewers = checkReviewApprovers("review_state = 'ANY_COMMIT_APPROVED'",
        "review_approvers = [\"MEMBER\", \"OWNER\"]");

    assertThat(hasReviewers.associatedLabels().get(GitHubPrOrigin.GITHUB_PR_REVIEWER_APPROVER))
        .containsExactly("APPROVED_MEMBER", "COMMENTED_OWNER");
    assertThat(hasReviewers.associatedLabels().get(GitHubPrOrigin.GITHUB_PR_REVIEWER_OTHER))
        .containsExactly("COMMENTED_OTHER", "APPROVED_COLLABORATOR");

    GitRevision anyCommitApproved = checkReviewApprovers("review_state = 'HAS_REVIEWERS'",
        "review_approvers = [\"OWNER\"]");

    assertThat(anyCommitApproved.associatedLabels().get(GitHubPrOrigin.GITHUB_PR_REVIEWER_APPROVER))
        .containsExactly("COMMENTED_OWNER");
    assertThat(anyCommitApproved.associatedLabels().get(GitHubPrOrigin.GITHUB_PR_REVIEWER_OTHER))
        .containsExactly("APPROVED_MEMBER", "COMMENTED_OTHER", "APPROVED_COLLABORATOR");
  }

  @Test
  public void testReviewApprovers_latestOpinionatedReviewSupersedesApproval() throws Exception {
    GitRepository remote = gitUtil.mockRemoteRepo("github.com/google/example");
    addFiles(
        remote, "base", ImmutableMap.<String, String>builder().put("test.txt", "a").buildOrThrow());
    String prHeadSha1 = remote.parseRef("HEAD");
    remote.simpleCommand("update-ref", GitHubUtil.asHeadRef(123), prHeadSha1);
    MockPullRequest.create(gitUtil).setState("open").setPrNumber(123).mock();

    // APPROVED followed by CHANGES_REQUESTED by the same reviewer must not satisfy approval gates.
    gitUtil.mockApi(
        "GET",
        "https://api.github.com/repos/google/example/pulls/123/reviews?per_page=100",
        mockResponse(
            toJson(
                ImmutableList.of(
                    ImmutableMap.of(
                        "user",
                        ImmutableMap.of("login", "MEMBER_REVIEWER"),
                        "state",
                        "APPROVED",
                        "author_association",
                        "MEMBER",
                        "commit_id",
                        prHeadSha1),
                    ImmutableMap.of(
                        "user",
                        ImmutableMap.of("login", "MEMBER_REVIEWER"),
                        "state",
                        "CHANGES_REQUESTED",
                        "author_association",
                        "MEMBER",
                        "commit_id",
                        prHeadSha1)))));

    assertThrows(
        MissingPreconditionException.class,
        () ->
            createGitHubPrOrigin(
                    "review_state = 'HEAD_COMMIT_APPROVED'",
                    "review_approvers = [\"MEMBER\"]")
                .resolve("123"));
    assertThrows(
        MissingPreconditionException.class,
        () ->
            createGitHubPrOrigin(
                    "review_state = 'ANY_COMMIT_APPROVED'",
                    "review_approvers = [\"MEMBER\"]")
                .resolve("123"));

    // Non-opinionated COMMENTED after APPROVED must preserve approval.
    gitUtil.mockApi(
        "GET",
        "https://api.github.com/repos/google/example/pulls/123/reviews?per_page=100",
        mockResponse(
            toJson(
                ImmutableList.of(
                    ImmutableMap.of(
                        "user",
                        ImmutableMap.of("login", "MEMBER_REVIEWER"),
                        "state",
                        "APPROVED",
                        "author_association",
                        "MEMBER",
                        "commit_id",
                        prHeadSha1),
                    ImmutableMap.of(
                        "user",
                        ImmutableMap.of("login", "MEMBER_REVIEWER"),
                        "state",
                        "COMMENTED",
                        "author_association",
                        "MEMBER",
                        "commit_id",
                        prHeadSha1)))));

    GitRevision preserved =
        createGitHubPrOrigin(
                "review_state = 'HEAD_COMMIT_APPROVED'",
                "review_approvers = [\"MEMBER\"]")
            .resolve("123");
    assertThat(preserved.associatedLabels().get(GitHubPrOrigin.GITHUB_PR_REVIEWER_APPROVER))
        .containsExactly("MEMBER_REVIEWER");

    // Re-approval after CHANGES_REQUESTED must satisfy HEAD_COMMIT_APPROVED again.
    gitUtil.mockApi(
        "GET",
        "https://api.github.com/repos/google/example/pulls/123/reviews?per_page=100",
        mockResponse(
            toJson(
                ImmutableList.of(
                    ImmutableMap.of(
                        "user",
                        ImmutableMap.of("login", "MEMBER_REVIEWER"),
                        "state",
                        "APPROVED",
                        "author_association",
                        "MEMBER",
                        "commit_id",
                        prHeadSha1),
                    ImmutableMap.of(
                        "user",
                        ImmutableMap.of("login", "MEMBER_REVIEWER"),
                        "state",
                        "CHANGES_REQUESTED",
                        "author_association",
                        "MEMBER",
                        "commit_id",
                        prHeadSha1),
                    ImmutableMap.of(
                        "user",
                        ImmutableMap.of("login", "MEMBER_REVIEWER"),
                        "state",
                        "APPROVED",
                        "author_association",
                        "MEMBER",
                        "commit_id",
                        prHeadSha1)))));

    GitRevision reapproved =
        createGitHubPrOrigin(
                "review_state = 'HEAD_COMMIT_APPROVED'",
                "review_approvers = [\"MEMBER\"]")
            .resolve("123");
    assertThat(reapproved.associatedLabels().get(GitHubPrOrigin.GITHUB_PR_REVIEWER_APPROVER))
        .containsExactly("MEMBER_REVIEWER");
  }


  @Test
  public void testHttprUrl() throws Exception {
    GitHubPrOrigin val =
        skylark.eval(
            "origin", "origin = git.github_pr_origin(url = 'http://github.com/google/example')\n");
    assertThat(val.describe(Glob.ALL_FILES).get("url"))
        .contains("https://github.com/google/example");
  }

  @Test
  public void requiredStatusContextNames() throws Exception {
    assertThat(createGitHubPrOrigin(
                      "required_status_context_names = ['foo', 'bar']"
    ).describe(Glob.ALL_FILES)).containsExactly(
        "type", "git.github_pr_origin",
        "url", "https://github.com/google/example",
        "required_status_context_names", "foo",
        "required_status_context_names", "bar");
  }

  @Test
  public void requiredCheckRuns() throws Exception {
    assertThat(createGitHubPrOrigin(
        "required_check_runs = ['foo', 'bar']"
    ).describe(Glob.ALL_FILES)).containsExactly(
        "type", "git.github_pr_origin",
        "url", "https://github.com/google/example",
        "required_check_runs", "foo",
        "required_check_runs", "bar");
  }

  @Test
  public void testDescribeBranch() throws Exception {
    GitHubPrOrigin val =
        skylark.eval(
            "origin", "origin = git.github_pr_origin("
                + "url = 'http://github.com/google/example', branch = 'dev')\n");
    assertThat(val.describe(Glob.ALL_FILES).get("branch"))
        .contains("dev");
  }

  private GitRevision checkReviewApprovers(String... configLines)
      throws RepoException, IOException, ValidationException {
    GitRepository remote = gitUtil.mockRemoteRepo("github.com/google/example");
    addFiles(
        remote, "base", ImmutableMap.<String, String>builder().put("test.txt", "a").buildOrThrow());
    addFiles(
        remote, "one", ImmutableMap.<String, String>builder().put("test.txt", "b").buildOrThrow());
    addFiles(
        remote, "two", ImmutableMap.<String, String>builder().put("test.txt", "c").buildOrThrow());

    String prHeadSha1 = remote.parseRef("HEAD");
    remote.simpleCommand("update-ref", GitHubUtil.asHeadRef(123), prHeadSha1);

    MockPullRequest.create(gitUtil).setState("open").setPrNumber(123).mock();

    gitUtil.mockApi(
        "GET",
        "https://api.github.com/repos/google/example/pulls/123/reviews?per_page=100",
        mockResponse(
            toJson(
                ImmutableList.of(
                    ImmutableMap.of(
                        "user",
                        ImmutableMap.of("login", "APPROVED_COLLABORATOR"),
                        "state",
                        "APPROVED",
                        "author_association",
                        "COLLABORATOR",
                        "commit_id",
                        prHeadSha1),
                    ImmutableMap.of(
                        "user",
                        ImmutableMap.of("login", "APPROVED_MEMBER"),
                        "state",
                        "APPROVED",
                        "author_association",
                        "MEMBER",
                        "commit_id",
                        Strings.repeat("0", 40)),
                    ImmutableMap.of(
                        "user",
                        ImmutableMap.of("login", "COMMENTED_OWNER"),
                        "state",
                        "COMMENTED",
                        "author_association",
                        "OWNER",
                        "commit_id",
                        prHeadSha1),
                    ImmutableMap.of(
                        "user",
                        ImmutableMap.of("login", "COMMENTED_OTHER"),
                        "state",
                        "COMMENTED",
                        "author_association",
                        "NONE",
                        "commit_id",
                        prHeadSha1),
                    // Same user to test duplication.
                    ImmutableMap.of(
                        "user",
                        ImmutableMap.of("login", "COMMENTED_OTHER"),
                        "state",
                        "COMMENTED",
                        "author_association",
                        "NONE",
                        "commit_id",
                        Strings.repeat("0", 40))
                    ))));

    GitHubPrOrigin origin = createGitHubPrOrigin(configLines);

    return origin.resolve("123");
  }

  private GitHubPrOrigin createGitHubPrOrigin(String... configLines) throws ValidationException {
    return skylark.eval("origin", "origin = "
        + "git.github_pr_origin(\n"
        + "    url = 'https://github.com/google/example',\n"
        + (configLines.length == 0 ? "" : "    " + Joiner.on(",\n    ").join(configLines) + ",\n")
        + ")\n");
  }

  private String toJson(Object obj) {
    try {
      return GsonFactory.getDefaultInstance().toPrettyString(obj);
    } catch (IOException e) {
      // Unexpected
      throw new IllegalStateException(e);
    }
  }

  @SuppressWarnings("unchecked")
  private Workflow<GitRevision, ?> workflow(String config) throws IOException, ValidationException {
    return (Workflow<GitRevision, ?>)
        skylark
            .loadConfig(
                new MapConfigFile(
                    ImmutableMap.of("copy.bara.sky", config.getBytes(UTF_8)), "copy.bara.sky"))
            .getMigration("default");
  }

  @Test
  public void testMerge() throws Exception {
    GitRepository remote = withTmpWorktree(gitUtil.mockRemoteRepo("github.com/google/example"));

    addFiles(
        remote, "base", ImmutableMap.<String, String>builder().put("a.txt", "").buildOrThrow());
    remote.branch("testMerge").run();
    remote.branch("primary").run();

    remote.forceCheckout("testMerge");
    addFiles(
        remote,
        "one",
        ImmutableMap.<String, String>builder().put("a.txt", "").put("b.txt", "").buildOrThrow());
    addFiles(
        remote,
        "two",
        ImmutableMap.<String, String>builder()
            .put("a.txt", "")
            .put("b.txt", "")
            .put("c.txt", "")
            .buildOrThrow());
    remote.forceCheckout("primary");
    addFiles(
        remote,
        "primary change",
        ImmutableMap.<String, String>builder().put("a.txt", "").put("d.txt", "").buildOrThrow());
    remote.simpleCommand("merge", "testMerge");
    remote.simpleCommand("update-ref", GitHubUtil.asHeadRef(123), remote.parseRef("testMerge"));
    remote.simpleCommand("update-ref", GitHubUtil.asMergeRef(123), remote.parseRef("primary"));


    GitHubPrOrigin origin =
        githubPrOrigin(
        "url = 'https://github.com/google/example'",
            "branch = 'primary'",
        "use_merge = True");

    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrimaryBranch("primary")
        .setPrNumber(123)
        .setMergeable(true)
        .mock();

    origin.newReader(Glob.ALL_FILES, authoring).checkout(origin.resolve("123"), workdir);

    FileSubjects.assertThatPath(workdir)
        .containsFiles("a.txt", "b.txt", "c.txt", "d.txt")
        .containsNoMoreFiles();

    GitRevision mergeRevision = origin.resolve("123");

    // integrate SHA needs to be  HEAD ref of the PR, not the (moving) merge sha-1. This is
    // going to be used for doing a merge later, so at best it would do a double-merge and
    // in the worse case it wouldn't find the merge sha-1 since baseline branch could have
    // already moved.
    assertThat(mergeRevision.associatedLabels().get(GitModule.DEFAULT_INTEGRATE_LABEL))
        .contains(
            String.format(
                "https://github.com/google/example/pull/123 from googletestuser:example-branch %s",
                remote.resolveReference(GitHubUtil.asHeadRef(123)).getHash()));

    Reader<GitRevision> reader = origin.newReader(Glob.ALL_FILES, authoring);
    List<String> msgs = Lists.transform(
        reader.changes(/*fromRef=*/ null, mergeRevision).getChanges(),
        Change::getMessage);
    assertThat(msgs).hasSize(4);
    assertThat(msgs).containsAtLeast("base\n", "one\n", "two\n");
    assertThat(msgs.get(3)).contains("Merge branch 'testMerge'");
    // Simulate fast-forward
    remote.simpleCommand("update-ref", GitHubUtil.asMergeRef(123), remote.parseRef("testMerge"));

    assertThat(Lists.transform(
        reader.changes(/*fromRef=*/null, origin.resolve("123")).getChanges(),
        Change::getMessage))
        .isEqualTo(Lists.newArrayList("base\n", "one\n", "two\n"));
  }

  @Test
  public void testCheckout_noMergeRef() throws Exception {
    GitRepository remote = gitUtil.mockRemoteRepo("github.com/google/example");
    addFiles(
        remote, "base", ImmutableMap.<String, String>builder().put("test.txt", "a").buildOrThrow());
    String prHeadSha1 = remote.parseRef("HEAD");
    remote.simpleCommand("update-ref", GitHubUtil.asHeadRef(123), prHeadSha1);

    MockPullRequest.create(gitUtil).setState("open").setPrNumber(123).mock();

    // Now try with merge ref
    GitHubPrOrigin origin = githubPrOrigin(
        "url = 'https://github.com/google/example'",
        "use_merge = True");

    CannotResolveRevisionException thrown =
        assertThrows(
            CannotResolveRevisionException.class,
            () ->
                origin
                    .newReader(Glob.ALL_FILES, authoring)
                    .checkout(origin.resolve("123"), workdir));
    assertThat(thrown)
        .hasMessageThat()
        .contains("Cannot find a merge reference for Pull Request 123");
  }

  @Test
  public void testCheckout_noMergeRef_withForce() throws Exception {
    GitRepository remote = withTmpWorktree
        (gitUtil.mockRemoteRepo("github.com/google/example"));
    String baseRef = addFiles(remote, "base", ImmutableMap.of("test.txt", "a"));

    remote.branch("feature").run();
    String featureRef =
        addFiles(remote, "commit to feature branch", ImmutableMap.of("test.txt", "c"));

    remote.forceCheckout(baseRef);
    String mainRef =
        addFiles(remote, "commit to main branch", ImmutableMap.of("test.txt", "b"));
    remote.simpleCommand("merge", "feature");
    String mergeRef = remote.parseRef("HEAD");
    remote.forceCheckout(mainRef);

    remote.simpleCommand("update-ref", GitHubUtil.asHeadRef(123), featureRef);
    remote.simpleCommand("update-ref", GitHubUtil.asMergeRef(123), mergeRef);

    // Using --force should respect "use_merge = True" when a merge commit does exist
    options.setForce(true);
    skylark = new SkylarkTestExecutor(options);

    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrimaryBranch("main")
        .setPrNumber(123)
        .setMergeable(true)
        .mock();

    GitHubPrOrigin origin =
        githubPrOrigin("url = 'https://github.com/google/example'", "use_merge = True");

    assertThat(origin.resolve("123").getHash())
        .isEqualTo(remote.resolveReference(GitHubUtil.asMergeRef(123)).getHash());
    assertThat(origin.resolve("123").associatedLabel(GITHUB_PR_USE_MERGE)).containsExactly("true");

    // Using --force should override "use_merge = True", since no merge commit exists

    options.setForce(true);
    skylark = new SkylarkTestExecutor(options);

    remote.simpleCommand("reset", "--hard", "HEAD~1"); //delete the merge commit
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrimaryBranch("main")
        .setPrNumber(123)
        .setMergeable(false)
        .mock();

    origin =
        githubPrOrigin("url = 'https://github.com/google/example'", "use_merge = True");

    assertThat(origin.resolve("123").getHash())
        .isEqualTo(remote.resolveReference(GitHubUtil.asHeadRef(123)).getHash());
    assertThat(origin.resolve("123").associatedLabel(GITHUB_PR_USE_MERGE)).containsExactly("false");
  }

  @Test
  public void testCheckout_nullMergeable_mergeCommitExists() throws Exception {
    GitRepository remote = withTmpWorktree(gitUtil.mockRemoteRepo("github.com/google/example"));
    String baseRef = addFiles(remote, "base", ImmutableMap.of("test.txt", "a"));

    remote.branch("feature").run();
    String featureRef =
        addFiles(remote, "commit to feature branch", ImmutableMap.of("test.txt", "c"));

    remote.forceCheckout(baseRef);
    String mainRef = addFiles(remote, "commit to main branch", ImmutableMap.of("test.txt", "b"));
    remote.simpleCommand("merge", "feature");
    String mergeRef = remote.parseRef("HEAD");
    remote.forceCheckout(mainRef);

    remote.simpleCommand("update-ref", GitHubUtil.asHeadRef(123), featureRef);
    remote.simpleCommand("update-ref", GitHubUtil.asMergeRef(123), mergeRef);

    Boolean mergeable = null;
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrimaryBranch("main")
        .setPrNumber(123)
        .setMergeable(mergeable)
        .mock();
    GitHubPrOrigin origin =
        githubPrOrigin("url = 'https://github.com/google/example'", "use_merge = True");
    assertThat(origin.resolve("123").getHash())
        .isEqualTo(remote.resolveReference(GitHubUtil.asMergeRef(123)).getHash());
    assertThat(origin.resolve("123").associatedLabel(GITHUB_PR_USE_MERGE)).containsExactly("true");
  }

  @Test
  public void testCheckout_nullMergeable_mergeCommitDoesntExist() throws Exception {
    GitRepository remote = withTmpWorktree(gitUtil.mockRemoteRepo("github.com/google/example"));
    String baseRef = addFiles(remote, "base", ImmutableMap.of("test.txt", "a"));
    remote.branch("feature").run();
    String featureRef =
        addFiles(remote, "commit to feature branch", ImmutableMap.of("test.txt", "c"));
    remote.forceCheckout(baseRef);
    String mainRef = addFiles(remote, "commit to main branch", ImmutableMap.of("test.txt", "b"));
    remote.forceCheckout(mainRef);
    remote.simpleCommand("update-ref", GitHubUtil.asHeadRef(123), featureRef);

    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrimaryBranch("main")
        .setPrNumber(123)
        .setMergeable(null)
        .mock();
    GitHubPrOrigin origin =
        githubPrOrigin("url = 'https://github.com/google/example'", "use_merge = True");

    CannotResolveRevisionException thrown =
        assertThrows(CannotResolveRevisionException.class, () -> origin.resolve("123"));
    assertThat(thrown)
        .hasMessageThat()
        .contains("Cannot find a merge reference for Pull Request 123");
  }

  @Test
  public void testCheckout_nullMergeable_mergeCommitDoesntExistAndForce() throws Exception {
    GitRepository remote = withTmpWorktree(gitUtil.mockRemoteRepo("github.com/google/example"));
    String baseRef = addFiles(remote, "base", ImmutableMap.of("test.txt", "a"));
    remote.branch("feature").run();
    String featureRef =
        addFiles(remote, "commit to feature branch", ImmutableMap.of("test.txt", "c"));
    remote.forceCheckout(baseRef);
    String mainRef = addFiles(remote, "commit to main branch", ImmutableMap.of("test.txt", "b"));
    remote.forceCheckout(mainRef);
    remote.simpleCommand("update-ref", GitHubUtil.asHeadRef(123), featureRef);

    options.setForce(true);
    MockPullRequest.create(gitUtil)
        .setState("open")
        .setPrimaryBranch("main")
        .setPrNumber(123)
        .setMergeable(null)
        .mock();
    GitHubPrOrigin origin =
        githubPrOrigin("url = 'https://github.com/google/example'", "use_merge = True");

    assertThat(origin.resolve("123").getHash())
        .isEqualTo(remote.resolveReference(GitHubUtil.asHeadRef(123)).getHash());
    assertThat(origin.resolve("123").associatedLabel(GITHUB_PR_USE_MERGE)).containsExactly("false");
  }

  @Test
  public void testApprovalsProviderBinding_forGitHubPreSubmitOrigin() throws Exception {
    GitHubPrOrigin prOrigin =
        skylark.eval(
            "result",
            """
            result = git.github_pr_origin(
                url = 'https://github.com/google/copybara'
            )\
            """);
    assertThat(prOrigin.getApprovalsProvider())
        .isInstanceOf(GitHubPreSubmitApprovalsProvider.class);
  }

  @Test
  public void testApprovalsProviderBinding_forCustomHostGitHubPreSubmitOrigin() throws Exception {
    String customHost = "ghop.example.com";
    String customUrl = "https://" + customHost + "/google/copybara";
    Path credentialsFile = Files.createTempFile("credentials", "test");
    Files.writeString(credentialsFile, "https://user:SECRET@" + customHost + "\n");
    options.git.credentialHelperStorePath = credentialsFile.toString();
    gitUtil.mockApi(
        eq("GET"),
        eq("https://" + customHost + "/api/v3/orgs/google"),
        mockResponse("{\"two_factor_requirement_enabled\":true}"));
    gitUtil.mockApi(
        eq("GET"),
        eq("https://" + customHost + "/api/v3/repos/google/copybara/pulls/1/reviews?per_page=100"),
        mockResponse(
            """
            [
              {
                "user": {
                  "login": "copybarareviewer"
                },
                "state": "APPROVED",
                "commit_id": "3368ee55bcad7df67a18b588144e0888d6fa93ac"
              }
            ]
            """));

    GitHubPrOrigin prOrigin =
        skylark.eval(
            "result",
            String.format(
                """
                result = git.github_pr_origin(
                    url = '%s',
                    github_host_name = '%s'
                )
                """,
                customUrl, customHost));

    assertThat(prOrigin.getApprovalsProvider())
        .isInstanceOf(GitHubPreSubmitApprovalsProvider.class);
    ImmutableListMultimap<String, String> labels =
        ImmutableListMultimap.of(
            GITHUB_BASE_BRANCH_SHA1,
            "5a4c8dae133a7e12407449296b06a9a4f09443d3",
            GITHUB_BASE_BRANCH,
            "main",
            GITHUB_PR_NUMBER_LABEL,
            "1",
            GITHUB_PR_HEAD_SHA,
            "3368ee55bcad7df67a18b588144e0888d6fa93ac",
            GITHUB_PR_USER,
            "copybaraauthor");
    GitRevision revision =
        new GitRevision(
            repo(),
            "3368ee55bcad7df67a18b588144e0888d6fa93ac",
            "reviewRef_unused",
            "main",
            labels,
            customUrl);
    ChangeWithApprovals change =
        new ChangeWithApprovals(
            new Change<>(
                revision,
                new Author("copybarauser", "copybarauser@example.com"),
                "placeholder message",
                ZonedDateTime.now(ZoneId.of("America/Los_Angeles")),
                ImmutableListMultimap.of()));
    ApprovalsResult result =
        prOrigin.getApprovalsProvider().computeApprovals(ImmutableList.of(change), null, console);
    assertThat(Iterables.getOnlyElement(result.getChanges()).getPredicates())
        .containsExactly(
            new StatementPredicate(
                GitHubSecuritySettingsValidator.TWO_FACTOR_PREDICATE_TYPE,
                "Whether the organization that the change originated from has two factor"
                    + " authentication requirement enabled.",
                customUrl),
            new UserPredicate(
                "copybarareviewer",
                UserPredicate.UserPredicateType.LGTM,
                customUrl,
                "GitHub user 'copybarareviewer' approved pull request associated with commit sha"
                    + " '3368ee55bcad7df67a18b588144e0888d6fa93ac' at HEAD"),
            new UserPredicate(
                "copybaraauthor",
                UserPredicate.UserPredicateType.OWNER,
                customUrl,
                "GitHub user 'copybaraauthor' authored change with sha"
                    + " '3368ee55bcad7df67a18b588144e0888d6fa93ac'."));
  }

  @Test
  public void testCredentialsFromConfig() throws Exception {
    options.git.useConfigCredentials = true;

    GitHubPrOrigin origin =
        skylark.eval(
            "result",
            """
            result = git.github_pr_origin(
                url = 'https://github.com/foo/bar',
                credentials = credentials.username_password(
                  credentials.static_value('test@example.com'),
                  credentials.static_secret('password', 'top_secret'))
                )\
            """);
    assertThat(origin.describeCredentials()).isNotEmpty();
    GitRepository repository = origin.getRepository();
    UserPassword result = repository
        .credentialFill("https://github.com/foo/bar");
    assertThat(result.getUsername()).isEqualTo("test@example.com");
    assertThat(result.getPassword_BeCareful()).isEqualTo("top_secret");
  }

  @Test
  public void testParseGithubPrOrigin() throws Exception {
    String customHost = "ghop.example.com";
    String orgAndRepoName = "my-org/my-repo";
    String url = "https://" + customHost + "/" + orgAndRepoName;
    GitHubPrOrigin origin =
        skylark.eval(
            "r",
            String.format(
                "r = git.github_pr_origin("
                    + "    url = '%s',"
                    + "    github_host_name = '%s'"
                    + ")",
                url, customHost));

    assertThat(origin.toString()).contains("ghHost=" + customHost);
    assertThat(origin.toString()).contains("url=" + url);
  }

  private void checkResolve(GitHubPrOrigin origin, String reference, int prNumber)
      throws RepoException, IOException, ValidationException {
    GitRepository remote = gitUtil.mockRemoteRepo("github.com/google/example");
    addFiles(
        remote,
        "first change",
        ImmutableMap.<String, String>builder().put(prNumber + ".txt", "").buildOrThrow());
    String sha1 = remote.parseRef("HEAD");
    remote.simpleCommand("update-ref", GitHubUtil.asHeadRef(prNumber), sha1);

    GitRevision rev = origin.resolve(reference);
    assertThat(rev.asString()).hasLength(40);
    assertThat(rev.contextReference()).isEqualTo(GitHubUtil.asHeadRef(prNumber));
    assertThat(rev.associatedLabels()).containsEntry(GITHUB_PR_NUMBER_LABEL,
        Integer.toString(prNumber));
    assertThat(rev.associatedLabels()).containsEntry(GitModule.DEFAULT_INTEGRATE_LABEL,
        "https://github.com/google/example/pull/" + prNumber
            + " from googletestuser:example-branch " + sha1);
  }

  private String addFiles(GitRepository remote, String msg, Map<String, String> files)
      throws IOException, RepoException {
    GitRepository tmpRepo = withTmpWorktree(remote);
    if (!tmpRepo.refExists("main")) {
      tmpRepo.simpleCommand("checkout", "-b", "main");
    }
    for (Entry<String, String> entry : files.entrySet()) {
      Path file = tmpRepo.getWorkTree().resolve(entry.getKey());
      Files.createDirectories(file.getParent());
      Files.write(file, entry.getValue().getBytes(UTF_8));
    }

    tmpRepo.add().all().run();
    tmpRepo.simpleCommand("commit", "-m", msg);
    return Iterables.getOnlyElement(tmpRepo.log("HEAD").withLimit(1).run()).commit().getHash();
  }

  private GitRepository withTmpWorktree(GitRepository remote) throws IOException {
    return remote.withWorkTree(Files.createTempDirectory("temp"));
  }

  private GitHubPrOrigin githubPrOrigin(String... lines) throws ValidationException {
    return skylark.eval(
        "r",
        """
        r = git.github_pr_origin(
            %s
        )\
        """
            .formatted(Joiner.on(",\n    ").join(lines)));
  }

  public static class MockPullRequest {

    private final GitTestUtil gitUtil;

    private String state;
    private String primaryBranch = "main";
    private Integer prNumber;
    private Boolean mergeable = false;
    private Multimap<Integer, String> labels = HashMultimap.create();
    private Map<String, String> commitStatuses = new HashMap<>();
    private Map<String, String> checkRuns = new HashMap<>();

    private MockPullRequest(GitTestUtil gitUtil) {
      this.gitUtil = gitUtil;
    }

    public static MockPullRequest create(GitTestUtil gitUtil) {
      return new MockPullRequest(gitUtil);
    }

    public MockPullRequest setState(String state) {
      this.state = state;
      return this;
    }

    public MockPullRequest setPrimaryBranch(String primaryBranch) {
      this.primaryBranch = primaryBranch;
      return this;
    }

    public MockPullRequest setPrNumber(int prNumber) {
      this.prNumber = prNumber;
      return this;
    }

    public MockPullRequest setMergeable(Boolean mergeable) {
      this.mergeable = mergeable;
      return this;
    }

    public MockPullRequest addLabels(String... labels) {
      return this.addLabels(0, labels);
    }

    public MockPullRequest addLabels(int index, String... labels) {
      for (String label : labels) {
        this.labels.put(index, label);
      }
      return this;
    }

    public MockPullRequest addCommitStatus(String context, String status) {
      this.commitStatuses.put(context, status);
      return this;
    }

    public MockPullRequest addCheckRun(String name, String conclusion) {
      this.checkRuns.put(name, conclusion);
      return this;
    }

    public void mock() {
      if (prNumber == null) {
        throw new AssertionError("Must set a PR number when mocking a PR");
      }
      if (state == null) {
        throw new AssertionError("Must set a state when mocking a PR");
      }
      mockPullsApi();
      mockIssuesApi();
      mockStatusApi();
      mockCheckRunsApi();
      mockSearchPullRequestApi();
    }

    private void mockSearchPullRequestApi() {
      String content = String.format("{\"items\" : [ {\"number\": %s} ]}", prNumber);
      gitUtil.mockApi(
          eq("GET"),
          eq(
              String.format(
                  "https://api.github.com/search/issues?q=repo:google/example%%20commit:%s%%20is:pr%%20state:open",
                  sha)),
          mockResponse(content));
    }

    private void mockPullsApi() {
      String content =
          String.format(
              "{\n"
                  + "  \"id\": 1,\n"
                  + "  \"number\": "
                  + prNumber
                  + ",\n"
                  + "  \"state\": \""
                  + state
                  + "\",\n"
                  + "  \"title\": \"test summary\",\n"
                  + "  \"body\": \"test summary\n\nMore text\",\n"
                  + "  \"html_url\": \"http://some/pr/url/"
                  + prNumber
                  + "\",\n"
                  + "  \"head\": {\n"
                  + "    \"label\": \"googletestuser:example-branch\",\n"
                  + "    \"sha\": \""
                  + sha
                  + "\",\n"
                  + "    \"ref\": \"example-branch\"\n"
                  + "   },\n"
                  + "  \"base\": {\n"
                  + "    \"label\": \"google:%1$s\",\n"
                  + "    \"ref\": \"%1$s\"\n"
                  + "   },\n"
                  + "  \"user\": {\n"
                  + "    \"login\": \"some_user\"\n"
                  + "   },\n"
                  + "  \"assignees\": [\n"
                  + "    {\n"
                  + "      \"login\": \"assignee1\"\n"
                  + "    },\n"
                  + "    {\n"
                  + "      \"login\": \"assignee2\"\n"
                  + "    }\n"
                  + "  ],\n"
                  + "  \"mergeable\": "
                  + mergeable
                  + "\n"
                  + "}",
              primaryBranch);

      gitUtil.mockApi(
          eq("GET"),
          eq("https://api.github.com/repos/google/example/pulls/" + prNumber),
          mockResponse(content));
    }

    private void mockIssuesApi() {
      List<String> responses = new ArrayList<>();
      for (int i = 0;
          i <= this.labels.keySet().stream().max(Comparator.naturalOrder()).orElse(0);
          i++) {
        Collection<String> currentLabels = labels.get(i);
        StringBuilder result =
            new StringBuilder(
                "{\n"
                    + "  \"id\": 1,\n"
                    + "  \"number\": "
                    + prNumber
                    + ",\n"
                    + "  \"state\": \""
                    + state
                    + "\",\n"
                    + "  \"title\": \"test summary\",\n"
                    + "  \"body\": \"test summary\"\n,"
                    + "  \"labels\": [\n");
        List<String> jsonLabels = new ArrayList<>();
        for (String label : currentLabels) {
          jsonLabels.add(
                "{\n"
                  + "    \"id\": 111111,\n"
                  + "    \"url\": "
                  + "\"https://api.github.com/repos/google/example/labels/foo:%20yes\",\n"
                  + "    \"name\": \""
                  + label
                  + "\",\n"
                  + "    \"color\": \"009800\",\n"
                  + "    \"default\": false\n"
                  + "  }\n");
        }
        result.append(String.join(",", jsonLabels));
        result.append("  ]\n" + "}");
        responses.add(result.toString());
      }
      LowLevelHttpRequest firstResponse = mockResponse(responses.remove(0));
      LowLevelHttpRequest[] otherResponses =
          responses.stream().map(GitTestUtil::mockResponse).toArray(LowLevelHttpRequest[]::new);
      gitUtil.mockApi(
          eq("GET"),
          eq("https://api.github.com/repos/google/example/issues/" + prNumber),
          firstResponse,
          otherResponses);
    }

    private void mockStatusApi() {
      JsonObject response = new JsonObject();
      JsonArray testStatuses = new JsonArray();
      for (Map.Entry<String, String> entry : commitStatuses.entrySet()) {
        JsonObject status = new JsonObject();
        status.addProperty("context", entry.getKey());
        status.addProperty("state", entry.getValue());
        testStatuses.add(status);
      }
      response.add("statuses", testStatuses);
      gitUtil.mockApi(
          "GET",
          "https://api.github.com/repos/google/example/commits/" + sha + "/status?per_page=100",
          mockResponse(response.toString()));
    }

    private void mockCheckRunsApi() {
      JsonObject response = new JsonObject();
      JsonArray testStatuses = new JsonArray();
      for (Map.Entry<String, String> entry : checkRuns.entrySet()) {
        JsonObject status = new JsonObject();
        status.addProperty("name", entry.getKey());
        status.addProperty("conclusion", entry.getValue());
        testStatuses.add(status);
      }
      response.add("check_runs", testStatuses);
      gitUtil.mockApi(
          "GET",
          "https://api.github.com/repos/google/example/commits/"
              + sha + "/check-runs?per_page=100",
          mockResponse(response.toString()));

      gitUtil.mockApi(
          eq("GET"),
          startsWith(
              "https://api.github.com/repos/google/example/commits/"
                  + sha
                  + "/check-runs?per_page=100&check_name="),
          new Answer<LowLevelHttpRequest>() {
            @Override
            public LowLevelHttpRequest answer(InvocationOnMock invocation) {
              String url = invocation.getArgument(1, String.class);
              String checkNameParam = "check_name=";
              int idx = url.indexOf(checkNameParam);
              if (idx != -1) {
                String rawCheckName = url.substring(idx + checkNameParam.length());
                String queryCheckName = URLDecoder.decode(rawCheckName, UTF_8);
                JsonObject specResponse = new JsonObject();
                JsonArray specTestStatuses = new JsonArray();
                if (checkRuns.containsKey(queryCheckName)) {
                  JsonObject status = new JsonObject();
                  status.addProperty("name", queryCheckName);
                  status.addProperty("conclusion", checkRuns.get(queryCheckName));
                  specTestStatuses.add(status);
                }
                specResponse.add("check_runs", specTestStatuses);
                return mockResponse(specResponse.toString());
              }
              return mockResponse("{\"check_runs\": []}");
            }
          });

      gitUtil.mockApi(
          eq("POST"),
          eq("https://api.github.com/graphql"),
          new Answer<LowLevelHttpRequest>() {
            @Override
            public LowLevelHttpRequest answer(InvocationOnMock invocation) throws IOException {
              return new com.google.api.client.testing.http.MockLowLevelHttpRequest() {
                @Override
                public com.google.api.client.http.LowLevelHttpResponse execute()
                    throws IOException {
                  String requestBody = getContentAsString();
                  JsonObject data = new JsonObject();
                  JsonObject repository = new JsonObject();
                  JsonObject object = new JsonObject();

                  JsonObject associatedPullRequests = new JsonObject();
                  JsonArray prNodes = new JsonArray();
                  JsonObject prNode = new JsonObject();
                  prNode.addProperty("number", prNumber);
                  prNodes.add(prNode);
                  associatedPullRequests.add("nodes", prNodes);
                  object.add("associatedPullRequests", associatedPullRequests);

                  JsonObject checkSuites = new JsonObject();
                  JsonObject pageInfo = new JsonObject();
                  pageInfo.addProperty("hasNextPage", false);
                  pageInfo.add("endCursor", com.google.gson.JsonNull.INSTANCE);
                  checkSuites.add("pageInfo", pageInfo);

                  JsonArray suitesNodes = new JsonArray();
                  JsonObject suiteNode = new JsonObject();
                  suiteNode.addProperty("id", "id_foo");

                  for (Map.Entry<String, String> checkEntry : checkRuns.entrySet()) {
                    String checkName = checkEntry.getKey();
                    String checkConclusion = checkEntry.getValue();

                    String pattern =
                        String.format(
                            "filter_(\\d+):\\s*checkRuns\\([^\\)]*checkName:\\s*\\\\?\"%s\\\\?\"",
                            checkName);
                    java.util.regex.Pattern r = java.util.regex.Pattern.compile(pattern);
                    java.util.regex.Matcher m = r.matcher(requestBody);
                    if (m.find()) {
                      String alias = "filter_" + m.group(1);
                      JsonObject checkRunsConnection = new JsonObject();
                      JsonArray runsNodes = new JsonArray();

                      JsonObject runNode = new JsonObject();
                      runNode.addProperty("id", "CR_" + checkName);
                      runNode.addProperty("name", checkName);
                      runNode.addProperty("status", "COMPLETED");
                      runNode.addProperty(
                          "conclusion", checkConclusion.toUpperCase(java.util.Locale.US));
                      runNode.addProperty("detailsUrl", "https://github.com/google/example/runs/1");

                      JsonObject runSuite = new JsonObject();
                      JsonObject commit = new JsonObject();
                      commit.addProperty("oid", sha);
                      runSuite.add("commit", commit);

                      JsonObject app = new JsonObject();
                      app.addProperty("databaseId", 12345);
                      app.addProperty("name", "App");
                      app.addProperty("slug", "app-slug");
                      runSuite.add("app", app);

                      runNode.add("checkSuite", runSuite);
                      runsNodes.add(runNode);
                      checkRunsConnection.add("nodes", runsNodes);
                      suiteNode.add(alias, checkRunsConnection);
                    }
                  }

                  suitesNodes.add(suiteNode);
                  checkSuites.add("nodes", suitesNodes);
                  object.add("checkSuites", checkSuites);
                  repository.add("object", object);
                  data.add("repository", repository);

                  JsonObject root = new JsonObject();
                  root.add("data", data);

                  return GitTestUtil.mockResponse(root.toString()).execute();
                }
              };
            }
          });
    }
  }
}
