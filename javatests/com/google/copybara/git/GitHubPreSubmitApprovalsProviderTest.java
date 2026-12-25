/*
 * Copyright (C) 2023 Google LLC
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
import static org.mockito.ArgumentMatchers.eq;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.copybara.approval.ApprovalsProvider;
import com.google.copybara.approval.ApprovalsProvider.ApprovalsResult;
import com.google.copybara.approval.ChangeWithApprovals;
import com.google.copybara.approval.StatementPredicate;
import com.google.copybara.approval.UserPredicate;
import com.google.copybara.authoring.Author;
import com.google.copybara.git.github.api.GitHubGraphQLApi.GetCommitHistoryParams;
import com.google.copybara.revision.Change;
import com.google.copybara.testing.OptionsBuilder;
import com.google.copybara.testing.git.GitTestUtil;
import com.google.copybara.util.console.testing.TestingConsole;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class GitHubPreSubmitApprovalsProviderTest {
  private OptionsBuilder builder;
  private GitTestUtil gitTestUtil;
  private TestingConsole console;
  private GitRepository gitRepository;
  private GetCommitHistoryParams params;
  private static final String TRUSTED_TEST_PROJECT = "google/copybara";
  private static final String PROJECT_URL = "https://github.com/google/copybara";
  private static final String ORG = "google";
  private static final String REPO = "copybara";

  @Before
  public void setUp() throws Exception {
    params = new GetCommitHistoryParams(5, 5, 5);
    console = new TestingConsole();
    builder =
        new OptionsBuilder()
            .setOutputRootToTmpDir()
            .setWorkdirToRealTempDir()
            .setConsole(console)
            .setEnvironment(GitTestUtil.getGitEnv().getEnvironment());

    Path credentialsFile = Files.createTempFile("credentials", "test");
    Files.writeString(
        credentialsFile,
        "https://user:SECRET@github.com\nhttps://user:SECRET@ghop.example.com\n");
    builder.git.credentialHelperStorePath = credentialsFile.toString();
    Path repoGitDir = Files.createTempDirectory("TrustValidation-repoGitDir");
    gitRepository = GitRepository.newRepo(true, repoGitDir, GitTestUtil.getGitEnv()).init();
    gitTestUtil = new GitTestUtil(builder);
    gitTestUtil.mockRemoteGitRepos();
  }

  public ApprovalsProvider getApprovalProviderUnderTest(
      GitHubOptions gitHubOptions, String projectUrl) throws Exception {
    return new GitHubPreSubmitApprovalsProvider(
        gitHubOptions,
        new GitHubSecuritySettingsValidator(
            gitHubOptions.newGitHubApiSupplier(projectUrl, null, null), console),
        new GitHubUserApprovalsValidator(
            gitHubOptions.newGitHubApiSupplier(projectUrl, null, null),
            gitHubOptions.newGitHubGraphQlApiSupplier(projectUrl, null, null),
            console,
            params),
        null);
  }

  public ApprovalsProvider getApprovalProviderUnderTest(GitHubOptions gitHubOptions)
      throws Exception {
    return getApprovalProviderUnderTest(gitHubOptions, PROJECT_URL);
  }

  private ImmutableList<ChangeWithApprovals> generateChangeList(
      String project,
      ImmutableMap<String, ImmutableListMultimap<String, String>> labels,
      String... shas)
      throws Exception {
    return generateChangeListWithHost("github.com", project, labels, shas);
  }

  private ImmutableList<ChangeWithApprovals> generateChangeListWithHost(
      String host,
      String project,
      ImmutableMap<String, ImmutableListMultimap<String, String>> labels,
      String... shas)
      throws Exception {
    ImmutableList.Builder<ChangeWithApprovals> changes = ImmutableList.builder();
    GitRepository gitRepositoryLocal = gitRepository;
    for (String sha : shas) {
      GitRevision revision =
          new GitRevision(
              gitRepositoryLocal,
              sha,
              "reviewRef_unused",
              "main",
              labels.getOrDefault(sha, ImmutableListMultimap.of()),
              String.format("https://%s/%s", host, project));
      Change<GitRevision> change =
          new Change<>(
              revision,
              new Author("copybarauthor", "copybaraauthor@google.com"),
              "placeholder message",
              ZonedDateTime.now(ZoneId.of("America/Los_Angeles")),
              ImmutableListMultimap.of());
      ChangeWithApprovals changeWithApprovals = new ChangeWithApprovals(change);
      changes.add(changeWithApprovals);
    }
    return changes.build();
  }

  @Test
  public void testGitHubApprovalsProvider_withEmptyChangeList() throws Exception {
    ApprovalsProvider underTest =
        getApprovalProviderUnderTest(builder.github);
    ImmutableList<ChangeWithApprovals> changes = ImmutableList.of();
    ApprovalsResult approvalsResult =
        underTest.computeApprovals(
            changes,
            /** labelFinder= */
            null, console);
    assertThat(approvalsResult.getChanges()).isEmpty();
  }

  @Test
  public void testGitHubApprovalsProvider_withFullyCompliantChangeListButWithLabelFinder()
      throws Exception {
    gitTestUtil.mockApi(
        eq("GET"),
        eq("https://api.github.com/orgs/google"),
        GitTestUtil.mockResponse("{\"two_factor_requirement_enabled\":true}"));
    gitTestUtil.mockApi(
        eq("GET"),
        eq("https://api.github.com/repos/google/copybara/pulls/1/reviews?per_page=100"),
        GitTestUtil.mockResponse(
            "["
          +    "{"
          +     "\"user\": {"
          +       "\"login\": \"copybarareviewer\""
          +     "},"
          +     "\"commit_id\": \"3368ee55bcad7df67a18b588144e0888d6fa93ac\""
          +    "}"
          + "]"
        )
    );
    gitTestUtil.mockApi(
        eq("POST"),
        eq("https://api.github.com/graphql"),
        GitTestUtil.mockResponse(
           "{"
          + "\"data\": {"
          +   "\"repository\": {"
          +     "\"ref\": {"
          +       "\"target\": {"
          +        "\"id\": \"C_notreadatall\","
          +         "\"history\": {"
          +           "\"nodes\": ["
          +             "{"
          +               "\"id\": \"C_notreadatall\","
          +                "\"oid\": \"3368ee55bcad7df67a18b588144e0888d6fa93ac\","
          +                "\"associatedPullRequests\": {"
          +                  "\"edges\": ["
          +                     "{"
          +                       "\"node\": {"
          +                         "\"headRefOid\": \"3368ee55bcad7df67a18b588144e0888d6fa93ac\","
          +                         "\"title\": \"title place holder\","
          +                           "\"author\": {"
          +                             "\"login\": \"copybaraauthor\""
          +                           "},"
          +                           "\"reviewDecision\": \"APPROVED\","
          +                           "\"latestOpinionatedReviews\": {"
          +                              "\"edges\": ["
          +                                "{"
          +                                 "\"node\": {"
          +                                   "\"author\": {"
          +                                     "\"login\": \"copybarareviewer\""
          +                                   "},"
          +                                   "\"state\": \"APPROVED\","
          +                                   "\"commit\": {"
          +                                     "\"oid\":"
          +                                       "\"3368ee55bcad7df67a18b588144e0888d6fa93ac\""
          +                                   "}"
          +                                 "}"
          +                                "}"
          +                              "]"
          +                            "}"
          +                           "}"
          +                         "}"
          +                       "]"
          +                     "}"
          +                   "}"
          +                 "]"
          +               "}"
          +             "}"
          +           "}"
          +         "}"
          +       "}"
          +     "}"
        ));
    ApprovalsProvider underTest =
        getApprovalProviderUnderTest(builder.github);
    ImmutableListMultimap<String, String> labels =
        ImmutableListMultimap.of(
            GitHubPrOrigin.GITHUB_BASE_BRANCH_SHA1,
            "3368ee55bcad7df67a18b588144e0888d6fa93ac",
            GitHubPrOrigin.GITHUB_BASE_BRANCH,
            "main",
            GitHubPrOrigin.GITHUB_PR_NUMBER_LABEL,
            "1",
            GitHubPrOrigin.GITHUB_PR_HEAD_SHA,
            "3368ee55bcad7df67a18b588144e0888d6fa93ac",
            GitHubPrOrigin.GITHUB_PR_USER,
            "copybaraauthor");
    ImmutableList<ChangeWithApprovals> changes =
        generateChangeList(
            "google/copybara",
            ImmutableMap.of("3368ee55bcad7df67a18b588144e0888d6fa93ac", ImmutableListMultimap.of()),
            "3368ee55bcad7df67a18b588144e0888d6fa93ac");
    ApprovalsResult approvalsResult =
        underTest.computeApprovals(
            changes,
            /** labelFinder= */
            (label) -> labels.get(label),
            console);
    assertThat(approvalsResult.getChanges()).isNotEmpty();
    assertThat(Iterables.getOnlyElement(approvalsResult.getChanges()).getPredicates())
        .containsExactly(
            new StatementPredicate(
                GitHubSecuritySettingsValidator.TWO_FACTOR_PREDICATE_TYPE,
                "Whether the organization that the change originated from has two factor"
                    + " authentication requirement enabled.",
                Iterables.getLast(changes).getChange().getRevision().getUrl()),
            new UserPredicate(
                "copybaraauthor",
                UserPredicate.UserPredicateType.OWNER,
                Iterables.getLast(changes).getChange().getRevision().getUrl(),
                "GitHub user 'copybaraauthor' authored change with sha"
                    + " '3368ee55bcad7df67a18b588144e0888d6fa93ac'."),
            new UserPredicate(
                "copybarareviewer",
                UserPredicate.UserPredicateType.LGTM,
                Iterables.getLast(changes).getChange().getRevision().getUrl(),
                "GitHub user 'copybarareviewer' approved change with sha"
                    + " '3368ee55bcad7df67a18b588144e0888d6fa93ac'."));
  }

  @Test
  public void testGitHubApprovalsProvider_withFullyCompliantChangeList() throws Exception {
    gitTestUtil.mockApi(
        eq("GET"),
        eq("https://api.github.com/orgs/google"),
        GitTestUtil.mockResponse("{\"two_factor_requirement_enabled\":true}"));
    gitTestUtil.mockApi(
        eq("GET"),
        eq("https://api.github.com/repos/google/copybara/pulls/1/reviews?per_page=100"),
        GitTestUtil.mockResponse(
            "["
          +    "{"
          +     "\"user\": {"
          +       "\"login\": \"copybarareviewer\""
          +     "},"
          +     "\"commit_id\": \"3368ee55bcad7df67a18b588144e0888d6fa93ac\""
          +    "}"
          + "]" 
        )
    );
    gitTestUtil.mockApi(
        eq("POST"),
        eq("https://api.github.com/graphql"),
        GitTestUtil.mockResponse(
           "{"
          + "\"data\": {"
          +   "\"repository\": {"
          +     "\"ref\": {"
          +       "\"target\": {"
          +        "\"id\": \"C_notreadatall\","
          +         "\"history\": {"
          +           "\"nodes\": ["
          +             "{"
          +               "\"id\": \"C_notreadatall\","
          +                "\"oid\": \"3368ee55bcad7df67a18b588144e0888d6fa93ac\","
          +                "\"associatedPullRequests\": {"
          +                  "\"edges\": ["
          +                     "{"
          +                       "\"node\": {"
          +                         "\"headRefOid\": \"3368ee55bcad7df67a18b588144e0888d6fa93ac\","
          +                         "\"title\": \"title place holder\","
          +                           "\"author\": {"
          +                             "\"login\": \"copybaraauthor\""
          +                           "},"
          +                           "\"reviewDecision\": \"APPROVED\","
          +                           "\"latestOpinionatedReviews\": {"
          +                              "\"edges\": ["
          +                                "{"
          +                                 "\"node\": {"
          +                                   "\"author\": {"
          +                                     "\"login\": \"copybarareviewer\""
          +                                   "},"
          +                                   "\"state\": \"APPROVED\","
          +                                   "\"commit\": {"
          +                                     "\"oid\":"
          +                                       "\"3368ee55bcad7df67a18b588144e0888d6fa93ac\""
          +                                   "}"
          +                                 "}"
          +                                "}"
          +                              "]"
          +                            "}"
          +                           "}"
          +                         "}"
          +                       "]"
          +                     "}"
          +                   "}"
          +                 "]"
          +               "}"
          +             "}"
          +           "}"
          +         "}"
          +       "}"
          +     "}"
        ));
    ApprovalsProvider underTest =
        getApprovalProviderUnderTest(builder.github);
    ImmutableListMultimap<String, String> labels =
        ImmutableListMultimap.of(
            GitHubPrOrigin.GITHUB_BASE_BRANCH_SHA1,
            "3368ee55bcad7df67a18b588144e0888d6fa93ac",
            GitHubPrOrigin.GITHUB_BASE_BRANCH,
            "main",
            GitHubPrOrigin.GITHUB_PR_NUMBER_LABEL,
            "1",
            GitHubPrOrigin.GITHUB_PR_HEAD_SHA,
            "3368ee55bcad7df67a18b588144e0888d6fa93ac",
            GitHubPrOrigin.GITHUB_PR_USER,
            "copybaraauthor");
    ImmutableList<ChangeWithApprovals> changes =
        generateChangeList(
            "google/copybara",
            ImmutableMap.of("3368ee55bcad7df67a18b588144e0888d6fa93ac", labels),
            "3368ee55bcad7df67a18b588144e0888d6fa93ac");
    ApprovalsResult approvalsResult =
        underTest.computeApprovals(
            changes,
            /** labelFinder= */
            null, console);
    assertThat(approvalsResult.getChanges()).isNotEmpty();
    assertThat(Iterables.getOnlyElement(approvalsResult.getChanges()).getPredicates())
        .containsExactly(
            new StatementPredicate(
                GitHubSecuritySettingsValidator.TWO_FACTOR_PREDICATE_TYPE,
                "Whether the organization that the change originated from has two factor"
                    + " authentication requirement enabled.",
                Iterables.getLast(changes).getChange().getRevision().getUrl()),
            new UserPredicate(
                "copybaraauthor",
                UserPredicate.UserPredicateType.OWNER,
                Iterables.getLast(changes).getChange().getRevision().getUrl(),
                "GitHub user 'copybaraauthor' authored change with sha"
                    + " '3368ee55bcad7df67a18b588144e0888d6fa93ac'."),
            new UserPredicate(
                "copybarareviewer",
                UserPredicate.UserPredicateType.LGTM,
                Iterables.getLast(changes).getChange().getRevision().getUrl(),
                "GitHub user 'copybarareviewer' approved change with sha"
                    + " '3368ee55bcad7df67a18b588144e0888d6fa93ac'."));
  }

  @Test
  public void
      testGitHubApprovalsProvider_withFullyCompliantOrgSettingsButNoApprovalAtPullRequestHead()
          throws Exception {
    gitTestUtil.mockApi(
        eq("GET"),
        eq("https://api.github.com/orgs/google"),
        GitTestUtil.mockResponse("{\"two_factor_requirement_enabled\":true}"));
    gitTestUtil.mockApi(
        eq("GET"),
        eq("https://api.github.com/repos/google/copybara/pulls/1/reviews?per_page=100"),
        GitTestUtil.mockResponse(
            "["
          +    "{"
          +     "\"user\": {"
          +       "\"login\": \"copybarareviewer\""
          +     "},"
          +     "\"commit_id\": \"thisisnothead\""
          +    "}"
          + "]" 
        )
    );
    gitTestUtil.mockApi(
        eq("POST"),
        eq("https://api.github.com/graphql"),
        GitTestUtil.mockResponse(
           "{"
          + "\"data\": {"
          +   "\"repository\": {"
          +     "\"ref\": {"
          +       "\"target\": {"
          +        "\"id\": \"C_notreadatall\","
          +         "\"history\": {"
          +           "\"nodes\": ["
          +             "{"
          +               "\"id\": \"C_notreadatall\","
          +                "\"oid\": \"5a4c8dae133a7e12407449296b06a9a4f09443d3\","
          +                "\"associatedPullRequests\": {"
          +                  "\"edges\": ["
          +                     "{"
          +                       "\"node\": {"
          +                         "\"title\": \"title place holder\","
          +                           "\"author\": {"
          +                             "\"login\": \"copybaraauthor\""
          +                           "},"
          +                           "\"reviewDecision\": \"APPROVED\","
          +                           "\"latestOpinionatedReviews\": {"
          +                              "\"edges\": ["
          +                                "{"
          +                                 "\"node\": {"
          +                                   "\"author\": {"
          +                                     "\"login\": \"copybarareviewer\""
          +                                   "},"
          +                                   "\"state\": \"APPROVED\""
          +                                 "}"
          +                                "}"
          +                              "]"
          +                            "}"
          +                           "}"
          +                         "}"
          +                       "]"
          +                     "}"
          +                   "}"
          +                 "]"
          +               "}"
          +             "}"
          +           "}"
          +         "}"
          +       "}"
          +     "}"
        ));
    ApprovalsProvider underTest =
        getApprovalProviderUnderTest(builder.github);
    ImmutableListMultimap<String, String> labels =
        ImmutableListMultimap.of(
            GitHubPrOrigin.GITHUB_BASE_BRANCH_SHA1,
            "5a4c8dae133a7e12407449296b06a9a4f09443d3",
            GitHubPrOrigin.GITHUB_BASE_BRANCH,
            "main",
            GitHubPrOrigin.GITHUB_PR_NUMBER_LABEL,
            "1",
            GitHubPrOrigin.GITHUB_PR_HEAD_SHA,
            "3368ee55bcad7df67a18b588144e0888d6fa93ac",
            GitHubPrOrigin.GITHUB_PR_USER,
            "copybaraauthor");
    ImmutableList<ChangeWithApprovals> changes =
        generateChangeList(
            "google/copybara",
            ImmutableMap.of("3368ee55bcad7df67a18b588144e0888d6fa93ac", labels),
            "3368ee55bcad7df67a18b588144e0888d6fa93ac",
            "5a4c8dae133a7e12407449296b06a9a4f09443d3");
    ApprovalsResult approvalsResult =
        underTest.computeApprovals(
            changes,
            /** labelFinder= */
            null, console);
    assertThat(approvalsResult.getChanges().size()).isEqualTo(changes.size());
    assertThat(Iterables.getFirst(approvalsResult.getChanges(), null).getPredicates())
        .containsExactly(
            new StatementPredicate(
                GitHubSecuritySettingsValidator.TWO_FACTOR_PREDICATE_TYPE,
                "Whether the organization that the change originated from has two factor"
                    + " authentication requirement enabled.",
                Iterables.getLast(changes).getChange().getRevision().getUrl()),
            new UserPredicate(
                "copybaraauthor",
                UserPredicate.UserPredicateType.OWNER,
                Iterables.getLast(changes).getChange().getRevision().getUrl(),
                "GitHub user 'copybaraauthor' authored change with sha"
                    + " '3368ee55bcad7df67a18b588144e0888d6fa93ac'."));

    assertThat(Iterables.getLast(approvalsResult.getChanges()).getPredicates())
        .containsExactly(
            new StatementPredicate(
                GitHubSecuritySettingsValidator.TWO_FACTOR_PREDICATE_TYPE,
                "Whether the organization that the change originated from has two factor"
                    + " authentication requirement enabled.",
                Iterables.getLast(changes).getChange().getRevision().getUrl()),
            new UserPredicate(
                "copybaraauthor",
                UserPredicate.UserPredicateType.OWNER,
                Iterables.getLast(changes).getChange().getRevision().getUrl(),
                "GitHub user 'copybaraauthor' authored change with sha"
                    + " '5a4c8dae133a7e12407449296b06a9a4f09443d3'."),
            new UserPredicate(
                "copybarareviewer",
                UserPredicate.UserPredicateType.LGTM,
                Iterables.getLast(changes).getChange().getRevision().getUrl(),
                "GitHub user 'copybarareviewer' approved change with sha"
                    + " '5a4c8dae133a7e12407449296b06a9a4f09443d3'."));
  }

  @Test
  public void validateChanges_withUnTrustWorthyOrgAndRepoSettings() throws Exception {
    gitTestUtil.mockApi(
        "GET",
        "https://api.github.com/orgs/google",
        GitTestUtil.mockResponse("{\"two_factor_requirement_enabled\":false}"));
    gitTestUtil.mockApi(
        eq("GET"),
        eq("https://api.github.com/repos/google/copybara/pulls/1/reviews?per_page=100"),
        GitTestUtil.mockResponse(
            "["
          +    "{"
          +     "\"user\": {"
          +       "\"login\": \"copybarareviewer\""
          +     "},"
          +     "\"commit_id\": \"3368ee55bcad7df67a18b588144e0888d6fa93ac\""
          +    "}"
          + "]" 
        )
    );
    gitTestUtil.mockApi(
        eq("POST"),
        eq("https://api.github.com/graphql"),
        GitTestUtil.mockResponse(
           "{"
          + "\"data\": {"
          +   "\"repository\": {"
          +     "\"ref\": {"
          +       "\"target\": {"
          +        "\"id\": \"C_notreadatall\","
          +         "\"history\": {"
          +           "\"nodes\": ["
          +             "{"
          +               "\"id\": \"C_notreadatall\","
          +                "\"oid\": \"3368ee55bcad7df67a18b588144e0888d6fa93ac\","
          +                "\"associatedPullRequests\": {"
          +                  "\"edges\": ["
          +                     "{"
          +                       "\"node\": {"
          +                         "\"title\": \"title place holder\","
          +                           "\"author\": {"
          +                             "\"login\": \"copybaraauthor\""
          +                           "},"
          +                           "\"reviewDecision\": \"APPROVED\","
          +                           "\"latestOpinionatedReviews\": {"
          +                              "\"edges\": ["
          +                                "{"
          +                                 "\"node\": {"
          +                                   "\"author\": {"
          +                                     "\"login\": \"copybarareviewer\""
          +                                   "},"
          +                                   "\"state\": \"APPROVED\""
          +                                 "}"
          +                                "}"
          +                              "]"
          +                            "}"
          +                           "}"
          +                         "}"
          +                       "]"
          +                     "}"
          +                   "}"
          +                 "]"
          +               "}"
          +             "}"
          +           "}"
          +         "}"
          +       "}"
          +     "}"
    ));
    ApprovalsProvider underTest = getApprovalProviderUnderTest(builder.github);
    ImmutableListMultimap<String, String> labels =
        ImmutableListMultimap.of(
            GitHubPrOrigin.GITHUB_BASE_BRANCH_SHA1,
            "3368ee55bcad7df67a18b588144e0888d6fa93ac",
            GitHubPrOrigin.GITHUB_BASE_BRANCH,
            "main",
            GitHubPrOrigin.GITHUB_PR_NUMBER_LABEL,
            "1",
            GitHubPrOrigin.GITHUB_PR_HEAD_SHA,
            "3368ee55bcad7df67a18b588144e0888d6fa93ac",
            GitHubPrOrigin.GITHUB_PR_USER,
            "copybaraauthor");
    ImmutableList<ChangeWithApprovals> changes =
        generateChangeList(
            "google/copybara",
            ImmutableMap.of("3368ee55bcad7df67a18b588144e0888d6fa93ac", labels),
            "3368ee55bcad7df67a18b588144e0888d6fa93ac");
    ApprovalsResult approvalsResult =
        underTest.computeApprovals(
            changes,
            /** labelFinder= */
            null, console);
    assertThat(approvalsResult.getChanges().size()).isEqualTo(changes.size());
    assertThat(Iterables.getLast(approvalsResult.getChanges()).getPredicates())
        .containsExactly(
            new UserPredicate(
                "copybaraauthor",
                UserPredicate.UserPredicateType.OWNER,
                Iterables.getLast(changes).getChange().getRevision().getUrl(),
                "GitHub user 'copybaraauthor' authored change with sha"
                    + " '3368ee55bcad7df67a18b588144e0888d6fa93ac'."),
            new UserPredicate(
                "copybarareviewer",
                UserPredicate.UserPredicateType.LGTM,
                Iterables.getLast(changes).getChange().getRevision().getUrl(),
                "GitHub user 'copybarareviewer' approved change with sha"
                    + " '3368ee55bcad7df67a18b588144e0888d6fa93ac'."));
  }

  @Test
  public void testGitHubApprovalsProvider_withCustomHost() throws Exception {
    String customHost = "ghop.example.com";
    String customUrl = "https://" + customHost + "/google/copybara";
    gitTestUtil.mockApi(
        eq("GET"),
        eq("https://" + customHost + "/api/v3/orgs/google"),
        GitTestUtil.mockResponse("{\"two_factor_requirement_enabled\":true}"));
    gitTestUtil.mockApi(
        eq("GET"),
        eq("https://" + customHost + "/api/v3/repos/google/copybara/pulls/1/reviews?per_page=100"),
        GitTestUtil.mockResponse(
            """
            [
              {
                "user": {
                  "login": "copybaraprreviewer"
                },
                "state": "APPROVED",
                "commit_id": "3368ee55bcad7df67a18b588144e0888d6fa93ac"
              }
            ]
            """));
    gitTestUtil.mockApi(
        eq("POST"),
        eq("https://" + customHost + "/api/v3/graphql"),
        GitTestUtil.mockResponse(
            """
            {
              "data": {
                "repository": {
                  "ref": {
                    "target": {
                      "id": "C_notreadatall",
                      "history": {
                        "nodes": [
                          {
                            "id": "C_notreadatall",
                            "oid": "5a4c8dae133a7e12407449296b06a9a4f09443d3",
                            "associatedPullRequests": {
                              "edges": [
                                {
                                  "node": {
                                    "title": "title place holder",
                                    "author": {
                                      "login": "copybaraauthor"
                                    },
                                    "reviewDecision": "APPROVED",
                                    "latestOpinionatedReviews": {
                                      "edges": [
                                        {
                                          "node": {
                                            "author": {
                                              "login": "copybarareviewer"
                                            },
                                            "state": "APPROVED"
                                          }
                                        }
                                      ]
                                    }
                                  }
                                }
                              ]
                            }
                          }
                        ]
                      }
                    }
                  }
                }
              }
            }
            """));
    ApprovalsProvider underTest = getApprovalProviderUnderTest(builder.github, customUrl);
    ImmutableListMultimap<String, String> labels =
        ImmutableListMultimap.of(
            GitHubPrOrigin.GITHUB_BASE_BRANCH_SHA1,
            "5a4c8dae133a7e12407449296b06a9a4f09443d3",
            GitHubPrOrigin.GITHUB_BASE_BRANCH,
            "main",
            GitHubPrOrigin.GITHUB_PR_NUMBER_LABEL,
            "1",
            GitHubPrOrigin.GITHUB_PR_HEAD_SHA,
            "3368ee55bcad7df67a18b588144e0888d6fa93ac",
            GitHubPrOrigin.GITHUB_PR_USER,
            "copybaraauthor");
    ImmutableList<ChangeWithApprovals> changes =
        generateChangeListWithHost(
            customHost,
            "google/copybara",
            ImmutableMap.of("3368ee55bcad7df67a18b588144e0888d6fa93ac", labels),
            "3368ee55bcad7df67a18b588144e0888d6fa93ac",
            "5a4c8dae133a7e12407449296b06a9a4f09443d3");
    ApprovalsResult approvalsResult =
        underTest.computeApprovals(changes, /* labelFinder= */ null, console);
    assertThat(approvalsResult.getChanges()).hasSize(changes.size());
    assertThat(Iterables.getFirst(approvalsResult.getChanges(), null).getPredicates())
        .containsExactly(
            new StatementPredicate(
                GitHubSecuritySettingsValidator.TWO_FACTOR_PREDICATE_TYPE,
                "Whether the organization that the change originated from has two factor"
                    + " authentication requirement enabled.",
                customUrl),
            new UserPredicate(
                "copybaraprreviewer",
                UserPredicate.UserPredicateType.LGTM,
                customUrl,
                "GitHub user 'copybaraprreviewer' approved pull request associated with commit sha"
                    + " '3368ee55bcad7df67a18b588144e0888d6fa93ac' at HEAD"),
            new UserPredicate(
                "copybaraauthor",
                UserPredicate.UserPredicateType.OWNER,
                customUrl,
                "GitHub user 'copybaraauthor' authored change with sha"
                    + " '3368ee55bcad7df67a18b588144e0888d6fa93ac'."));
    assertThat(Iterables.getLast(approvalsResult.getChanges()).getPredicates())
        .containsExactly(
            new StatementPredicate(
                GitHubSecuritySettingsValidator.TWO_FACTOR_PREDICATE_TYPE,
                "Whether the organization that the change originated from has two factor"
                    + " authentication requirement enabled.",
                customUrl),
            new UserPredicate(
                "copybaraauthor",
                UserPredicate.UserPredicateType.OWNER,
                customUrl,
                "GitHub user 'copybaraauthor' authored change with sha"
                    + " '5a4c8dae133a7e12407449296b06a9a4f09443d3'."),
            new UserPredicate(
                "copybarareviewer",
                UserPredicate.UserPredicateType.LGTM,
                customUrl,
                "GitHub user 'copybarareviewer' approved change with sha"
                    + " '5a4c8dae133a7e12407449296b06a9a4f09443d3'."));
  }

  @Test
  public void testPresubmitApprovals_latestOpinionatedReviewSupersedesApproval() throws Exception {
    gitTestUtil.mockApi(
        eq("GET"),
        eq("https://api.github.com/orgs/google"),
        GitTestUtil.mockResponse("{\"two_factor_requirement_enabled\":true}"));
    gitTestUtil.mockApi(
        eq("GET"),
        eq("https://api.github.com/repos/google/copybara/pulls/1/reviews?per_page=100"),
        GitTestUtil.mockResponse(
            "["
                + "{\"user\":{\"login\":\"revoked_reviewer\"},\"state\":\"APPROVED\","
                + "\"commit_id\":\"3368ee55bcad7df67a18b588144e0888d6fa93ac\"},"
                + "{\"user\":{\"login\":\"revoked_reviewer\"},\"state\":\"CHANGES_REQUESTED\","
                + "\"commit_id\":\"3368ee55bcad7df67a18b588144e0888d6fa93ac\"},"
                + "{\"user\":{\"login\":\"kept_reviewer\"},\"state\":\"APPROVED\","
                + "\"commit_id\":\"3368ee55bcad7df67a18b588144e0888d6fa93ac\"},"
                + "{\"user\":{\"login\":\"kept_reviewer\"},\"state\":\"COMMENTED\","
                + "\"commit_id\":\"3368ee55bcad7df67a18b588144e0888d6fa93ac\"}"
                + "]"));
    ApprovalsProvider underTest = getApprovalProviderUnderTest(builder.github);
    ImmutableListMultimap<String, String> labels =
        ImmutableListMultimap.of(
            GitHubPrOrigin.GITHUB_BASE_BRANCH_SHA1,
            "5a4c8dae133a7e12407449296b06a9a4f09443d3",
            GitHubPrOrigin.GITHUB_BASE_BRANCH,
            "main",
            GitHubPrOrigin.GITHUB_PR_NUMBER_LABEL,
            "1",
            GitHubPrOrigin.GITHUB_PR_HEAD_SHA,
            "3368ee55bcad7df67a18b588144e0888d6fa93ac",
            GitHubPrOrigin.GITHUB_PR_USER,
            "copybaraauthor");
    ImmutableList<ChangeWithApprovals> changes =
        generateChangeList(
            "google/copybara",
            ImmutableMap.of("3368ee55bcad7df67a18b588144e0888d6fa93ac", labels),
            "3368ee55bcad7df67a18b588144e0888d6fa93ac");
    ApprovalsResult approvalsResult =
        underTest.computeApprovals(changes, /* labelFinder= */ null, console);
    assertThat(Iterables.getOnlyElement(approvalsResult.getChanges()).getPredicates())
        .containsExactly(
            new StatementPredicate(
                GitHubSecuritySettingsValidator.TWO_FACTOR_PREDICATE_TYPE,
                "Whether the organization that the change originated from has two factor"
                    + " authentication requirement enabled.",
                PROJECT_URL),
            new UserPredicate(
                "kept_reviewer",
                UserPredicate.UserPredicateType.LGTM,
                PROJECT_URL,
                "GitHub user 'kept_reviewer' approved pull request associated with commit sha"
                    + " '3368ee55bcad7df67a18b588144e0888d6fa93ac' at HEAD"),
            new UserPredicate(
                "copybaraauthor",
                UserPredicate.UserPredicateType.OWNER,
                PROJECT_URL,
                "GitHub user 'copybaraauthor' authored change with sha"
                    + " '3368ee55bcad7df67a18b588144e0888d6fa93ac'."));
  }
}