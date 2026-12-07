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
import static com.google.common.truth.Truth.assertWithMessage;
import static com.google.copybara.testing.FileSubjects.assertThatPath;
import static com.google.copybara.testing.git.GitTestUtil.writeFile;
import static com.google.copybara.util.Glob.createGlob;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;

import com.google.api.client.http.HttpTransport;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableMultimap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSetMultimap;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.copybara.ChangeVisitable.VisitResult;
import com.google.copybara.ModuleSet;
import com.google.copybara.Origin.Reader;
import com.google.copybara.Origin.Reader.ChangesResponse;
import com.google.copybara.Origin.Reader.ChangesResponse.EmptyReason;
import com.google.copybara.TransformWork;
import com.google.copybara.Workflow;
import com.google.copybara.approval.ApprovalsProvider;
import com.google.copybara.approval.ApprovalsProvider.ApprovalsResult;
import com.google.copybara.approval.ChangeWithApprovals;
import com.google.copybara.approval.StatementPredicate;
import com.google.copybara.approval.UserPredicate;
import com.google.copybara.authoring.Author;
import com.google.copybara.authoring.Authoring;
import com.google.copybara.authoring.Authoring.AuthoringMappingMode;
import com.google.copybara.config.LabelsAwareModule;
import com.google.copybara.exception.CannotResolveRevisionException;
import com.google.copybara.exception.EmptyChangeException;
import com.google.copybara.exception.RepoException;
import com.google.copybara.exception.ValidationException;
import com.google.copybara.git.GitCredential.UserPassword;
import com.google.copybara.git.GitRevision.GitHashAlgorithm;
import com.google.copybara.revision.Change;
import com.google.copybara.revision.Changes;
import com.google.copybara.revision.Revision;
import com.google.copybara.testing.OptionsBuilder;
import com.google.copybara.testing.RecordsProcessCallDestination;
import com.google.copybara.testing.RecordsProcessCallDestination.ProcessedChange;
import com.google.copybara.testing.SkylarkTestExecutor;
import com.google.copybara.testing.TransformWorks;
import com.google.copybara.testing.git.GitApiMockHttpTransport;
import com.google.copybara.testing.git.GitTestUtil;
import com.google.copybara.util.FileUtil;
import com.google.copybara.util.Glob;
import com.google.copybara.util.console.Message;
import com.google.copybara.util.console.Message.MessageType;
import com.google.copybara.util.console.testing.TestingConsole;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(TestParameterInjector.class)
public class GitOriginTest {

  @TestParameter private GitHashAlgorithm repoFormat;

  private static final String COMMIT_TIME = "2037-02-16T13:00:00Z";
  private String url;
  private String ref;
  private GitOrigin origin;
  private Path remote;
  private Path checkoutDir;
  private String firstCommitRef;
  private OptionsBuilder options;
  private GitRepository repo;
  private final Authoring authoring = new Authoring(new Author("foo", "default@example.com"),
      AuthoringMappingMode.PASS_THRU, ImmutableSet.of());
  private Glob originFiles;
  private String moreOriginArgs;
  private TestingConsole console;
  private SkylarkTestExecutor skylark;
  private String defaultBranch;

  @Before
  public void setup() throws Exception {
    console = new TestingConsole();
    options = new OptionsBuilder()
        .setConsole(console)
        .setOutputRootToTmpDir();

    skylark = new SkylarkTestExecutor(options);
    // Pass custom HOME directory so that we run an hermetic test and we
    // can add custom configuration to $HOME/.gitconfig.
    Path userHomeForTest = Files.createTempDirectory("home");
    options.setEnvironment(GitTestUtil.getGitEnv().getEnvironment());
    options.setHomeDir(userHomeForTest.toString());

    createTestRepo(Files.createTempDirectory("remote"));
    checkoutDir = Files.createTempDirectory("checkout");

    url = "file://" + remote.toFile().getAbsolutePath();
    ref = "other";
    moreOriginArgs = "";

    origin = origin();

    writeFile(remote, "test.txt", "some content");
    defaultBranch = repo.simpleCommand("symbolic-ref", "--short", "HEAD")
        .getStdout().trim();
    repo.add().files("test.txt").run();
    git("commit", "-m", "first file", "--date", COMMIT_TIME);
    firstCommitRef = repo.parseRef("HEAD");

    originFiles = Glob.ALL_FILES;
  }

  private void createTestRepo(Path folder) throws Exception {
    remote = folder;
    repo =
        GitRepository.newRepo(
                /*verbose*/ true, remote, new GitEnvironment(options.general.getEnvironment()))
            .init(repoFormat);
  }

  private Reader<GitRevision> newReader() {
    return origin.newReader(originFiles, authoring);
  }

  private GitOrigin origin() throws ValidationException {
    return skylark.eval(
        "result",
        """
        result = git.origin(
            url = '%s',
            ref = '%s',
            %s
        )\
        """
            .formatted(url, ref, moreOriginArgs));
  }

  private String git(String... params) throws RepoException {
    return repo.git(remote, params).getStdout();
  }

  @Test
  public void testGitOrigin() throws Exception {
    origin =
        skylark.eval(
            "result",
            """
            result = git.origin(
                url = 'https://github.com/google/copybara',
                ref = 'main',
                repo_id = '123456789',
            )
            """);
    assertThat(origin.toString())
        .isEqualTo(
            "GitOrigin{"
                + "repoUrl=https://github.com/google/copybara, "
                + "ref=main, "
                + "repoType=GIT, "
                + "primaryBranchMigrationMode=false, "
                + "repoId=123456789"
                + "}");
  }

  @Test
  public void cachedBareRepoForUrl_mismatchHashAlgorithm_reinitializesCache() throws Exception {
    // Set up remote repo to use sha256.
    Path remoteSha256 = Files.createTempDirectory("remoteSha256");
    GitRepository repoSha256 =
        GitRepository.newRepo(
                /* verbose= */ true,
                remoteSha256,
                new GitEnvironment(options.general.getEnvironment()))
            .init(GitHashAlgorithm.SHA256);
    writeFile(remoteSha256, "test.txt", "some content");
    repoSha256.add().files("test.txt").run();
    repoSha256.simpleCommand("commit", "-m", "first file", "--date", COMMIT_TIME);
    String branch = repoSha256.simpleCommand("symbolic-ref", "--short", "HEAD").getStdout().trim();

    // Simulate existing local cache for this URL was initialized as sha1.
    String urlSha256 = "file://" + remoteSha256.toFile().getAbsolutePath();
    GitRepository cachedRepo = options.git.cachedBareRepoForUrl(urlSha256);
    FileUtil.deleteRecursively(cachedRepo.getGitDir());
    cachedRepo.init(GitHashAlgorithm.SHA1, options.git.gitRefFormat);

    // origin.resolve() should trigger cache validation and wipe/re-init as sha256
    origin =
        skylark.eval(
            "result",
            String.format(
                """
                result = git.origin(
                    url = '%s',
                    ref = '%s',
                )\
                """,
                urlSha256, branch));
    origin.resolve(branch);

    GitRepository updatedCachedRepo = options.git.cachedBareRepoForUrl(urlSha256);
    assertThat(
            updatedCachedRepo.simpleCommand("config", "extensions.objectFormat").getStdout().trim())
        .isEqualTo("sha256");
  }

  @Test
  public void cachedBareRepoForUrl_mismatchHashAlgorithm_reinitializesCache_sha256ToSha1()
      throws Exception {
    // Set up remote repo to use sha1.
    Path remoteSha1 = Files.createTempDirectory("remoteSha1");
    GitRepository repoSha1 =
        GitRepository.newRepo(
                /* verbose= */ true,
                remoteSha1,
                new GitEnvironment(options.general.getEnvironment()))
            .init(GitHashAlgorithm.SHA1);
    writeFile(remoteSha1, "test.txt", "some content");
    repoSha1.add().files("test.txt").run();
    repoSha1.simpleCommand("commit", "-m", "first file", "--date", COMMIT_TIME);
    String branch = repoSha1.simpleCommand("symbolic-ref", "--short", "HEAD").getStdout().trim();

    // Simulate existing local cache for this URL was initialized as sha256.
    String urlSha1 = "file://" + remoteSha1.toFile().getAbsolutePath();
    GitRepository cachedRepo = options.git.cachedBareRepoForUrl(urlSha1);
    FileUtil.deleteRecursively(cachedRepo.getGitDir());
    cachedRepo.init(GitHashAlgorithm.SHA256, options.git.gitRefFormat);

    // origin.resolve() should trigger cache validation and wipe/re-init as sha1
    origin =
        skylark.eval(
            "result",
            String.format(
                """
                result = git.origin(
                    url = '%s',
                    ref = '%s',
                )\
                """,
                urlSha1, branch));
    origin.resolve(branch);

    GitRepository updatedCachedRepo = options.git.cachedBareRepoForUrl(urlSha1);
    // Config should not have objectFormat set (defaults to sha1)
    assertThrows(
        RepoException.class,
        () -> updatedCachedRepo.simpleCommand("config", "extensions.objectFormat"));
  }

  @Test
  public void cachedBareRepoForUrl_nullFetchUrl_keepsExistingCache() throws Exception {
    Path remote = Files.createTempDirectory("remote");
    GitRepository repo =
        GitRepository.newRepo(
                /* verbose= */ true, remote, new GitEnvironment(options.general.getEnvironment()))
            .init(GitHashAlgorithm.SHA1);
    writeFile(remote, "test.txt", "some content");
    repo.add().files("test.txt").run();
    repo.simpleCommand("commit", "-m", "first file", "--date", COMMIT_TIME);

    // Simulate existing local cache for this URL was initialized as sha256.
    String url = "file://" + remote.toFile().getAbsolutePath();
    GitRepository cachedRepo = options.git.cachedBareRepoForUrl(url, /* fetchUrl= */ (String) null);
    FileUtil.deleteRecursively(cachedRepo.getGitDir());
    cachedRepo.init(GitHashAlgorithm.SHA256, options.git.gitRefFormat);

    // Resolving cachedBareRepoForUrl using null fetchUrl
    GitRepository updatedCachedRepo =
        options.git.cachedBareRepoForUrl(url, /* fetchUrl= */ (String) null);
    // Cache format should still be sha256 (not wiped or re-initialized because fetchUrl is null)
    assertThat(
            updatedCachedRepo.simpleCommand("config", "extensions.objectFormat").getStdout().trim())
        .isEqualTo("sha256");
  }

  @Test
  public void cachedBareRepoForUrl_remoteFormatResolvingFails_keepsExistingCache()
      throws Exception {
    Path remote = Files.createTempDirectory("remote");
    GitRepository repo =
        GitRepository.newRepo(
                /* verbose= */ true, remote, new GitEnvironment(options.general.getEnvironment()))
            .init(GitHashAlgorithm.SHA1);
    writeFile(remote, "test.txt", "some content");
    repo.add().files("test.txt").run();
    repo.simpleCommand("commit", "-m", "first file", "--date", COMMIT_TIME);

    // Simulate existing local cache for this URL was initialized as sha256.
    String url = "file://" + remote.toFile().getAbsolutePath();
    GitRepository cachedRepo = options.git.cachedBareRepoForUrl(url);
    FileUtil.deleteRecursively(cachedRepo.getGitDir());
    cachedRepo.init(GitHashAlgorithm.SHA256, options.git.gitRefFormat);

    // Resolving using an invalid fetchUrl that throws RepoException
    GitRepository updatedCachedRepo =
        options.git.cachedBareRepoForUrl(
            url, /* fetchUrl= */ "file:///invalid/path/does/not/exist");
    // Cache format should still be sha256 (not wiped or re-initialized because query remote format
    // failed)
    assertThat(
            updatedCachedRepo.simpleCommand("config", "extensions.objectFormat").getStdout().trim())
        .isEqualTo("sha256");
  }

  @Test
  public void testApprovalsProvider() throws Exception {
    ApprovalsProvider provider = mock(ApprovalsProvider.class);
    options.gitOrigin.approvalsProvider = provider;

    origin =
        skylark.eval(
            "result",
            """
            result = git.origin(
                url = 'https://my-server.org/copybara',
                ref = 'main',
            )\
            """);
    assertThat(origin.getApprovalsProvider()).isEqualTo(provider);
  }

  @Test
  public void testApprovalsProviderBinding_forGitHubPostSubmitOrigin() throws Exception {
    origin =
        skylark.eval(
            "result",
            """
            result = git.github_origin(
                url = 'https://github.com/google/copybara',
                ref = 'main',
            )
            """);
    assertThat(origin.getApprovalsProvider()).isInstanceOf(GitHubPostSubmitApprovalsProvider.class);
  }

  @Test
  public void testApprovalsProviderBinding_forCustomHostGitHubPostSubmitOrigin() throws Exception {
    String customHost = "ghop.example.com";
    String customUrl = "https://" + customHost + "/google/copybara";
    Path credentialsFile = Files.createTempFile("credentials", "test");
    Files.writeString(credentialsFile, "https://user:SECRET@" + customHost + "\n");
    options.git.credentialHelperStorePath = credentialsFile.toString();
    GitTestUtil gitTestUtil = new GitTestUtil(options);
    gitTestUtil.mockRemoteGitRepos();
    gitTestUtil.mockApi(
        eq("GET"),
        eq("https://" + customHost + "/api/v3/orgs/google"),
        GitTestUtil.mockResponse("{\"two_factor_requirement_enabled\":true}"));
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
                            "oid": "3368ee55bcad7df67a18b588144e0888d6fa93ac",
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
    origin =
        skylark.eval(
            "result",
            String.format(
                """
                result = git.github_origin(
                    url = '%s',
                    ref = 'main',
                    github_host_name = '%s',
                )
                """,
                customUrl, customHost));
    GitRevision revision =
        new GitRevision(
            repo,
            "3368ee55bcad7df67a18b588144e0888d6fa93ac",
            "reviewRef_unused",
            "main",
            ImmutableListMultimap.of(),
            customUrl);
    ChangeWithApprovals change =
        new ChangeWithApprovals(
            new Change<>(
                revision,
                new Author("copybarauser", "copybarauser@google.com"),
                "placeholder message",
                ZonedDateTime.now(ZoneId.of("America/Los_Angeles")),
                ImmutableListMultimap.of()));

    ApprovalsProvider approvalsProvider = origin.getApprovalsProvider();
    ApprovalsResult result =
        approvalsProvider.computeApprovals(ImmutableList.of(change), null, console);

    assertThat(approvalsProvider).isInstanceOf(GitHubPostSubmitApprovalsProvider.class);
    assertThat(Iterables.getOnlyElement(result.getChanges()).getPredicates())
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
                    + " '3368ee55bcad7df67a18b588144e0888d6fa93ac'."),
            new UserPredicate(
                "copybarareviewer",
                UserPredicate.UserPredicateType.LGTM,
                customUrl,
                "GitHub user 'copybarareviewer' approved change with sha"
                    + " '3368ee55bcad7df67a18b588144e0888d6fa93ac'."));
  }

  @Test
  public void testEnableLfs() throws Exception {
    origin =
        skylark.eval(
            "result",
            """
            result = git.github_origin(
                url = 'https://github.com/copybara',
                ref = 'main',
                enable_lfs = True,
            )
            """);
    ImmutableMultimap<String, String> actual = origin.describe(Glob.ALL_FILES);

    assertThat(actual.get("enableLfs")).containsExactly("true");
  }

  @Test
  public void testGitOriginHttp() throws Exception {
    origin =
        skylark.eval(
            "result",
            """
            result = git.origin(
                url = 'http://my-server.org/copybara',
                ref = 'master'
            )
            """);
    assertThat(origin.toString())
        .isEqualTo(
            "GitOrigin{"
                + "repoUrl=https://my-server.org/copybara, "
                + "ref=master, "
                + "repoType=GIT, "
                + "primaryBranchMigrationMode=false"
                + "}");
    console.assertThat().onceInLog(MessageType.WARNING, ".*does not use https.*");
  }

  @Test
  public void testGitLabOriginToString() throws Exception {
    origin =
        skylark.eval(
            "result",
            """
            result = git.gitlab_origin(
                url = 'https://gitlab.com/google/copybara',
                ref = 'main'
            )
            """);
    assertThat(origin.toString())
        .isEqualTo(
            "GitOrigin{"
                + "repoUrl=https://gitlab.com/google/copybara, "
                + "ref=main, "
                + "repoType=GITLAB, "
                + "primaryBranchMigrationMode=false"
                + "}");
  }

  @Test
  public void testGitLabOriginWithInvalidRefTracking() throws Exception {
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                skylark.eval(
                    "result",
                    """
                    result = git.gitlab_origin(
                        url = 'https://gitlab.com/google/copybara',
                        ref = 'main',
                        version_selector = core.latest_version(
                            format = 'refs/tags/1.0.0'
                        ),
                    )
                    """));
    assertThat(e)
        .hasMessageThat()
        .contains(
            "Cannot use ref field and version_selector. Version selector will decide the ref to"
                + " migrate");
  }

  @Test
  public void testEmptyUrl() {
    skylark.evalFails("git.origin( url = '')", "Invalid empty field 'url'");
  }

  @Test
  public void testEmptyUrlGithub() {
    skylark.evalFails("git.github_origin( url = '')", "Invalid empty field 'url'");
  }

  @Test
  public void testGitOriginWithEmptyRef() throws Exception {
    origin =
        skylark.eval(
            "result",
            """
            result = git.origin(
                url = 'https://my-server.org/copybara',
            )\
            """);
    assertThat(origin.toString())
        .isEqualTo(
            "GitOrigin{"
                + "repoUrl=https://my-server.org/copybara, "
                + "ref=null, "
                + "repoType=GIT, "
                + "primaryBranchMigrationMode=false"
                + "}");
  }

  @Test
  public void testGerritOrigin() throws Exception {
    origin =
        skylark.eval(
            "result",
            """
            result = git.gerrit_origin(
                url = 'https://gerrit-server.org/copybara',
                ref = 'main',
            )\
            """);
    assertThat(origin.toString())
        .isEqualTo(
            "GitOrigin{"
                + "repoUrl=https://gerrit-server.org/copybara, "
                + "ref=main, "
                + "repoType=GERRIT, "
                + "primaryBranchMigrationMode=false"
                + "}");
  }

  @Test
  public void testGithubOrigin() throws Exception {
    origin =
        skylark.eval(
            "result",
            """
            result = git.github_origin(
                url = 'https://github.com/google/copybara',
                ref = 'main',
                repo_id = '123456789'
            )
            """);

    assertThat(origin.toString())
        .isEqualTo(
            "GitOrigin{"
                + "repoUrl=https://github.com/google/copybara, "
                + "ref=main, "
                + "repoType=GITHUB, "
                + "primaryBranchMigrationMode=false, "
                + "repoId=123456789"
                + "}");
  }

  @Test
  public void testInvalidGithubUrl() throws Exception {
    ValidationException expected =
        assertThrows(
            ValidationException.class,
            () ->
                skylark.eval(
                    "result",
                    """
                    result = git.github_origin(
                        url = 'https://foo.com/copybara',
                        ref = 'main',
                    )\
                    """));
    console
        .assertThat()
        .onceInLog(MessageType.ERROR, ".*Invalid GitHub URL: https://foo.com/copybara.*");
  }

  @Test
  public void testInvalidGithubUrlWithGithubString() throws Exception {
    ValidationException expected =
        assertThrows(
            ValidationException.class,
            () ->
                skylark.eval(
                    "result",
                    """
                    result = git.github_origin(
                        url = 'https://foo.com/github.com',
                        ref = 'main',
                    )\
                    """));
    console
        .assertThat()
        .onceInLog(MessageType.ERROR, ".*Invalid GitHub URL: https://foo.com/github.com.*");
  }

  @Test
  public void testResolveWithUrl() throws Exception {
    assertThat(origin.resolve(defaultBranch).getUrl()).isEqualTo(url);
  }

  @Test
  public void testDescribeFirstParent() throws Exception {
    Files.write(remote.resolve("foo.txt"), "".getBytes(UTF_8));
    repo.add().all().run();
    repo.simpleCommand("commit", "-m", "first");
    repo.branch("foo").run();
    git("tag", "-m", "This is a tag", "0.1");
    repo.forceCheckout("foo");
    Files.write(remote.resolve("bar.txt"), "".getBytes(UTF_8));
    repo.add().all().run();
    repo.simpleCommand("commit", "-m", "branch change");
    git("tag", "-m", "This is a tag", "0.2");
    repo.forceCheckout(defaultBranch);
    Files.write(remote.resolve("foo.txt"), "modified".getBytes(UTF_8));
    repo.add().all().run();
    repo.simpleCommand("commit", "-m", "second");
    repo.simpleCommand("merge", "foo");

    GitRevision revision = origin().resolve(defaultBranch);
    ImmutableMultimap<String, String> labels = revision.associatedLabels();
    assertThat(labels.get("GIT_DESCRIBE_FIRST_PARENT"))
        .isNotEqualTo(labels.get("GIT_DESCRIBE_REQUESTED_VERSION"));
    assertThat(labels.get("GIT_DESCRIBE_FIRST_PARENT").stream().anyMatch(x -> x.contains("0.1")))
        .isTrue();
    assertThat(labels.get("GIT_DESCRIBE_ABBREV").stream().anyMatch(x -> x.equals("0.2")))
        .isTrue();
  }

  @Test
  public void testResolveWithGitDescribe() throws Exception {
    git("tag", "-m", "This is a tag", "0.1");

    // The default is to describe
    ImmutableMultimap<String, String> foo = origin().resolve(defaultBranch).associatedLabels();
    assertThat(
            origin()
                .resolve(defaultBranch)
                .associatedLabels()
                .get("GIT_DESCRIBE_REQUESTED_VERSION"))
        .containsExactly("0.1");

    assertThat(origin().resolve(defaultBranch).associatedLabels().get("GIT_DESCRIBE_FIRST_PARENT"))
        .contains("0.1");
    assertThat(origin().resolve(defaultBranch).associatedLabels().get("GIT_DESCRIBE_ABBREV"))
        .contains("0.1");

    moreOriginArgs = "describe_version = False";
    assertThat(
            origin()
                .resolve(defaultBranch)
                .associatedLabels()
                .get("GIT_DESCRIBE_REQUESTED_VERSION"))
        .isEmpty();

    moreOriginArgs = "describe_version = True";
    assertThat(
            origin()
                .resolve(defaultBranch)
                .associatedLabels()
                .get("GIT_DESCRIBE_REQUESTED_VERSION"))
        .containsExactly("0.1");
    writeFile(remote, "test.txt", "updated");
    repo.add().files("test.txt").run();
    git("commit", "-m", "first file", "--date", COMMIT_TIME);

    GitRevision head = this.origin.resolve("HEAD");

    assertThat(
            origin()
                .resolve(defaultBranch)
                .associatedLabels()
                .get("GIT_DESCRIBE_REQUESTED_VERSION"))
        .containsExactly("0.1-1-g" + head.asString().substring(0, 7));
    assertThat(origin().resolve(defaultBranch).associatedLabels().get("GIT_DESCRIBE_ABBREV"))
        .contains("0.1");
  }

  @Test
  public void describeAbbrevWithMultipleTags_selectsTagMatchingContextRef() throws Exception {
    writeFile(remote, "foo.txt", "foo");
    repo.add().all().run();
    git("commit", "-m", "first");
    git("tag", "release-2489");
    git("tag", "v2.37.0");

    GitRevision revision = origin().resolve("v2.37.0");
    assertThat(revision.associatedLabel(GitRepository.GIT_DESCRIBE_ABBREV))
        .containsExactly("v2.37.0");
  }

  @Test
  public void testGitOriginResolveToExactTag() throws Exception {
    git("tag", "-m", "This is a tag", "0.1");
    String firstSha1 = this.repo.resolveReference("HEAD").getHash();

    writeFile(remote, "test.txt", "updated");
    repo.add().files("test.txt").run();
    git("commit", "-m", "another commit");
    String secondSha1 = this.repo.resolveReference("HEAD").getHash();

    assertThat(origin().resolve(firstSha1).contextReference()).isEqualTo("0.1");
    assertThat(origin().resolve(secondSha1).contextReference()).isNull();
  }

  @Test
  public void getGitRevisionHasShaLabel() throws Exception {
    GitRevision head = repo.resolveReference(defaultBranch);
    assertThat(head.associatedLabels().get("GIT_HASH")).containsExactly(head.getHash());
    assertThat(head.associatedLabels().get("GIT_SHORT_HASH"))
        .containsExactly(head.getHash().substring(0, 7));

    // Same as above but thru git.origin
    assertThat(origin().resolve(defaultBranch).associatedLabels().get("GIT_HASH"))
        .containsExactly(head.getHash());
    assertThat(origin().resolve(defaultBranch).associatedLabels().get("GIT_SHORT_HASH"))
        .containsExactly(head.getHash().substring(0, 7));
  }

  @Test
  public void testResolveWithGitDescribeDisabled() throws Exception {
    git("tag", "-m", "This is a tag", "0.1");
    options.gitOrigin.gitDescribeDefault = false;
    // The default is disabled
    assertThat(
            origin()
                .resolve(defaultBranch)
                .associatedLabels()
                .get("GIT_DESCRIBE_REQUESTED_VERSION"))
        .isEmpty();
  }

  @Test
  public void testResolveAncestorRef() throws Exception {
    repo.branch("my_branch").run();
    repo.forceCheckout("my_branch");
    writeFile(remote, "test.txt", "initial");
    repo.add().files("test.txt").run();
    git("commit", "-m", "ancestor commit");
    String ancestorSha1 = repo.resolveReference("HEAD").getHash();
    writeFile(remote, "test.txt", "changed");
    repo.add().files("test.txt").run();
    git("commit", "-m", "random commit");
    writeFile(remote, "test.txt", "changed-again");
    repo.add().files("test.txt").run();
    git("commit", "-m", "descendant commit");
    String descendantRef = repo.resolveReference("HEAD").getHash();
    newReader().checkout(origin.resolve("my_branch"), checkoutDir);
    GitRevision descendantRev = origin.resolve("my_branch");

    assertThat(descendantRef).isEqualTo(descendantRev.fixedReference());
    GitRevision ancestorRev = origin().resolveAncestorRef(ancestorSha1, descendantRev);
    assertThat(ancestorRev.getHash()).isEqualTo(ancestorSha1);
    assertThat(ancestorRev.contextReference()).isEqualTo("my_branch");
  }

  @Test
  public void testResolveAncestorRef_ancestorEqualsDescendant() throws Exception {
    repo.branch("my_branch").run();
    repo.forceCheckout("my_branch");
    writeFile(remote, "test.txt", "initial");
    repo.add().files("test.txt").run();
    git("commit", "-m", "ancestor commit");
    String ancestorSha1 = repo.resolveReference("HEAD").getHash();
    String descendantRef = repo.resolveReference("HEAD").getHash();
    newReader().checkout(origin.resolve("my_branch"), checkoutDir);
    GitRevision descendantRev = origin.resolve("my_branch");

    GitRevision ancestorRev = origin().resolveAncestorRef(ancestorSha1, descendantRev);
    assertThat(ancestorRev.getHash()).isEqualTo(descendantRef);
    assertThat(ancestorRev.contextReference()).isEqualTo("my_branch");
  }

  @Test
  public void testResolveAncestorRef_notAncestor() throws Exception {
    repo.branch("my_branch").run();
    repo.forceCheckout("my_branch");
    writeFile(remote, "test.txt", "initial");
    repo.add().files("test.txt").run();
    git("commit", "-m", "older commit");
    newReader().checkout(origin.resolve("my_branch"), checkoutDir);
    GitRevision olderRev = origin.resolve("my_branch");
    writeFile(remote, "test.txt", "changed");
    repo.add().files("test.txt").run();
    git("commit", "-m", "newer commit");
    String newerSha1 = repo.resolveReference("HEAD").getHash();
    newReader().checkout(origin.resolve("my_branch"), checkoutDir);

    ValidationException e =
        assertThrows(
            ValidationException.class, () -> origin().resolveAncestorRef(newerSha1, olderRev));
    assertThat(e)
        .hasMessageThat()
        .contains(String.format("%s is not an ancestor of %s", newerSha1, olderRev.asString()));
  }

  @Test
  public void testCheckout() throws Exception {
    // Check that we get can checkout a branch
    newReader().checkout(origin.resolve(defaultBranch), checkoutDir);
    Path testFile = checkoutDir.resolve("test.txt");

    assertThat(new String(Files.readAllBytes(testFile), UTF_8)).isEqualTo("some content");

    // Check that we track new commits that modify files
    writeFile(remote, "test.txt", "new content");
    repo.add().files("test.txt").run();
    git("commit", "-m", "second commit");

    newReader().checkout(origin.resolve(defaultBranch), checkoutDir);

    assertThat(new String(Files.readAllBytes(testFile), UTF_8)).isEqualTo("new content");

    // Check that we track commits that delete files
    Files.delete(remote.resolve("test.txt"));
    git("rm", "test.txt");
    git("commit", "-m", "third commit");

    newReader().checkout(origin.resolve(defaultBranch), checkoutDir);

    assertThat(Files.exists(testFile)).isFalse();
  }

  @Test
  public void testCheckout_withCheckoutFailure() throws Exception {
    options.github =
        new GitHubOptions(options.general, options.git) {
          @Override
          protected HttpTransport newHttpTransport() {
            return new GitApiMockHttpTransport() {
              @Override
              public String getContent(
                  String method,
                  String url,
                  com.google.api.client.testing.http.MockLowLevelHttpRequest request) {
                if (url.startsWith("https://api.github.com/repos/google/copybara")) {
                  return "{\"id\": 987654321}";
                }
                return "";
              }
            };
          }
        };

    GitOrigin o =
        skylark.eval(
            "result",
            """
            result = git.origin(
                url = 'https://github.com/google/copybara',
                ref = 'main',
                repo_id = '123456789'
            )
            """);
    Reader<GitRevision> reader = o.newReader(originFiles, authoring);
    GitRevision revision = o.resolve(defaultBranch);
    ValidationException thrown =
        assertThrows(ValidationException.class, () -> reader.checkout(revision, checkoutDir));
    assertThat(thrown)
        .hasMessageThat()
        .contains("Expected repository id 123456789 but got repo id 987654321");
  }

  @Test
  public void testPatch() throws Exception {
    String patch =
        """
        diff --git a/foo.txt b/foo.txt
        new file mode 100644
        index 0000000..1f0d200
        --- /dev/null
        +++ b/foo.txt
        @@ -0,0 +1 @@
        +some test
        """;
    skylark.addConfigFile("some/patch.patch", patch);

    moreOriginArgs = "patch = patch.apply(['some/patch.patch'])";
    origin().newReader(originFiles, authoring).checkout(origin.resolve(defaultBranch), checkoutDir);
    Path testFile = checkoutDir.resolve("test.txt");

    assertThat(new String(Files.readAllBytes(testFile), UTF_8)).isEqualTo("some content");

    assertThat(new String(Files.readAllBytes(checkoutDir.resolve("foo.txt")), UTF_8))
        .isEqualTo("some test\n");
  }

  @Test
  public void testMergeIncludeFiles() throws Exception {
    repo.branch("foo").run();
    repo.forceCheckout("foo");
    writeFile(remote, "bar.txt", "");
    repo.add().all().run();
    repo.simpleCommand("commit", "-m", "branch change");
    repo.forceCheckout(defaultBranch);
    writeFile(remote, "foo.txt", "modified");
    Files.delete(remote.resolve("test.txt"));
    repo.add().all().run();
    repo.simpleCommand("commit", "-m", "second");
    repo.simpleCommand("merge", "foo");

    ImmutableList<Change<GitRevision>> changes = newReader().changes(/*fromRef=*/null,
        origin.resolve(defaultBranch)).getChanges();

    assertThat(changes.get(2).firstLineMessage()).contains("Merge");
    assertThat(changes.get(2).getChangeFiles()).containsExactly("bar.txt");

    assertThat(changes.get(1).firstLineMessage()).contains("second");
    assertThat(changes.get(1).getChangeFiles()).containsExactly("foo.txt", "test.txt");

    assertThat(changes.get(0).firstLineMessage()).contains("first");
    assertThat(changes.get(0).getChangeFiles()).containsExactly("test.txt");
  }

  @Test
  public void testCheckoutBranchWithRebase() throws Exception {
    // As part of the setup, a first commit created test.txt in main

    // Create branch that will be the ref to use
    createBranch("mybranch");
    // Checkout main and modify file
    repo.forceCheckout(defaultBranch);
    writeFile(remote, "test.txt", "new content in main");
    repo.add().files("test.txt").run();
    git("commit", "-m", "Second version of file");
    // Checkout branch and commit other files
    repo.forceCheckout("mybranch");
    writeFile(remote, "foo.txt", "Foo bar");
    repo.add().files("foo.txt").run();
    git("commit", "-m", "Branch commit");

    options.gitOrigin.originRebaseRef = defaultBranch;
    newReader().checkout(origin.resolve("mybranch"), checkoutDir);

    assertThatPath(checkoutDir)
        .containsFile("test.txt", "new content in main") // Rebased contents
        .containsFile("foo.txt", "Foo bar")
        .containsNoMoreFiles();
  }

  @Test
  public void testCheckoutBranchWithInvalidRebaseRef() throws Exception {
    // As part of the setup, a first commit created test.txt in main

    // Create branch that will be the ref to use
    createBranch("mybranch");
    writeFile(remote, "foo.txt", "Foo bar");
    repo.add().files("foo.txt").run();
    git("commit", "-m", "Branch commit");

    options.gitOrigin.originRebaseRef = "foo-bar";
    assertThrows(
        CannotResolveRevisionException.class,
        () -> newReader().checkout(origin.resolve("mybranch"), checkoutDir));
  }

  @Test
  public void testCheckoutBranchWithRebaseConflict() throws Exception {
    // As part of the setup, a first commit created test.txt in main

    // Create branch that will be the ref to use
    createBranch("mybranch");
    // Checkout main and modify file
    repo.forceCheckout(defaultBranch);
    writeFile(remote, "test.txt", "new content in main");
    repo.add().files("test.txt").run();
    git("commit", "-m", "Second version of file");
    // Checkout branch and make changes to the same file
    repo.forceCheckout("mybranch");
    writeFile(remote, "test.txt", "Content in my branch");
    repo.add().files("test.txt").run();
    git("commit", "-m", "Branch commit");

    options.gitOrigin.originRebaseRef = defaultBranch;
    assertThrows(
        RebaseConflictException.class,
        () -> newReader().checkout(origin.resolve("mybranch"), checkoutDir));
  }

  @Test
  public void testCheckoutBranchNoRebase() throws Exception {
    // As part of the setup, a first commit created test.txt in main

    // Create branch that will be the ref to use
    createBranch("mybranch");
    // Checkout main and modify file
    repo.forceCheckout(defaultBranch);
    writeFile(remote, "test.txt", "new content in main");
    repo.add().files("test.txt").run();
    git("commit", "-m", "Second version of file");
    // Checkout branch and commit other files
    repo.forceCheckout("mybranch");
    writeFile(remote, "foo.txt", "Foo bar");
    repo.add().files("foo.txt").run();
    git("commit", "-m", "Branch commit");

    newReader().checkout(origin.resolve("mybranch"), checkoutDir);

    assertThatPath(checkoutDir)
        .containsFile("test.txt", "some content") // Baseline contents
        .containsFile("foo.txt", "Foo bar")
        .containsNoMoreFiles();
  }

  @Test
  public void testResolveNonExistentFullSha1() throws Exception {
    assertThrows(
        CannotResolveRevisionException.class, () -> origin.resolve(Strings.repeat("a", 40)));
  }

  @Test
  public void testResolveNonExistentRef() throws Exception {
    assertThrows(CannotResolveRevisionException.class, () -> origin.resolve("refs/for/copy/bara"));
  }

  @Test
  public void testGitOriginWithHook() throws Exception {
    Path hook = Files.createTempFile("script", "script");
    Files.write(hook, "touch hook.txt".getBytes(UTF_8));

    Files.setPosixFilePermissions(hook, ImmutableSet.<PosixFilePermission>builder()
        .addAll(Files.getPosixFilePermissions(hook))
        .add(PosixFilePermission.OWNER_EXECUTE).build());

    options.gitOrigin.originCheckoutHook = hook.toString();
    origin = origin();
    newReader().checkout(origin.resolve(defaultBranch), checkoutDir);
    assertThatPath(checkoutDir).containsFile("hook.txt", "");
  }

  @Test
  public void testCheckoutWithLocalModifications() throws Exception {
    GitRevision main = origin.resolve(defaultBranch);
    Reader<GitRevision> reader = newReader();
    reader.checkout(main, checkoutDir);
    Path testFile = checkoutDir.resolve("test.txt");

    assertThat(new String(Files.readAllBytes(testFile), UTF_8)).isEqualTo("some content");

    Files.delete(testFile);

    reader.checkout(main, checkoutDir);

    // The deletion in the checkoutDir should not matter, since we should override in the next
    // checkout
    assertThat(new String(Files.readAllBytes(testFile), UTF_8)).isEqualTo("some content");
  }

  @Test
  public void testCheckoutOfARef() throws Exception {
    GitRevision reference = origin.resolve(firstCommitRef);
    newReader().checkout(reference, checkoutDir);
    Path testFile = checkoutDir.resolve("test.txt");

    assertThat(new String(Files.readAllBytes(testFile), UTF_8)).isEqualTo("some content");
  }

  @Test
  public void testChanges() throws Exception {
    // Need to "round" it since git doesn't store the milliseconds
    ZonedDateTime beforeTime = ZonedDateTime.now(ZoneId.systemDefault()).minusSeconds(1);
    String author = "John Name <john@name.com>";
    singleFileCommit(author, "change2", "test.txt", "some content2");
    git("tag", "-m", "This is a tag", "0.1");
    singleFileCommit(author, "change3", "test.txt", "some content3");
    singleFileCommit(author, "change4", "test.txt", "some content4");

    ImmutableList<Change<GitRevision>> changes = newReader()
        .changes(origin.resolve(firstCommitRef), origin.resolve("HEAD")).getChanges();

    assertThat(changes).hasSize(3);
    assertThat(changes.stream()
        .map(c -> c.getRevision().getUrl())
        .allMatch(c -> c.startsWith("file://")))
        .isTrue();
    assertThat(changes.get(0).getMessage()).isEqualTo("change2\n");
    assertThat(changes.get(0).getRevision().associatedLabel("GIT_DESCRIBE_CHANGE_VERSION"))
        .contains("0.1");
    assertThat(changes.get(0).getRevision().associatedLabel("GIT_DESCRIBE_ABBREV"))
        .contains("0.1");
    assertThat(changes.get(1).getMessage()).isEqualTo("change3\n");

    assertThat(changes.get(1).getRevision().associatedLabel("GIT_DESCRIBE_CHANGE_VERSION"))
        .contains("0.1-1-g" + changes.get(1).getRevision().asString().substring(0, 7));
    assertThat(changes.get(1).getRevision().associatedLabel("GIT_DESCRIBE_ABBREV"))
        .contains("0.1");
    assertThat(changes.get(1).getRevision().associatedLabel("GIT_SEQUENTIAL_REVISION_NUMBER"))
        .contains("3");

    assertThat(changes.get(2).getMessage()).isEqualTo("change4\n");

    assertThat(changes.get(2).getRevision().associatedLabel("GIT_DESCRIBE_CHANGE_VERSION")).
        contains("0.1-2-g" + changes.get(2).getRevision().asString().substring(0, 7));
    assertThat(changes.get(2).getRevision().associatedLabel("GIT_DESCRIBE_ABBREV"))
        .contains("0.1");
    assertThat(changes.get(2).getRevision().associatedLabel("GIT_SEQUENTIAL_REVISION_NUMBER"))
        .contains("4");

    TransformWork work = TransformWorks.of(Paths.get(""), "some msg", console).withChanges(
        new Changes(changes.reverse(), ImmutableList.of())
    );

    assertThat(work.getLabel("GIT_DESCRIBE_CHANGE_VERSION"))
        .isEqualTo("0.1-2-g" + changes.get(2).getRevision().asString().substring(0, 7));

    assertThat(work.getAllLabels("GIT_DESCRIBE_CHANGE_VERSION").getImmutableList())
        .isEqualTo(ImmutableList.of(
            "0.1-2-g" + changes.get(2).getRevision().asString().substring(0, 7),
            "0.1-1-g" + changes.get(1).getRevision().asString().substring(0, 7),
            "0.1"));
    assertThat(work.getLabel("GIT_DESCRIBE_ABBREV")).isEqualTo("0.1");

    assertThat(work.getAllLabels("GIT_DESCRIBE_ABBREV").getImmutableList())
        .isEqualTo(ImmutableList.of("0.1", "0.1", "0.1"));

    for (Change<GitRevision> change : changes) {
      assertThat(change.getAuthor().getEmail()).isEqualTo("john@name.com");
      assertThat(change.getDateTime()).isAtLeast(beforeTime);
      assertThat(change.getDateTime())
          .isAtMost(ZonedDateTime.now(ZoneId.systemDefault()).plusSeconds(1));
    }

    assertThat(work.getLabel("GIT_SEQUENTIAL_REVISION_NUMBER")).isEqualTo("4");
  }

  @Test
  public void testChangesLabelsPropagateToHead() throws Exception {
    // Need to "round" it since git doesn't store the milliseconds
    ZonedDateTime beforeTime = ZonedDateTime.now(ZoneId.systemDefault()).minusSeconds(1);
    String author = "John Name <john@name.com>";
    singleFileCommit(author, "change2", "test.txt", "some content2");
    git("tag", "-m", "This is a tag", "0.1");
    singleFileCommit(author, "change3", "test.txt", "some content3");
    singleFileCommit(author, "change4", "test.txt", "some content4");

    ImmutableList<Change<GitRevision>> changes =
        newReader()
            .changes(
                origin.resolve(firstCommitRef),
                origin
                    .resolve("HEAD")
                    .withLabels(ImmutableListMultimap.of("MY_LABEL_KEY", "MY_LABEL_VALUE")))
            .getChanges();

    String headSHA = origin.resolve("HEAD").getHash();

    ImmutableList<Change<GitRevision>> headChange =
        changes.stream()
            .filter(change -> change.getRevision().getHash().equals(headSHA))
            .collect(toImmutableList());
    ImmutableList<Change<GitRevision>> notHeadChanges =
        changes.stream()
            .filter(change -> !change.getRevision().getHash().equals(headSHA))
            .collect(toImmutableList());
    assertThat(Iterables.getOnlyElement(headChange).getRevision().associatedLabel("MY_LABEL_KEY"))
        .isEqualTo(ImmutableList.of("MY_LABEL_VALUE"));
    assertThat(notHeadChanges).isNotEmpty();
    assertThat(
            notHeadChanges.stream()
                .allMatch(
                    change -> !change.getRevision().associatedLabels().containsKey("MY_LABEL_KEY")))
        .isEqualTo(true);
  }

  @Test
  public void changes_result_toRefContainContextRefs() throws Exception {
    // Need to "round" it since git doesn't store the milliseconds
    ZonedDateTime beforeTime = ZonedDateTime.now(ZoneId.systemDefault()).minusSeconds(1);
    String author = "John Name <john@name.com>";
    singleFileCommit(author, "change2", "test.txt", "some content2");

    ImmutableList<Change<GitRevision>> changes =
        newReader()
            .changes(
                origin.resolve(firstCommitRef).withContextReference("FIRST"),
                origin
                    .resolve("HEAD")
                    .withLabels(ImmutableListMultimap.of("MY_LABEL_KEY", "MY_LABEL_VALUE"))
                    .withContextReference("TEST_CONTEXT_REF"))
            .getChanges();

    assertThat(changes.getLast().getRevision().contextReference()).isEqualTo("TEST_CONTEXT_REF");
  }

  @Test
  public void testNoChanges() throws Exception {
    ChangesResponse<GitRevision> changes = newReader()
        .changes(origin.resolve(firstCommitRef), origin.resolve("HEAD"));

    assertThat(changes.isEmpty()).isTrue();
    assertThat(changes.getEmptyReason()).isEqualTo(EmptyReason.TO_IS_ANCESTOR);
  }

  @Test
  public void testChange() throws Exception {
    String author = "John Name <john@name.com>";
    singleFileCommit(author, "change2", "test.txt", "some content2");

    GitRevision lastCommitRef = getLastCommitRef();
    Change<GitRevision> change = newReader().change(lastCommitRef);

    assertThat(change.getAuthor().getEmail()).isEqualTo("john@name.com");
    assertThat(change.firstLineMessage()).isEqualTo("change2");
    assertThat(change.getRevision().asString()).isEqualTo(lastCommitRef.asString());
    assertThat(change.getRevision().getUrl()).startsWith("file://");
  }

  @Test
  public void testChangeMultiLabel() throws Exception {
    String commitMessage =
        """
        I am a commit with a label happening twice

        foo: bar

        foo: baz
        """;
    singleFileCommit("John Name <john@name.com>", commitMessage, "test.txt", "content");

    Change<GitRevision> change = newReader().change(getLastCommitRef());
    assertThat(change.getLabels()).containsEntry("foo", "bar");
    assertThat(change.getLabels()).containsEntry("foo", "baz");
    assertThat(Iterables.getLast(change.getLabels().get("foo"))).isEqualTo("baz");
  }

  @Test
  public void testChangeLabelWithSameValue() throws Exception {
    String commitMessage =
        """
        I am a commit!

        foo: bar

        baz: bar
        """;
    singleFileCommit("John Name <john@name.com>", commitMessage, "test.txt", "content");

    assertThat(newReader().change(getLastCommitRef()).getLabels())
        .containsAtLeast("foo", "bar", "baz", "bar");
    assertThat(newReader().change(getLastCommitRef()).getLabels()).containsKey("GIT_HASH");
  }

  @Test
  public void testNoChange() throws Exception {
    // This is needed to initialize the local repo
    origin.resolve(firstCommitRef);

    CannotResolveRevisionException thrown =
        assertThrows(CannotResolveRevisionException.class, () -> origin.resolve("foo"));
    assertThat(thrown).hasMessageThat().contains("Cannot find reference(s): [foo, refs/tags/*]");
  }

  @Test
  public void testListTags() throws Exception {
    git("tag", "-m", "This is a tag", "1.0.1");

    Files.write(remote.resolve("foo.txt"), "".getBytes(UTF_8));
    repo.add().all().run();
    repo.simpleCommand("commit", "-m", "first");
    git("tag", "-m", "This is a tag", "1.0.2");

    Files.write(remote.resolve("bar.txt"), "".getBytes(UTF_8));
    repo.add().all().run();
    repo.simpleCommand("commit", "-m", "branch change");
    git("tag", "-m", "This is a tag", "1.0.3");

    GitRevision unused = getLastCommitRef();

    ImmutableList<Change<GitRevision>> tags = newReader().getVersions();
    ImmutableList<String> tagNames =
        tags.stream().map(t -> t.getRevision().contextReference()).collect(toImmutableList());

    assertThat(tagNames).containsExactly("1.0.1", "1.0.2", "1.0.3");
  }

  @Test
  public void testVisit() throws Exception {
    String author = "John Name <john@name.com>";
    singleFileCommit(author, "one", "test.txt", "some content1");
    singleFileCommit(author, "two", "test.txt", "some content2");
    singleFileCommit(author, "three", "test.txt", "some content3");
    GitRevision lastCommitRef = getLastCommitRef();
    List<Change<?>> visited = new ArrayList<>();
    newReader().visitChanges(lastCommitRef,
        input -> {
          visited.add(input);
          return input.firstLineMessage().equals("three")
              ? VisitResult.CONTINUE
              : VisitResult.TERMINATE;
        });

    assertThat(visited).hasSize(2);
    assertThat(visited.get(0).firstLineMessage()).isEqualTo("three");
    assertThat(visited.get(1).firstLineMessage()).isEqualTo("two");
  }

  @Test
  public void testVisitOutsideRoot() throws Exception {
    String author = "John Name <john@name.com>";
    singleFileCommit(author, "two", "bar/test.txt", "some content2");
    String first = Iterables.getOnlyElement(repo.log("HEAD").withLimit(1).run()).commit().getHash();
    singleFileCommit(author, "three", "foo/test.txt", "some content3");
    singleFileCommit(author, "four", "bar/test.txt", "some content3");
    GitRevision lastCommitRef = getLastCommitRef();

    originFiles = createGlob(ImmutableList.of("foo/**"));
    List<String> changes = new ArrayList<>();
    newReader().visitChanges(lastCommitRef, input -> {
      changes.add(input.getMessage());
      return VisitResult.CONTINUE;
    });
    assertThat(changes).isEqualTo(ImmutableList.of("three\n"));
  }

  @Test
  public void testFirstParent() throws Exception {
    options.git.visitChangePageSize = 3;
    createBranchMerge("John Name <john@name.com>");
    GitRevision lastCommitRef = getLastCommitRef();
    List<Change<?>> visited = new ArrayList<>();
    Reader<GitRevision> reader = origin().newReader(originFiles, authoring);
    reader.visitChanges(lastCommitRef,
        input -> {
          visited.add(input);
          return VisitResult.CONTINUE;
        });

    // We don't visit 'feature' branch since the visit is using --first-parent
    assertThat(visited).hasSize(4);
    assertThat(visited.get(0).firstLineMessage()).contains("Merge branch 'feature'");
    assertThat(visited.get(1).firstLineMessage()).isEqualTo("main2");
    assertThat(visited.get(2).firstLineMessage()).isEqualTo("main1");
    assertThat(visited.get(3).firstLineMessage()).isEqualTo("first file");

    ImmutableList<Change<GitRevision>> changes = reader.changes(/*fromRef=*/null, lastCommitRef)
        .getChanges();
    assertThat(Lists.transform(changes.reverse(), Change::getRevision)).isEqualTo(
        Lists.transform(visited, Change::getRevision));
    assertThat(changes.reverse().get(0).isMerge()).isTrue();
    assertThat(visited.get(0).isMerge()).isTrue();

    visited.clear();
    moreOriginArgs = "first_parent = False,\n";
    reader = origin().newReader(originFiles, authoring);
    reader.visitChanges(lastCommitRef,
        input -> {
          visited.add(input);
          return VisitResult.CONTINUE;
        });

    // Now because we don't use --first-parent we visit feature branch.
    assertThat(visited).hasSize(6);
    // First commit is the merge
    assertThat(visited.get(0).firstLineMessage()).contains("Merge branch 'feature'");
    // The rest can come in a different order depending on the time difference, as git log
    // ordering is undefined for same time.
    List<String> visitedMsgList = Lists.transform(visited, Change::firstLineMessage);
    assertThat(visitedMsgList)
        .containsExactly(
            "Merge branch 'feature'", "main2", "change3", "main1", "change2", "first file");

    changes = reader.changes(/*fromRef=*/ null, lastCommitRef).getChanges();
    assertThat(Lists.transform(changes.reverse(), Change::getRevision))
        .isEqualTo(Lists.transform(visited, Change::getRevision));
    assertThat(changes.reverse().get(0).isMerge()).isTrue();
    assertThat(visited.get(0).isMerge()).isTrue();
  }

  /**
   * Check that we can overwrite the git url using the CLI option and that we show a message
   */
  @Test
  public void testGitUrlOverwrite() throws Exception {
    createTestRepo(Files.createTempDirectory("cliremote"));
    git("init");
    writeFile(remote, "cli_remote.txt", "some change");
    repo.add().files("cli_remote.txt").run();
    git("commit", "-m", "a change from somewhere");

    TestingConsole testConsole = new TestingConsole();
    options.setConsole(testConsole);
    origin = origin();

    String newUrl = "file://" + remote.toFile().getAbsolutePath();
    Reader<GitRevision> reader = newReader();
    Change<GitRevision> cliHead = reader.change(origin.resolve(newUrl));

    reader.checkout(cliHead.getRevision(), checkoutDir);

    assertThat(cliHead.firstLineMessage()).isEqualTo("a change from somewhere");

    assertThatPath(checkoutDir)
        .containsFile("cli_remote.txt", "some change")
        .containsNoMoreFiles();

    testConsole.assertThat()
        .onceInLog(MessageType.WARNING,
            "Git origin URL overwritten in the command line as " + newUrl);
  }

  @Test
  public void testChangesMerge() throws Exception {
    // Need to "round" it since git doesn't store the milliseconds
    ZonedDateTime beforeTime = ZonedDateTime.now(ZoneId.systemDefault()).minusSeconds(1);

    String author = "John Name <john@name.com>";
    createBranchMerge(author);

    ImmutableList<Change<GitRevision>> changes = newReader()
        .changes(origin.resolve(firstCommitRef), origin.resolve("HEAD")).getChanges();

    assertThat(changes).hasSize(3);
    assertThat(changes.get(0).getMessage()).isEqualTo("main1\n");
    assertThat(changes.get(1).getMessage()).isEqualTo("main2\n");
    assertThat(changes.get(2).getMessage()).contains("Merge branch 'feature'");
    for (Change<GitRevision> change : changes) {
      assertThat(change.getAuthor().getEmail()).isEqualTo("john@name.com");
      assertThat(change.getDateTime()).isAtLeast(beforeTime);
      assertThat(change.getDateTime())
          .isAtMost(ZonedDateTime.now(ZoneId.systemDefault()).plusSeconds(1));
    }
  }


  @Test
  public void testChangesMerge_paginated() throws Exception {
    String author = "John Name <john@name.com>";
    createBranchMerge(author);
    options.gitOrigin.gitOriginLogBatchSize = 1;
    ImmutableList<Change<GitRevision>> changes = newReader()
        .changes(origin.resolve(firstCommitRef), origin.resolve("HEAD")).getChanges();

    assertThat(changes).hasSize(3);
    assertThat(changes.get(0).getMessage()).isEqualTo("main1\n");
    assertThat(changes.get(1).getMessage()).isEqualTo("main2\n");
    assertThat(changes.get(2).getMessage()).contains("Merge branch 'feature'");
  }

  @Test
  public void testIncludeBranchCommitLogNoCommitsInMerge() throws Exception {

    String author = "John Name <john@name.com>";
    repo.branch("feature").run();
    git("checkout", "feature");
    singleFileCommit(author, "change1", "exclude/test2.txt", "some content2");
    git("checkout", defaultBranch);
    singleFileCommit(author, "main1", "include/test.txt", "some content2");
    git("merge", defaultBranch, "feature");
    // Change merge author
    git("commit", "--amend", "--author=" + author, "--no-edit");
    originFiles = Glob.createGlob(ImmutableList.of("include/**"));
    moreOriginArgs = "include_branch_commit_logs = True";
    origin = origin();
    ImmutableList<Change<GitRevision>> changes = newReader()
        .changes(origin.resolve(firstCommitRef), origin.resolve("HEAD")).getChanges();
    assertThat(changes).hasSize(2);
    assertThat(changes.get(1).getMessage()).contains("Merge branch 'feature'");
  }

  @Test
  public void testChangesMergeNoop() throws Exception {
    ImmutableList<? extends Change<?>> includedChanges = checkChangesMergeNoop(false);
    List<String> msgList =
        includedChanges.stream().map(Change::getMessage).collect(Collectors.toList());

    assertThat(msgList).hasSize(3);
    assertThat(msgList.get(0)).contains("Merge branch 'feature1'");
    assertThat(msgList.get(1)).contains("feature1");
    assertThat(msgList.get(2)).contains("main_branch_change");
  }

  @Test
  public void testChangesMergeNoop_importNoopChanges() throws Exception {
    ImmutableList<? extends Change<?>> includedChanges = checkChangesMergeNoop(true);
    List<String> msgList =
        includedChanges.stream().map(Change::getMessage).collect(Collectors.toList());
    assertThat(msgList.stream().map(String::trim).collect(Collectors.toList()))
        .containsExactly(
            "Merge branch 'feature2'",
            "change3",
            "change2",
            "change1",
            "Merge branch 'feature1'",
            "feature1",
            "exclude1",
            "main_branch_change");
  }

  @Test
  public void testParseGithubHostName() throws Exception {
    String customHost = "ghop.example.com";
    String url = "https://" + customHost + "/my-org/my-repo";
    origin =
        skylark.eval(
            "r",
            String.format(
                "r = git.github_origin(" + "    url = '%s'," + "    github_host_name = '%s'" + ")",
                url, customHost));

    assertThat(origin.toString()).contains(url);
  }

  @Test
  public void testCorrectGithubUrlGitOrigin() throws Exception {
    String customHost = "ghop.example.com";
    String orgAndRepoName = "my-org/my-repo";
    String url = "https://" + customHost + "/" + orgAndRepoName;
    GitOrigin origin =
        skylark.eval(
            "r",
            String.format(
                "r = git.github_origin(" + "    url = '%s'," + "    github_host_name = '%s'" + ")",
                url, customHost));

    assertThat(origin.toString()).contains(orgAndRepoName);
  }

  @Test
  public void testInvalidGithubUrlGitOrigin() throws Exception {
    String customHost = "ghop.example.com";
    String orgAndRepoName = "my-org/my-repo";
    String url = "https://" + customHost + "/" + orgAndRepoName;

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                skylark.eval(
                    "r",
                    String.format(
                        "r = git.github_origin("
                            + "    url = '%s',"
                            + "    github_host_name = 'gitrepo.gitcentral.git.com'"
                            + ")",
                        url)));
    assertThat(e).hasMessageThat().contains("Invalid GitHub URL");
  }

  @SuppressWarnings("unchecked")
  private ImmutableList<? extends Change<?>> checkChangesMergeNoop(boolean importNoopChanges)
      throws Exception {
    RecordsProcessCallDestination destination = new RecordsProcessCallDestination();
    options.testingOptions.destination = destination;

    String author = "John Name <john@name.com>";
    singleFileCommit(author, "base", "base.txt", "");
    options.setLastRevision(repo.parseRef(defaultBranch));
    // Don't remove or add an include change before this commit. This allow us to test that we
    // traverse parents and not children:
    singleFileCommit(author, "exclude1", "exclude1", "");
    repo.branch("feature1").run();
    repo.branch("feature2").run();
    singleFileCommit(author, "main_branch_change", "one.txt", "");
    Thread.sleep(1100); // Make sure one_change is shown before in git log.
    git("checkout", "feature1");
    singleFileCommit(author, "feature1", "feature1.txt", "");
    git("checkout", defaultBranch);
    git("merge", defaultBranch, "feature1");

    String feature1Merge = repo.parseRef(defaultBranch);

    Thread.sleep(1100); // Make sure one_change is shown before in git log.
    git("checkout", "feature2");
    singleFileCommit(author, "change1", "base.txt", "base");
    singleFileCommit(author, "change2", "base.txt", ""); // Revert
    singleFileCommit(author, "change3", "exclude.txt", "I should be excluded");
    git("checkout", defaultBranch);
    git("merge", defaultBranch, "feature2");
    String headSha1 = repo.parseRef(defaultBranch);

    Workflow<GitRevision, Revision> wf =
        (Workflow<GitRevision, Revision>)
            skylark
                .loadConfig(
                    """
                    core.workflow(
                        name = 'default',
                        origin = git.origin(
                             url = '%s',
                             first_parent = False,
                        ),
                        origin_files = glob(['**'], exclude = ['exclude**']),
                        destination = testing.destination(),
                        migrate_noop_changes = %s,
                        authoring = authoring.pass_thru('example <example@example.com>'),
                    )
                    """
                        .formatted(url, (importNoopChanges ? "True" : "False")))
                .getMigration("default");

    wf.run(checkoutDir, ImmutableList.of(defaultBranch));

    String expected = importNoopChanges ? headSha1 : feature1Merge;
    String actual = Iterables.getLast(destination.processed).getOriginRef().asString();
    assertWithMessage(
            "Expected:\n%s\nBut found:\n%s",
            Iterables.getOnlyElement(repo.log(expected).withLimit(1).run()),
            Iterables.getOnlyElement(repo.log(actual).withLimit(1).run()))
        .that(actual)
        .isEqualTo(expected);
    return Iterables.getLast(destination.processed).getOriginChanges();
  }

  private void createBranchMerge(String author) throws Exception {
    repo.branch("feature").run();
    git("checkout", "feature");
    singleFileCommit(author, "change2", "test2.txt", "some content2");
    singleFileCommit(author, "change3", "test2.txt", "some content3");
    git("checkout", defaultBranch);
    singleFileCommit(author, "main1", "test.txt", "some content2");
    singleFileCommit(author, "main2", "test.txt", "some content3");
    git("merge", defaultBranch, "feature");
    // Change merge author
    git("commit", "--amend", "--author=" + author, "--no-edit");
  }

  @Test
  public void canReadTimestamp() throws Exception {
    writeFile(remote, "test2.txt", "some more content");
    repo.add().files("test2.txt").run();
    git("commit", "-m", "second file", "--date=1400110011");
    GitRevision main = origin.resolve(defaultBranch);
    Instant timestamp = main.readTimestamp().toInstant();
    assertThat(timestamp).isNotNull();
    assertThat(timestamp).isEqualTo(Instant.ofEpochSecond(1400110011L));
  }

  @Test
  public void testColor() throws Exception {
    git("config", "--global", "color.ui", "always");

    GitRevision firstRef = origin.resolve(firstCommitRef);

    writeFile(remote, "test.txt", "new content");
    repo.add().files("test.txt").run();
    git("commit", "-m", "second commit");
    GitRevision secondRef = origin.resolve("HEAD");

    Reader<GitRevision> reader = newReader();
    assertThat(reader.change(firstRef).getMessage()).contains("first file");
    assertThat(reader.changes(null, secondRef).getChanges()).hasSize(2);
    assertThat(reader.changes(firstRef, secondRef).getChanges()).hasSize(1);
  }

  @Test
  public void testGitOriginTag() throws Exception {
    git("tag", "-m", "This is a tag", "0.1");

    Instant instant = origin.resolve("0.1").readTimestamp().toInstant();

    assertThat(instant).isEqualTo(Instant.parse(COMMIT_TIME));
  }

  @Test
  public void testFuzzyGitOriginTag() throws Exception {
    repo.tag("1.0.0").run();

    // Before tag is used, git fetch fails because the version is slightly different
    CannotResolveRevisionException e =
        assertThrows(
            CannotResolveRevisionException.class,
            () -> origin.resolveLastRev("v1.0.0").contextReference());
    assertThat(e.getMessage()).contains("Cannot find reference(s): [v1.0.0, refs/tags/*]");

    // After tag is enabled, the version is matched to the similar tag available in the repo
    options.gitOrigin.gitFuzzyLastRev = true;
    String ref = origin.resolveLastRev("v1.0.0").contextReference();

    assertThat(ref).isEqualTo("1.0.0");
  }

  @Test
  public void testResolveCliRefUsedByVersionSelector() throws Exception {
    options.general.setVersionSelectorUseCliRefForTest(true);
    origin =
        skylark.eval(
            "result",
            String.format(
                """
                result = git.origin(
                    url = '%s',
                    version_selector = core.latest_version(
                        format = "refs/tags/2.0.0"
                    ),
                )\
                """,
                url));
    repo.tag("1.0.0").run();
    repo.tag("2.0.0").run();

    // version_selector is not used, so the ref that is passed to cli is fetched (1.0.0)
    ref = origin.resolve("1.0.0").contextReference();
    assertThat(ref).isEqualTo("1.0.0");
    assertThat(console.getMessages())
        .contains(
            new Message(
                MessageType.WARNING,
                "Ignoring git.version_selector as --force or --version-selector-use-cli-ref is"
                    + " being used. Using cli ref 1.0.0 instead."));
  }

  @Test
  public void testResolveCliRefNotUsedByVersionSelector() throws Exception {
    options.general.setVersionSelectorUseCliRefForTest(false);
    origin =
        skylark.eval(
            "result",
            String.format(
                """
                result = git.origin(
                    url = '%s',
                    version_selector = core.latest_version(
                        format = "refs/tags/2.0.0"
                    ),
                )\
                """,
                url));
    repo.tag("1.0.0").run();
    repo.tag("2.0.0").run();

    // version_selector is used, so 2.0.0 is used as the ref, even though 1.0.0 is passed to cli
    ref = origin.resolve("1.0.0").contextReference();
    assertThat(ref).isEqualTo("2.0.0");
  }

  @Test
  public void doNotCountCommitsOutsideOfOriginFileRoots() throws Exception {
    writeFile(remote, "excluded_file.txt", "some content");
    repo.add().files("excluded_file.txt").run();
    git("commit", "-m", "excluded_file", "--date", COMMIT_TIME);
    // Note that one of the roots looks like a flag for "git log"
    originFiles = createGlob(ImmutableList.of("include/**", "--parents/**"), ImmutableList.of());
    RecordsProcessCallDestination destination = new RecordsProcessCallDestination();
    options.testingOptions.destination = destination;
    options.setForce(true);

    Path workdir = Files.createTempDirectory("workdir");
    // No files are in the included roots - make sure we can get an empty list of changes.
    GitRevision firstRef = origin.resolve(firstCommitRef);
    options.setLastRevision(firstCommitRef);

    String config =
        """
        core.workflow(
            name = 'default',
            origin = git.origin(
                 url = 'file://%s',
                 ref = 'other',
            ),
            origin_files = glob(['include/**', '--parents/**']),
            destination = testing.destination(),
            mode = 'ITERATIVE',
            authoring = authoring.pass_thru('example <example@example.com>'),
        )
        """
            .formatted(repo.getGitDir());

    assertThrows(
        EmptyChangeException.class,
        () ->
            skylark
                .loadConfig(config)
                .getMigration("default")
                .run(workdir, ImmutableList.of("HEAD")));

    // Now add a file in an included root and make sure we get that change from the Reader.
    Files.createDirectories(remote.resolve("--parents"));
    writeFile(remote, "--parents/included_file.txt", "some content");
    repo.add().files("--parents/included_file.txt").run();
    git("commit", "-m", "included_file", "--date", COMMIT_TIME);
    String firstExpected = repo.parseRef("HEAD");
    skylark.loadConfig(config).getMigration("default").run(workdir, ImmutableList.of("HEAD"));

    GitRevision firstIncludedRef =
        (GitRevision) Iterables.getOnlyElement(destination.processed).getOriginRef();

    assertThat(firstIncludedRef.getHash()).isEqualTo(firstExpected);

    // Add an excluded file, and make sure the commit is skipped.
    writeFile(remote, "excluded_file_2.txt", "some content");
    repo.add().files("excluded_file_2.txt").run();
    git("commit", "-m", "excluded_file_2", "--date", COMMIT_TIME);

    destination.processed.clear();

    skylark.loadConfig(config).getMigration("default").run(workdir, ImmutableList.of("HEAD"));

    firstIncludedRef =
        (GitRevision) Iterables.getOnlyElement(destination.processed).getOriginRef();
    // Still only change is the one that changed included files.
    assertThat(firstIncludedRef.getHash()).isEqualTo(firstExpected);

    // Add another included file, and make sure we only get the 2 included changes, and the
    // intervening excluded one is absent.
    writeFile(remote, "--parents/included_file_2.txt", "some content");
    repo.add().files("--parents/included_file_2.txt").run();
    git("commit", "-m", "included_file_2", "--date", COMMIT_TIME);

    String secondExpected = repo.parseRef("HEAD");

    destination.processed.clear();

    skylark.loadConfig(config).getMigration("default").run(workdir, ImmutableList.of("HEAD"));

    assertThat(destination.processed).hasSize(2);

    assertThat(destination.processed.get(0).getOriginRef().asString()).isEqualTo(firstExpected);
    assertThat(destination.processed.get(1).getOriginRef().asString()).isEqualTo(secondExpected);
  }

  @Test
  public void doNotSkipCommitsBecauseTreeIsIdenticalInSimpleRootMode() throws Exception {
    // For legacy compatibility, if origin_files includes the repo root (roots = [""]), we still
    // include commits even if they don't change the tree. We exclude such commits if the roots are
    // limited.
    git("commit", "-m", "empty_commit", "--date", COMMIT_TIME, "--allow-empty");
    GitRevision firstRef = origin.resolve(firstCommitRef);
    List<Change<GitRevision>> changes = newReader().changes(firstRef, origin.resolve("HEAD"))
        .getChanges();
    assertThat(Iterables.getOnlyElement(changes).getMessage()).contains("empty_commit");
  }

  @Test
  public void includeBranchCommitLogs() throws Exception {
    git("checkout", "-b", "the-branch");
    Files.write(remote.resolve("branch-file.txt"), new byte[0]);
    git("add", "branch-file.txt");
    git("commit", "-m", "i hope this is included in the migrated message!");
    git("checkout", defaultBranch);

    // Make a commit on mainline so that Git doesn't turn this into a fast-forward.
    Files.write(remote.resolve("mainline-file.txt"), new byte[0]);
    git("add", "mainline-file.txt");
    git("commit", "-m", "mainline message!");
    git("merge", "the-branch");

    moreOriginArgs = "include_branch_commit_logs = True";
    origin = origin();

    GitRevision firstRef = origin.resolve(firstCommitRef);
    List<Change<GitRevision>> changes = newReader().changes(firstRef, origin.resolve("HEAD"))
        .getChanges();
    assertThat(changes).hasSize(2);

    assertThat(changes.get(0).getMessage())
        .contains("mainline message!");
    assertThat(changes.get(1).getMessage())
        .contains(ChangeReader.BRANCH_COMMIT_LOG_HEADING);
    assertThat(changes.get(1).getMessage())
        .contains("i hope this is included in the migrated message!");
  }

  @Test
  public void canResumeFromBranch() throws Exception {
    git("checkout", "-b", "the-branch");
    Files.write(remote.resolve("branch-file.txt"), new byte[0]);
    git("add", "branch-file.txt");
    git("commit", "-m", "i hope this is included in the migrated message!");
    Files.write(remote.resolve("branch-file.txt"), new byte[] {12});
    git("add", "branch-file.txt");
    git("commit", "-m", "i hope this too is included in the migrated message!");
    git("checkout", defaultBranch);
    git("checkout", "-b", "other-branch");
    Files.write(remote.resolve("branch-file2.txt"), new byte[0]);
    git("add", "branch-file2.txt");
    git("commit", "-m", "Other branch!");
    String branch2 = repo.parseRef("HEAD");
    Files.write(remote.resolve("branch-file2.txt"), new byte[] {12});
    git("add", "branch-file2.txt");
    git("commit", "-m", "other branch2!");
    git("merge", "the-branch");
    git("checkout", defaultBranch);

    // Make a commit on mainline so that Git doesn't turn this into a fast-forward.
    Files.write(remote.resolve("mainline-file.txt"), new byte[0]);
    git("add", "mainline-file.txt");
    git("commit", "-m", "mainline message!");

    git("merge", "other-branch");
    options.gitOrigin.historyIsNonLinear = true;
    moreOriginArgs = "first_parent = False";
    origin = origin();
    List<Change<GitRevision>> changes =
        newReader().changes(null, origin.resolve("HEAD")).getChanges();
    List<Change<GitRevision>> handledChanges =
        changes.stream()
            .takeWhile(c -> !c.getRevision().getHash().equals(branch2))
            .collect(toImmutableList());
    assertThat(changes).hasSize(8);
    assertThat(changes.get(0).getMessage()).contains("first file");

    List<Change<GitRevision>> changesWithRev =
        newReader().changes(origin.resolve(branch2), origin.resolve("HEAD")).getChanges();
    assertWithMessage(
            "%s\n\n skipped to %s\n\nnot to contain any in\n%s", changes, branch2, handledChanges)
        .that(changesWithRev)
        .containsNoneIn(handledChanges);
    assertThat(changesWithRev).hasSize(5);
  }

  @SuppressWarnings("unchecked")
  @Test
  public void branchCommitLogsOnlyCoverIncludedOriginFileRoots() throws Exception {
    String excludedMessage = "i hope this IS NOT included in the migrated message!";

    // Make two commits on 'the-branch' branch, one being in an excluded directory, the other
    // included.
    git("checkout", "-b", "the-branch");
    Files.write(remote.resolve("branch-file.txt"), new byte[0]);
    git("add", "branch-file.txt");
    git("commit", "-m", excludedMessage);

    Files.createDirectories(remote.resolve("include"));
    Files.write(remote.resolve("include/branch-file.txt"), new byte[0]);
    git("add", "include/branch-file.txt");
    git("commit", "-m", "i hope this is included@@@");

    git("checkout", defaultBranch);

    // Make a commit on mainline so that Git doesn't turn this into a fast-forward.
    Files.createDirectories(remote.resolve("include"));
    Files.write(remote.resolve("include/mainline-file.txt"), new byte[0]);
    git("add", "include/mainline-file.txt");
    git("commit", "-m", "mainline message!");
    git("merge", "the-branch");

    options.setForce(true);
    RecordsProcessCallDestination destination = new RecordsProcessCallDestination();
    options.testingOptions.destination = destination;
    options.setLastRevision(firstCommitRef);
    Workflow<GitRevision, Revision> wf =
        (Workflow<GitRevision, Revision>)
            skylark
                .loadConfig(
                    """
                    core.workflow(
                        name = 'default',
                        origin = git.origin(
                             url = '%s',
                             include_branch_commit_logs = True,
                        ),
                        origin_files = glob(['include/**']),
                        destination = testing.destination(),
                        mode = 'ITERATIVE',
                        authoring = authoring.pass_thru('example <example@example.com>'),
                    )
                    """
                        .formatted(url))
                .getMigration("default");

    wf.run(Files.createTempDirectory("foo"), ImmutableList.of("HEAD"));
    List<ProcessedChange> changes = destination.processed;
    assertThat(changes).hasSize(2);
    assertThat(changes.get(0).getChangesSummary()).contains("mainline message!");
    assertThat(changes.get(1).getChangesSummary()).doesNotContain(excludedMessage);
    assertThat(changes.get(1).getChangesSummary()).contains("i hope this is included@@@");
  }

  @Test
  public void partialFetchFailsWithFetchingTheWholeRepo() throws Exception {
    RecordsProcessCallDestination destination = new RecordsProcessCallDestination();
    options.testingOptions.destination = destination;
    options.setLastRevision(firstCommitRef);

    @SuppressWarnings("unchecked")
    Workflow<GitRevision, Revision> wf =
        (Workflow<GitRevision, Revision>)
            skylark
                .loadConfig(
                    """
                    core.workflow(
                        name = 'default',
                        origin = git.origin(
                             url = '%s',
                             include_branch_commit_logs = True,
                             partial_fetch = True,
                        ),
                        origin_files = glob(['**']),
                        destination = testing.destination(),
                        authoring = authoring.pass_thru('example <example@example.com>'),
                    )
                    """
                        .formatted(url))
                .getMigration("default");

    ValidationException repoException =
        assertThrows(ValidationException.class,
            () -> wf.run(Files.createTempDirectory("foo"), ImmutableList.of("HEAD")));
    assertThat(repoException).hasMessageThat().contains(
        "Config error: partial_fetch feature is not compatible with fetching the whole repo.");
  }

  @Test
  public void partialFetch_canFetchRootFile() throws Exception {
    RecordsProcessCallDestination destination = new RecordsProcessCallDestination();
    options.testingOptions.destination = destination;
    options.setLastRevision(firstCommitRef);

    Files.write(remote.resolve("file.txt"), new byte[0]);
    Files.createDirectories(remote.resolve("directory/subdir"));
    Files.write(remote.resolve("directory/file_in_dir.txt"), new byte[0]);
    Files.write(remote.resolve("directory/subdir/file_in_subdir.txt"), new byte[0]);

    git("add", "file.txt");
    git("add", "directory/file_in_dir.txt");
    git("add", "directory/subdir/file_in_subdir.txt");

    git("commit", "-m", "message");

    @SuppressWarnings("unchecked")
    Workflow<GitRevision, Revision> wf =
        (Workflow<GitRevision, Revision>)
            skylark
                .loadConfig(
                    """
                    core.workflow(
                        name = 'default',
                        origin = git.origin(
                             url = '%s',
                             include_branch_commit_logs = True,
                             partial_fetch = True,
                        ),
                        origin_files = glob(['directory/**', 'file.txt', 'directory/subdir/file_in_subdir.txt']),
                        destination = testing.destination(),
                        authoring = authoring.pass_thru('example <example@example.com>'),
                    )
                    """
                        .formatted(url))
                .getMigration("default");

    wf.run(Files.createTempDirectory("foo"), ImmutableList.of("HEAD"));

    List<ProcessedChange> changes = destination.processed;
    assertThat(changes).hasSize(1);
    assertThat(changes.get(0).filePresent("file.txt")).isTrue();
    assertThat(changes.get(0).filePresent("directory/file_in_dir.txt")).isTrue();
    assertThat(changes.get(0).filePresent("directory/subdir/file_in_subdir.txt")).isTrue();
  }

  @Test
  public void shallowFetch_happy() throws Exception {
    RecordsProcessCallDestination destination = new RecordsProcessCallDestination();
    options.testingOptions.destination = destination;
    options.setLastRevision(firstCommitRef);
    options.git.fetchDepth = 1;

    Files.write(remote.resolve("file.txt"), new byte[0]);
    Files.createDirectories(remote.resolve("directory/subdir"));
    Files.write(remote.resolve("directory/file_in_dir.txt"), new byte[0]);
    Files.write(remote.resolve("directory/subdir/file_in_subdir.txt"), new byte[0]);

    git("add", "file.txt");
    git("add", "directory/file_in_dir.txt");
    git("add", "directory/subdir/file_in_subdir.txt");

    git("commit", "-m", "message");

    @SuppressWarnings("unchecked")
    Workflow<GitRevision, Revision> wf =
        (Workflow<GitRevision, Revision>)
            skylark
                .loadConfig(
                    """
                    core.workflow(
                        name = 'default',
                        origin = git.origin(
                             url = '%s',
                             include_branch_commit_logs = True,
                             partial_fetch = True,
                        ),
                        origin_files = glob(['directory/**', 'file.txt', 'directory/subdir/file_in_subdir.txt']),
                        destination = testing.destination(),
                        authoring = authoring.pass_thru('example <example@example.com>'),
                    )
                    """
                        .formatted(url))
                .getMigration("default");

    wf.run(Files.createTempDirectory("foo"), ImmutableList.of("HEAD"));

    List<ProcessedChange> changes = destination.processed;
    assertThat(changes).hasSize(1);
    assertThat(changes.get(0).filePresent("file.txt")).isTrue();
    assertThat(changes.get(0).filePresent("directory/file_in_dir.txt")).isTrue();
    assertThat(changes.get(0).filePresent("directory/subdir/file_in_subdir.txt")).isTrue();
  }

  @Test
  public void shallowFetch_moreCommits() throws Exception {
    RecordsProcessCallDestination destination = new RecordsProcessCallDestination();
    options.testingOptions.destination = destination;
    options.setLastRevision(firstCommitRef);
    options.git.fetchDepth = 1;

    Files.write(remote.resolve("file.txt"), new byte[0]);
    Files.createDirectories(remote.resolve("directory/subdir"));
    Files.write(remote.resolve("directory/file_in_dir.txt"), new byte[0]);
    Files.write(remote.resolve("directory/subdir/file_in_subdir.txt"), new byte[0]);

    git("add", "file.txt");
    git("add", "directory/file_in_dir.txt");
    git("add", "directory/subdir/file_in_subdir.txt");

    git("commit", "-m", "message");
    Files.write(remote.resolve("file.txt"), new byte[]{42});
    git("add", "file.txt");
    git("commit", "-m", "message2");

    @SuppressWarnings("unchecked")
    Workflow<GitRevision, Revision> wf =
        (Workflow<GitRevision, Revision>)
            skylark
                .loadConfig(
                    """
                    core.workflow(
                        name = 'default',
                        mode = 'ITERATIVE',
                        origin = git.origin(
                             url = '%s',
                             include_branch_commit_logs = True,
                             partial_fetch = True,
                        ),
                        origin_files = glob(['directory/**', 'file.txt', 'directory/subdir/file_in_subdir.txt']),
                        destination = testing.destination(),
                        authoring = authoring.pass_thru('example <example@example.com>'),
                    )
                    """
                        .formatted(url))
                .getMigration("default");

    wf.run(Files.createTempDirectory("foo"), ImmutableList.of("HEAD"));

    List<ProcessedChange> changes = destination.processed;
    // There are actually 2 changes, but we only got the latest because of depth == 1
    assertThat(changes).hasSize(1);
    assertThat(changes.get(0).filePresent("file.txt")).isTrue();
    assertThat(changes.get(0).filePresent("directory/file_in_dir.txt")).isTrue();
    assertThat(changes.get(0).filePresent("directory/subdir/file_in_subdir.txt")).isTrue();
  }

  @Test
  public void partialFetchAtGitOrigin() throws Exception {
    Files.createDirectories(remote.resolve("include"));
    Files.write(remote.resolve("include/fileA.txt"), new byte[0]);
    git("add", "include/fileA.txt");
    git("commit", "-m", "not include");
    git("checkout", defaultBranch);

    Files.createDirectories(remote.resolve("include"));
    Files.write(remote.resolve("include/mainline-file.txt"), new byte[0]);
    git("add", "include/mainline-file.txt");
    git("commit", "-m", "message_a!");

    options.setForce(true);
    RecordsProcessCallDestination destination = new RecordsProcessCallDestination();
    options.testingOptions.destination = destination;
    options.setLastRevision(firstCommitRef);
    @SuppressWarnings("unchecked")
    Workflow<GitRevision, Revision> wf =
        (Workflow<GitRevision, Revision>)
            skylark
                .loadConfig(
                    """
                    core.workflow(
                        name = 'default',
                        origin = git.origin(
                             url = '%s',
                             include_branch_commit_logs = True,
                             partial_fetch = True,
                        ),
                        origin_files = glob(['include/mainline-file.txt']),
                        destination = testing.destination(),
                        mode = 'ITERATIVE',
                        authoring = authoring.pass_thru('example <example@example.com>'),
                    )
                    """
                        .formatted(url))
                .getMigration("default");

    wf.run(Files.createTempDirectory("foo"), ImmutableList.of("HEAD"));
    List<ProcessedChange> changes = destination.processed;

    assertThat(changes).hasSize(1);
    assertThat(changes.get(0).getChangesSummary()).contains("message_a!");
  }

  @Test
  public void autoDetectBranchAtGitOrigin() throws Exception {
    Files.createDirectories(remote.resolve("include"));
    Files.write(remote.resolve("include/fileA.txt"), new byte[0]);
    git("add", "include/fileA.txt");
    git("commit", "-m", "not include");
    defaultBranch = repo.getPrimaryBranch(url);
    git("checkout", defaultBranch);

    Files.createDirectories(remote.resolve("include"));
    Files.write(remote.resolve("include/mainline-file.txt"), new byte[0]);
    git("add", "include/mainline-file.txt");
    git("commit", "-m", "message_a!");

    options.setForce(true);
    RecordsProcessCallDestination destination = new RecordsProcessCallDestination();
    options.testingOptions.destination = destination;
    options.setLastRevision(firstCommitRef);
    @SuppressWarnings("unchecked")
    Workflow<GitRevision, Revision> wf =
        (Workflow<GitRevision, Revision>)
            skylark
                .loadConfig(
                    """
                    core.workflow(
                        name = 'default',
                        origin = git.origin(
                             ref = '%s',
                             url = '%s',
                             primary_branch_migration = True,
                        ),
                        origin_files = glob(['include/mainline-file.txt']),
                        destination = testing.destination(),
                        mode = 'ITERATIVE',
                        authoring = authoring.pass_thru('example <example@example.com>'),
                    )
                    """
                        .formatted((defaultBranch.equals("master") ? "main" : "master"), url))
                .getMigration("default");

    wf.run(Files.createTempDirectory("foo"), ImmutableList.of("HEAD"));
    List<ProcessedChange> changes = destination.processed;
    assertThat(changes).hasSize(1);
  }

  @Test
  public void testPartialfetchSet() throws Exception {
    origin =
        skylark.eval(
            "result",
            """
            result = git.origin(
                url = 'https://my-server.org/copybara',
                partial_fetch = True
            )
            """);
    ImmutableMultimap<String, String> actual = origin.describe(Glob.ALL_FILES);

    assertThat(actual.get("partialFetch")).containsExactly("true");
    assertThat(actual.get("url")).containsExactly("https://my-server.org/copybara");
    assertThat(origin.getRepository()).isNotNull();
  }

  @Test
  public void checkPartialFetchGitRepoName() throws Exception {
    String migrationName = "test_name";
    ModuleSet moduleSet = skylark.createModuleSet();
    for (Object module : moduleSet.getModules().values()) {
      // We mutate the module per file loaded. Not ideal but it is the best we can do.
      if (module instanceof LabelsAwareModule m) {
        m.setWorkflowName(migrationName);
      }
    }
    origin = skylark.evalWithModuleSet("result",
        "result = git.origin(\n"
            + "    url = 'https://my-server.org/copybara',\n"
            + "    partial_fetch = True"
            + ")", moduleSet);

    Path gitDir = origin.getRepository().getGitDir();

    assertThat(gitDir.getFileName().toString()).isEqualTo(
        "copy%2Ebara%2Esky%3A" + migrationName + "https%3A%2F%2Fmy-server%2Eorg%2Fcopybara");
  }

  @Test
  public void doesNotIncludeBranchCommitLogHeadingForNonMergeCommits() throws Exception {
    Files.write(remote.resolve("foofile.txt"), new byte[0]);
    git("add", "foofile.txt");
    git("commit", "-m", "i hope this is included in the migrated message!");
    moreOriginArgs = "include_branch_commit_logs = True";
    origin = origin();

    GitRevision firstRef = origin.resolve(firstCommitRef);
    List<Change<GitRevision>> changes = newReader().changes(firstRef, origin.resolve("HEAD"))
        .getChanges();
    String message = Iterables.getOnlyElement(changes).getMessage();
    assertThat(message).doesNotContain(ChangeReader.BRANCH_COMMIT_LOG_HEADING);
    assertThat(message).contains("i hope this is included in the migrated message!");
  }

  @Test
  public void testDescribe() throws RepoException, ValidationException {
    ImmutableMultimap<String, String> actual = origin.describe(Glob.ALL_FILES);
    assertThat(actual.get("type")).containsExactly("git.origin");
    assertThat(actual.get("repoType")).containsExactly("GIT");
    assertThat(actual.get("partialFetch")).isEmpty();
    assertThat(actual.get("root")).isEmpty();
  }

  @Test
  public void testDescribe_withTopLevelFiles_hasSpecificRootsDefined()
      throws RepoException, ValidationException {
    // TODO(b/548593484): Remove temporary feature flag.
    options.general.setTemporaryFeaturesForTest(ImmutableMap.of("root_with_files", "true"));

    Glob glob =
        createGlob(
            ImmutableList.of(
                "foo/bar/file.txt", "dir/*", "recursive/**", "meta/dir/*.java", "license"));
    ImmutableSetMultimap<String, String> actual = origin.describe(glob);

    assertThat(actual.get("root")).isEmpty();
    assertThat(actual.get("fileRoot")).containsExactly("foo/bar/file.txt", "license");
    assertThat(actual.get("recursiveRoot")).containsExactly("recursive");
    assertThat(actual.get("metaRoot")).containsExactly("dir", "meta/dir");
  }

  @Test
  public void testCredentials() throws Exception {
    Path credentialsFile = Files.createTempFile("credentials", "test");
    Files.write(credentialsFile, "https://user:SECRET@somehost.com".getBytes(UTF_8));
    options.git.credentialHelperStorePath = credentialsFile.toString();

    GitRepository repository = origin().getRepository();
    UserPassword result = repository
        .credentialFill("https://somehost.com/foo/bar");

    assertThat(result.getUsername()).isEqualTo("user");
    assertThat(result.getPassword_BeCareful()).isEqualTo("SECRET");
  }

  @Test
  public void testCredentialsFromConfig() throws Exception {
    options.git.useConfigCredentials = true;
    origin =
        skylark.eval(
            "result",
            """
            result = git.origin(
                url = 'https://my-server.org/copybara',
                ref = 'main',
                credentials = credentials.username_password(
                  credentials.static_value('test@example.com'),
                  credentials.static_secret('password', 'top_secret'))
                )\
            """);
    assertThat(origin.describeCredentials()).isNotEmpty();
    GitRepository repository = origin.getRepository();
    UserPassword result = repository
        .credentialFill("https://my-server.org/copybara");
    assertThat(result.getUsername()).isEqualTo("test@example.com");
    assertThat(result.getPassword_BeCareful()).isEqualTo("top_secret");
  }

  @Test
  public void getRepository_partialFetch() throws Exception {
    options.git.useConfigCredentials = true;
    skylark.addConfigFile(
        "devtools/copybara/policy/github.origin.allowlist.textproto", "thisIsNotRead");
    origin =
        skylark.eval(
            "result",
            """
            result = git.github_origin(
                url = 'https://github.com/google/copybara',
                ref = 'main',
                partial_fetch = True,
                enable_lfs = True,
                credentials = credentials.username_password(
                  credentials.static_value('test@example.com'),
                  credentials.static_secret('password', 'top_secret'))
                )\
            """);

    GitRepository repository = origin.getRepository();

    assertThat(repository).isNotNull();
    assertThat(repository.simpleCommand("config", "extensions.partialClone").getStdout().trim())
        .isEqualTo("origin");
    assertThat(repository.simpleCommand("config", "remote.origin.url").getStdout().trim())
        .isEqualTo("https://github.com/google/copybara");
    UserPassword result = repository.credentialFill("https://github.com/google/copybara");
    assertThat(result.getUsername()).isEqualTo("test@example.com");
    assertThat(result.getPassword_BeCareful()).isEqualTo("top_secret");
  }

  private GitRevision getLastCommitRef() throws RepoException, ValidationException {
    String head = repo.parseRef("HEAD");
    String lastCommit = head.substring(0, head.length() - 1);
    return origin.resolve(lastCommit);
  }

  private void singleFileCommit(String author, String commitMessage, String fileName,
      String fileContent) throws Exception {
    Path path = remote.resolve(fileName);
    Files.createDirectories(path.getParent());
    Files.write(path, fileContent.getBytes(UTF_8));
    repo.add().files(fileName).run();
    git("commit", "-m", commitMessage, "--author=" + author);
  }

  private void createBranch(String branchName) throws RepoException {
    repo.simpleCommand("checkout", "-b", branchName);
  }

  @Test
  public void lastRevisionMap_invalidLength() throws Exception {
    options.gitOrigin.lastRevisionMap = ImmutableMap.of("abc", "def");

    ValidationException e =
        assertThrows(ValidationException.class, () -> origin().resolveLastRev("HEAD"));
    assertThat(e)
        .hasMessageThat()
        .contains("must map a full SHA-1 hash to a full SHA-256 hash or vice versa");
  }

  @Test
  public void lastRevisionMap_hexWithUnsupportedLength() throws Exception {
    // Valid hex, but 41 and 63 characters long.
    options.gitOrigin.lastRevisionMap =
        ImmutableMap.of(
            "99ab4b1306bd3ca616ce78de796f2b86ac7c92650",
            "703a58eebcfb2e5ef46e8cb4ca9399df2196fbde9c325603ed61ce7b848bb24");

    ValidationException e =
        assertThrows(ValidationException.class, () -> origin().resolveLastRev("HEAD"));
    assertThat(e)
        .hasMessageThat()
        .contains("must map a full SHA-1 hash to a full SHA-256 hash or vice versa");
  }

  @Test
  public void lastRevisionMap_sameLength() throws Exception {
    options.gitOrigin.lastRevisionMap =
        ImmutableMap.of(
            "99ab4b1306bd3ca616ce78de796f2b86ac7c9265", "4b825dc642cb6eb9a060e54bf8d69288fbee4904");

    ValidationException e =
        assertThrows(ValidationException.class, () -> origin().resolveLastRev("HEAD"));
    assertThat(e)
        .hasMessageThat()
        .contains("must map a full SHA-1 hash to a full SHA-256 hash or vice versa");
  }

  @Test
  public void lastRevisionMap_urlValueRejected() throws Exception {
    String oldHash = "99ab4b1306bd3ca616ce78de796f2b86ac7c9265";
    // 64 characters long, like a SHA-256 hash.
    String urlValue = "https://example.com/some/other/repository/that/is/64/chars/long1";
    options.gitOrigin.lastRevisionMap = ImmutableMap.of(oldHash, urlValue);
    GitOrigin gitOrigin = origin();

    ValidationException e =
        assertThrows(ValidationException.class, () -> gitOrigin.resolveLastRev(oldHash));
    assertThat(e)
        .hasMessageThat()
        .contains("must map a full SHA-1 hash to a full SHA-256 hash or vice versa");
    e = assertThrows(ValidationException.class, () -> gitOrigin.resolve(oldHash));
    assertThat(e)
        .hasMessageThat()
        .contains("must map a full SHA-1 hash to a full SHA-256 hash or vice versa");
  }

  @Test
  public void lastRevisionMap_nonHexValueRejected() throws Exception {
    String oldHash = "99ab4b1306bd3ca616ce78de796f2b86ac7c9265";
    String upperCaseHash = "703A58EEBCFB2E5EF46E8CB4CA9399DF2196FBDE9C325603ED61CE7B848BB248";
    options.gitOrigin.lastRevisionMap = ImmutableMap.of(oldHash, upperCaseHash);

    ValidationException e =
        assertThrows(ValidationException.class, () -> origin().resolveLastRev(oldHash));
    assertThat(e)
        .hasMessageThat()
        .contains("must map a full SHA-1 hash to a full SHA-256 hash or vice versa");
  }

  @Test
  public void lastRevisionMap_valueResolvingToDifferentCommitRejected() throws Exception {
    // A branch whose name looks like a hash of the other format resolves to a commit with another
    // hash. Git reads a hash-like name of the repo's own format as an object ID instead.
    String sha1 = "99ab4b1306bd3ca616ce78de796f2b86ac7c9265";
    String sha256 = "703a58eebcfb2e5ef46e8cb4ca9399df2196fbde9c325603ed61ce7b848bb248";
    String oldHash = repoFormat == GitHashAlgorithm.SHA1 ? sha1 : sha256;
    String branchName = repoFormat == GitHashAlgorithm.SHA1 ? sha256 : sha1;
    git("branch", branchName);
    options.gitOrigin.lastRevisionMap = ImmutableMap.of(oldHash, branchName);
    GitOrigin gitOrigin = origin();

    ValidationException e =
        assertThrows(ValidationException.class, () -> gitOrigin.resolveLastRev(oldHash));
    assertThat(e).hasMessageThat().contains("It must be a commit hash in the origin repository");
    e = assertThrows(ValidationException.class, () -> gitOrigin.resolve(oldHash));
    assertThat(e).hasMessageThat().contains("It must be a commit hash in the origin repository");
  }

  @Test
  public void lastRevisionMap_multipleElements() throws Exception {
    options.gitOrigin.lastRevisionMap =
        ImmutableMap.of(
            "99ab4b1306bd3ca616ce78de796f2b86ac7c9265",
            "703a58eebcfb2e5ef46e8cb4ca9399df2196fbde9c325603ed61ce7b848bb248",
            "14868b0e768962363f76e7f2b7cb776002ae5f74ad906c77ac0b8413c8caf921",
            "4b825dc642cb6eb9a060e54bf8d69288fbee4904");
    // Because the new mapped hash doesn't actually exist in the local Git test repo,
    // resolving it fails with a CannotResolveRevisionException
    // that references the new hash value to prove the hash was translated correctly.
    GitOrigin gitOrigin = origin();

    CannotResolveRevisionException e =
        assertThrows(
            CannotResolveRevisionException.class,
            () -> gitOrigin.resolveLastRev("99ab4b1306bd3ca616ce78de796f2b86ac7c9265"));
    assertThat(e)
        .hasMessageThat()
        .contains(
            "Cannot find reference(s):"
                + " [703a58eebcfb2e5ef46e8cb4ca9399df2196fbde9c325603ed61ce7b848bb248");
  }
}
