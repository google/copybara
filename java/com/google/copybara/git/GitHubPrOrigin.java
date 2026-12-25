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

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableListMultimap.toImmutableListMultimap;
import static com.google.copybara.exception.ValidationException.checkCondition;
import static com.google.copybara.git.github.util.GitHubUtil.asHeadRef;
import static com.google.copybara.git.github.util.GitHubUtil.asMergeRef;
import static java.util.stream.Collectors.joining;

import com.google.auto.value.AutoValue;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.CharMatcher;
import com.google.common.base.Joiner;
import com.google.common.base.MoreObjects;
import com.google.common.base.MoreObjects.ToStringHelper;
import com.google.common.base.Preconditions;
import com.google.common.base.Splitter;
import com.google.common.collect.Collections2;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSetMultimap;
import com.google.common.collect.Iterables;
import com.google.common.collect.Sets;
import com.google.common.util.concurrent.Uninterruptibles;
import com.google.copybara.BaselinesWithoutLabelVisitor;
import com.google.copybara.Endpoint;
import com.google.copybara.GeneralOptions;
import com.google.copybara.Origin;
import com.google.copybara.approval.ApprovalsProvider;
import com.google.copybara.authoring.Authoring;
import com.google.copybara.checks.Checker;
import com.google.copybara.exception.CannotResolveRevisionException;
import com.google.copybara.exception.EmptyChangeException;
import com.google.copybara.exception.MissingPreconditionException;
import com.google.copybara.exception.RepoException;
import com.google.copybara.exception.ValidationException;
import com.google.copybara.git.GitOrigin.ReaderImpl;
import com.google.copybara.git.GitOrigin.SubmoduleStrategy;
import com.google.copybara.git.GitRepository.GitLogEntry;
import com.google.copybara.git.github.api.AuthorAssociation;
import com.google.copybara.git.github.api.CheckRun;
import com.google.copybara.git.github.api.CombinedStatus;
import com.google.copybara.git.github.api.GitHubApi;
import com.google.copybara.git.github.api.GitHubApi.IssuesAndPullRequestsSearchRequestParams;
import com.google.copybara.git.github.api.GitHubGraphQLApi;
import com.google.copybara.git.github.api.Issue;
import com.google.copybara.git.github.api.IssuesAndPullRequestsSearchResults;
import com.google.copybara.git.github.api.Label;
import com.google.copybara.git.github.api.PullRequest;
import com.google.copybara.git.github.api.Review;
import com.google.copybara.git.github.api.Status;
import com.google.copybara.git.github.api.Status.State;
import com.google.copybara.git.github.api.User;
import com.google.copybara.git.github.util.GitHubIdentifier;
import com.google.copybara.git.github.util.GitHubHost;
import com.google.copybara.git.github.util.GitHubHost.GitHubPrUrl;
import com.google.copybara.git.github.util.GitHubUtil;
import com.google.copybara.profiler.Profiler.ProfilerTask;
import com.google.copybara.revision.Change;
import com.google.copybara.transform.patch.PatchTransformation;
import com.google.copybara.util.Glob;
import com.google.copybara.util.console.Console;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.stream.Collectors;
import javax.annotation.Nullable;

/**
 * A class for reading GitHub Pull Requests
 */
public class GitHubPrOrigin implements Origin<GitRevision> {

  static final int RETRY_COUNT = 3;

  /**
   * The threshold for the number of check runs to use the manual lookup. Anything more than this,
   * we are better off using a wildcard query.
   */
  private static final int MANUAL_CHECK_RUN_LOOKUP_THRESHOLD = 5;

  public static final String GITHUB_PR_NUMBER_LABEL = "GITHUB_PR_NUMBER";
  public static final String GITHUB_BASE_BRANCH = "GITHUB_BASE_BRANCH";
  public static final String GITHUB_BASE_BRANCH_SHA1 = "GITHUB_BASE_BRANCH_SHA1";
  public static final String GITHUB_BASE_BRANCH_SHA = "GITHUB_BASE_BRANCH_SHA";
  public static final String GITHUB_PR_USE_MERGE = "GITHUB_PR_USE_MERGE";
  public static final String GITHUB_PR_TITLE = "GITHUB_PR_TITLE";
  public static final String GITHUB_PR_URL = "GITHUB_PR_URL";
  public static final String GITHUB_PR_BODY = "GITHUB_PR_BODY";
  public static final String GITHUB_PR_USER = "GITHUB_PR_USER";
  public static final String GITHUB_PR_ASSIGNEE = "GITHUB_PR_ASSIGNEE";
  public static final String GITHUB_PR_REVIEWER_APPROVER = "GITHUB_PR_REVIEWER_APPROVER";
  public static final String GITHUB_PR_REVIEWER_OTHER = "GITHUB_PR_REVIEWER_OTHER";
  public static final String GITHUB_PR_REQUESTED_REVIEWER = "GITHUB_PR_REQUESTED_REVIEWER";
  private static final String LOCAL_PR_HEAD_REF = "refs/PR_HEAD";
  public static final String GITHUB_PR_HEAD_SHA = "GITHUB_PR_HEAD_SHA";
  private static final String LOCAL_PR_MERGE_REF = "refs/PR_MERGE";
  private static final String LOCAL_PR_BASE_BRANCH = "refs/PR_BASE_BRANCH";


  private final String url;
  private final boolean useMerge;
  private final GeneralOptions generalOptions;
  private final GitOptions gitOptions;
  private final GitOriginOptions gitOriginOptions;
  private final GitHubOptions gitHubOptions;
  private final Set<String> requiredLabelsField;
  private final Set<String> requiredStatusContextNamesField;
  private final Set<String> requiredCheckRunsField;
  private final Set<String> retryableLabelsField;
  private final SubmoduleStrategy submoduleStrategy;
  private final List<String> excludedSubmodules;
  private final Console console;
  private final boolean baselineFromBranch;
  private final Boolean firstParent;
  private final Boolean partialFetch;
  private final StateFilter requiredState;
  @Nullable private final ReviewState reviewState;
  private final ImmutableSet<AuthorAssociation> reviewApprovers;
  @Nullable private final Checker endpointChecker;
  @Nullable private final PatchTransformation patchTransformation;
  @Nullable private final String branch;
  private final boolean describeVersion;
  private final GitHubHost ghHost;
  private final GitHubIdentifier gitHubIdentifier;
  private final GitHubPrOriginOptions gitHubPrOriginOptions;
  private final ApprovalsProvider provider;
  @Nullable private final CredentialFileHandler credentials;
  @Nullable private final GitRepositoryHook gitRepositoryHook;

  GitHubPrOrigin(
      String url,
      boolean useMerge,
      GeneralOptions generalOptions,
      GitOptions gitOptions,
      GitOriginOptions gitOriginOptions,
      GitHubOptions gitHubOptions,
      GitHubPrOriginOptions gitHubPrOriginOptions,
      Set<String> requiredLabels,
      Set<String> requiredStatusContextNames,
      Set<String> requiredCheckRuns,
      Set<String> retryableLabels,
      SubmoduleStrategy submoduleStrategy,
      List<String> excludedSubmodules,
      boolean baselineFromBranch,
      Boolean firstParent,
      Boolean partialClone,
      StateFilter requiredState,
      @Nullable ReviewState reviewState,
      ImmutableSet<AuthorAssociation> reviewApprovers,
      @Nullable Checker endpointChecker,
      @Nullable PatchTransformation patchTransformation,
      @Nullable String branch,
      boolean describeVersion,
      GitHubHost ghHost,
      ApprovalsProvider provider,
      @Nullable CredentialFileHandler credentials,
      @Nullable GitRepositoryHook gitRepositoryHook) {
    this.url = checkNotNull(url);
    this.useMerge = useMerge;
    this.generalOptions = checkNotNull(generalOptions);
    this.gitHubIdentifier = GitHubIdentifier.create(url);
    this.gitOptions = checkNotNull(gitOptions);
    this.gitOriginOptions = checkNotNull(gitOriginOptions);
    this.gitHubOptions = gitHubOptions;
    this.gitHubPrOriginOptions = Preconditions.checkNotNull(gitHubPrOriginOptions);
    this.requiredLabelsField = checkNotNull(requiredLabels);
    this.requiredStatusContextNamesField = checkNotNull(requiredStatusContextNames);
    this.requiredCheckRunsField = checkNotNull(requiredCheckRuns);
    this.retryableLabelsField = checkNotNull(retryableLabels);
    this.submoduleStrategy = checkNotNull(submoduleStrategy);
    this.excludedSubmodules = excludedSubmodules;
    console = generalOptions.console();
    this.baselineFromBranch = baselineFromBranch;
    this.firstParent = firstParent;
    this.partialFetch = partialClone;
    this.requiredState = checkNotNull(requiredState);
    this.reviewState = reviewState;
    this.reviewApprovers = checkNotNull(reviewApprovers);
    this.endpointChecker = endpointChecker;
    this.patchTransformation = patchTransformation;
    this.branch = branch;
    this.describeVersion = describeVersion;
    this.ghHost = ghHost;
    this.provider = checkNotNull(provider);
    this.credentials = credentials;
    this.gitRepositoryHook = gitRepositoryHook;
  }

  /** Returns the origin-level patch transformation, or {@code null} if none is configured. */
  @Nullable
  public PatchTransformation getPatchTransformation() {
    return patchTransformation;
  }

  @Override
  public GitRevision resolve(String reference) throws RepoException, ValidationException {
    checkCondition(reference != null, ""
        + "A pull request reference is expected as argument in the command line."
        + " Invoke copybara as:\n"
        + "    copybara copy.bara.sky workflow_name 12345");
    console.progress("GitHub PR Origin: Resolving reference " + reference);
    String configProjectName = ghHost.getProjectNameFromUrl(url);

    // GitHub's commit 'status' webhook provides only the commit SHA
    if (GitRevision.COMPLETE_GIT_HASH_PATTERN.matcher(reference).matches()) {
      PullRequest pr = getPrFromSha(configProjectName, reference);
      return getRevisionForPR(configProjectName, pr);
    }

    // A whole https pull request url
    Optional<GitHubPrUrl> githubPrUrl = ghHost.maybeParseGithubPrUrl(reference);
    if (githubPrUrl.isPresent()) {
      checkCondition(
          githubPrUrl.get().getProject().equals(configProjectName),
          "Project name should be '%s' but it is '%s' instead", configProjectName,
              githubPrUrl.get().getProject());
      return getRevisionForPR(
          configProjectName, getPrFromNumber(configProjectName, githubPrUrl.get().getPrNumber()));
    }
    // A Pull request number
    if (CharMatcher.digit().matchesAllOf(reference)) {
      return getRevisionForPR(
          ghHost.getProjectNameFromUrl(url),
          getPrFromNumber(configProjectName, Integer.parseInt(reference)));
    }

    // refs/pull/12345/head
    Optional<Integer> prNumber = GitHubUtil.maybeParseGithubPrFromHeadRef(reference);
    if (prNumber.isPresent()) {
      return getRevisionForPR(
          configProjectName, getPrFromNumber(configProjectName, prNumber.get()));
    }

    throw new CannotResolveRevisionException(
        String.format(
            "'%s' is not a valid reference for a GitHub Pull Request. Valid formats:"
                + "'https://%s/project/pull/1234', 'refs/pull/1234/head' or '1234'",
            reference, gitHubIdentifier.getHostName()));
  }

  @Override
  public GitRevision resolveLastRev(String reference) throws RepoException, ValidationException {
    String shaPart = Splitter.on(" ").split(reference).iterator().next();
    Matcher matcher = GitRevision.COMPLETE_GIT_HASH_PATTERN.matcher(shaPart);
    // Note that this might not work if the PR is for a different branch than the imported to
    // the destination. But in this case we cannot do that much apart from --force.
    if (matcher.matches()) {
      return new GitRevision(getRepository(), getRepository().parseRef(shaPart));
    }
    throw new CannotResolveRevisionException(String.format("'%s' is not a valid SHA.", reference));
  }

  @Override
  public GitRevision resolveAncestorRef(String ancestorRef, GitRevision descendantRev)
      throws ValidationException, RepoException {
    return GitOrigin.resolveAncestorRef(this, getRepository(), ancestorRef, descendantRev);
  }

  @Override
  @Nullable
  public String showDiff(GitRevision revisionFrom, GitRevision revisionTo) throws RepoException {
    return getRepository()
        .showDiff(
            checkNotNull(revisionFrom, "revisionFrom should not be null").getHash(),
            checkNotNull(revisionTo, "revisionTo should not be null").getHash());
  }

  /** Given a commit SHA, use the GitHub API to (try to) look up info for a corresponding PR. */
  private PullRequest getPrFromSha(String project, String sha)
      throws RepoException, ValidationException {
    GitHubApi gitHubApi =
        gitHubOptions.newGitHubRestApi(ghHost.getHost(), project, null, credentials, console);
    IssuesAndPullRequestsSearchResults searchResults =
        gitHubApi.getIssuesOrPullRequestsSearchResults(
            new IssuesAndPullRequestsSearchRequestParams(
                project,
                sha,
                IssuesAndPullRequestsSearchRequestParams.Type.PULL_REQUEST,
                IssuesAndPullRequestsSearchRequestParams.State.OPEN));

    ImmutableList<Long> prNumbers =
        searchResults.getItems().stream().map(item -> item.getNumber()).collect(toImmutableList());

    // Only migrate a pr with not-closed state and head being equal to sha
    // Usually, it will return one pr. But there might be an extreme case with multiple prs
    // available. We temporarily handle one pr now.
    for (Long prNumber : prNumbers) {
      PullRequest pullRequest = gitHubApi.getPullRequest(project, prNumber);
      if (requiredState.accepts(pullRequest) && pullRequest.getHead().getSha().equals(sha)) {
        return pullRequest;
      }
    }
    String stateClause = requiredState == StateFilter.ALL ? "" : (requiredState + " state and ");
    ImmutableList.Builder<String> refs = ImmutableList.<String>builder().add(sha);
    for (Long prNumber : prNumbers) {
      refs.add(Long.toString(prNumber));
    }
    throw new MissingPreconditionException(
        String.format("Could not find a pr with %shead being equal to sha %s", stateClause, sha),
        refs.build());
  }

  /** Given a PR number, use the GitHub API to look up the PR info. */
  private PullRequest getPrFromNumber(String project, long prNumber)
      throws RepoException, ValidationException {
    try (ProfilerTask ignore = generalOptions.profiler().start("github_api_get_pr")) {
      return gitHubOptions
          .newGitHubRestApi(ghHost.getHost(), project, null, credentials, console)
          .getPullRequest(project, prNumber);
    }
  }

  private GitRevision getRevisionForPR(String project, PullRequest prData)
      throws RepoException, ValidationException {
    GitHubApi api =
        gitHubOptions.newGitHubRestApi(ghHost.getHost(), project, null, credentials, console);
    int prNumber = (int) prData.getNumber();
    boolean actuallyUseMerge = this.useMerge;
    ImmutableListMultimap.Builder<String, String> labels = ImmutableListMultimap.builder();

    checkPrState(prData);
    checkPrBranch(project, prData);
    checkRequiredLabels(api, project, prData);
    checkRequiredStatusContextNames(api, project, prData);
    if (generalOptions.isTemporaryFeature("use_graphql_api_for_check_runs", false)) {
      GitHubGraphQLApi graphqlApi =
          gitHubOptions.newGitHubGraphQLApi(ghHost.getHost(), project, null, credentials, console);
      checkRequiredCheckRuns(graphqlApi, project, prData);
    } else {
      checkRequiredCheckRuns(api, project, prData);
    }
    checkReviewApprovers(api, project, prData, labels);

    // Fetch also the baseline branch. It is almost free and doing a roundtrip later would hurt
    // latency.
    console.progressFmt("Fetching Pull Request %d and branch '%s'",
        prNumber, prData.getBase().getRef());
    ImmutableList.Builder<String> refSpecBuilder = ImmutableList.<String>builder()
        .add(String.format("%s:%s", asHeadRef(prNumber), LOCAL_PR_HEAD_REF))
        // Prefix the branch name with 'refs/heads/' since some implementations of
        // GitRepository need the whole reference name.
        .add(String.format("refs/heads/%s:" + LOCAL_PR_BASE_BRANCH, prData.getBase().getRef()));

    if (actuallyUseMerge) {
      if (!Boolean.FALSE.equals(prData.isMergeable())) {
        refSpecBuilder.add(String.format("%s:%s", asMergeRef(prNumber), LOCAL_PR_MERGE_REF));
      } else if (forceImport()) {
        console.warnFmt(
            "PR %d is not mergeable, but continuing with PR Head instead because of %s",
            prNumber,
            GeneralOptions.FORCE);
        actuallyUseMerge = false;
      } else {
        throw new CannotResolveRevisionException(
            String.format(
                "Cannot find a merge reference for Pull Request %d."
                    + " It might have a conflict with head.",
                prNumber));
      }
    }

    ImmutableList<String> refspec = refSpecBuilder.build();
    GitFetchOptions fetchOptions =
        GitFetchOptions.builder().setForce(true).setPartialFetch(partialFetch).build();
    try (ProfilerTask ignore = generalOptions.profiler().start("fetch")) {
      getRepository().fetch(ghHost.projectAsUrl(project), refspec, fetchOptions);
    } catch (CannotResolveRevisionException e) {

      if (actuallyUseMerge && prData.isMergeable() == null && forceImport()) {
        // We can perhaps recover by fetching without the merge ref
        actuallyUseMerge = false;
        refspec = refspec.subList(0, refspec.size() - 1);
        try (ProfilerTask ignore = generalOptions.profiler().start("fetch")) {
          getRepository().fetch(ghHost.projectAsUrl(project), refspec, fetchOptions);
          e = null;
        } catch (CannotResolveRevisionException e2) {
          // Report the error from the second fetch instead of the original fetch
          e = e2;
        }
      }

      if (e != null) {
        if (actuallyUseMerge) {
          String msg =
              String.format("Cannot find a merge reference for Pull Request %d.", prNumber);
          if (Boolean.TRUE.equals(prData.isMergeable())) {
            msg += " GitHub reported that this merge reference should exist.";
          }
          throw new CannotResolveRevisionException(msg, e);
        } else {
          throw new CannotResolveRevisionException(
              String.format("Cannot find Pull Request %d.", prNumber), e);
        }
      }
    }

    String refForMigration = actuallyUseMerge ? LOCAL_PR_MERGE_REF : LOCAL_PR_HEAD_REF;
    GitRevision gitRevision = getRepository().resolveReference(refForMigration);

    String headPrSha = getRepository().resolveReference(LOCAL_PR_HEAD_REF).getHash();
    String integrateLabel = new GitHubPrIntegrateLabel(getRepository(), generalOptions,
        gitHubIdentifier, prNumber,
        prData.getHead().getLabel(),
        // The integrate SHA has to be HEAD of the PR not the merge ref, even if use_merge = True
        headPrSha)
        .toString();

    labels.putAll(
        GITHUB_PR_REQUESTED_REVIEWER,
        prData.getRequestedReviewers().stream().map(User::getLogin).collect(toImmutableList()));
    labels.put(GITHUB_PR_NUMBER_LABEL, Integer.toString(prNumber));
    labels.put(GitModule.DEFAULT_INTEGRATE_LABEL, integrateLabel);
    labels.put(GITHUB_BASE_BRANCH, prData.getBase().getRef());
    labels.put(GITHUB_PR_HEAD_SHA, headPrSha);
    labels.put(GITHUB_PR_USE_MERGE, Boolean.toString(actuallyUseMerge));

    String mergeBase = getRepository().mergeBase(refForMigration, LOCAL_PR_BASE_BRANCH);
    labels.put(GITHUB_BASE_BRANCH_SHA1, mergeBase);
    labels.put(GITHUB_BASE_BRANCH_SHA, mergeBase);

    labels.put(GITHUB_PR_TITLE, prData.getTitle());
    labels.put(GITHUB_PR_BODY, prData.getBody());
    labels.put(GITHUB_PR_URL, prData.getHtmlUrl());
    labels.put(GITHUB_PR_USER, prData.getUser().getLogin());
    labels.putAll(GITHUB_PR_ASSIGNEE, prData.getAssignees().stream()
        .map(User::getLogin)
        .collect(Collectors.toList()));

    GitRevision result =
        new GitRevision(
            getRepository(),
            gitRevision.getHash(),
            // TODO(malcon): Decide the format to use here:
            /* reviewReference= */ null,
            actuallyUseMerge ? asMergeRef(prNumber) : asHeadRef(prNumber),
            labels.build(),
            url);

    return describeVersion ? getRepository().addDescribeVersion(result) : result;
  }

  /**
   * Check that the state of the PR (i.e. {open,closed}) matches the provided value of the `state`
   * param
   */
  private void checkPrState(PullRequest prData) throws ValidationException {
    if (!forceImport() && !requiredState.accepts(prData)) {
      throw new EmptyChangeException(
          String.format("Pull Request %d is %s", prData.getNumber(), prData.getState()));
    }
  }

  /** Check that the branch name of the PR matches the provided value of the `branch` param */
  private void checkPrBranch(String project, PullRequest prData) throws ValidationException {
    if (!forceImport() && branch != null && !Objects.equals(prData.getBase().getRef(), branch)) {
      throw new MissingPreconditionException(
          String.format(
              "Invalid base branch: %s, but expected %s. Cannot migrate"
                  + " http://%s/%s/pull/%d",
              prData.getBase().getRef(),
              branch,
              gitHubIdentifier.getHostName(),
              project,
              prData.getNumber()),
          ImmutableList.of(prData.getHead().getSha(), Long.toString(prData.getNumber())));
    }
  }

  /** Check that the PR has all the labels provided in the `required_labels` param */
  private void checkRequiredLabels(GitHubApi api, String project, PullRequest prData)
      throws ValidationException, RepoException {
    Set<String> requiredLabels = getRequiredLabels();
    Set<String> retryableLabels = getRetryableLabels();
    if (forceImport() || requiredLabels.isEmpty()) {
      return;
    }
    int retryCount = 0;
    Set<String> requiredButNotPresent;
    do {
      Issue issue;
      try (ProfilerTask ignore = generalOptions.profiler().start("github_api_get_issue")) {
        issue = api.getIssue(project, prData.getNumber());
      }

      requiredButNotPresent = Sets.newHashSet(requiredLabels);
      requiredButNotPresent.removeAll(Collections2.transform(issue.getLabels(), Label::getName));
      // If we got all the labels we want or none of the ones we didn't get are retryable, return.
      if (requiredButNotPresent.isEmpty()
          || Collections.disjoint(requiredButNotPresent, retryableLabels)) {
        break;
      }
      Uninterruptibles.sleepUninterruptibly(2, TimeUnit.SECONDS);
      retryCount++;
    } while (retryCount < RETRY_COUNT);
    if (!requiredButNotPresent.isEmpty()) {
      throw new MissingPreconditionException(
          String.format(
              "Missing labels: %s - Cannot migrate http://%s/%s/pull/%d",
              requiredButNotPresent, gitHubIdentifier.getHostName(), project, prData.getNumber()),
          ImmutableList.of(prData.getHead().getSha(), Long.toString(prData.getNumber())));
    }
  }

  /**
   * Check that the PR has a state of "success" for each status whose context is in the list
   * provided in the `required_status_context_names` param
   */
  private void checkRequiredStatusContextNames(GitHubApi api, String project, PullRequest prData)
      throws ValidationException, RepoException {
    Set<String> requiredStatusContextNames = getRequiredStatusContextNames();
    if (forceImport() || requiredStatusContextNames.isEmpty()) {
      return;
    }
    try (ProfilerTask ignore = generalOptions.profiler()
        .start("github_api_get_combined_status")) {
      CombinedStatus combinedStatus = api.getCombinedStatus(project, prData.getHead().getSha());
      Set<String> requiredButNotPresent = Sets.newHashSet(requiredStatusContextNames);
      ImmutableList.Builder<Status> successStatuses = ImmutableList.builder();
      for (Status status : combinedStatus.getStatuses()) {
        if (status.getState() == State.SUCCESS) {
          successStatuses.add(status);
        }
      }
      requiredButNotPresent.removeAll(
          Collections2.transform(successStatuses.build(), Status::getContext));
      if (!requiredButNotPresent.isEmpty()) {
        throw new MissingPreconditionException(
            String.format(
                "Missing statuses: %s - Cannot migrate https://%s/%s/pull/%d",
                requiredButNotPresent, gitHubIdentifier.getHostName(), project, prData.getNumber()),
            ImmutableList.of(prData.getHead().getSha(), Long.toString(prData.getNumber())));
      }
    }
  }

  private void checkRequiredCheckRuns(GitHubGraphQLApi api, String project, PullRequest prData)
      throws ValidationException, RepoException {
    Set<String> requiredCheckRuns = getRequiredCheckRuns();
    if (forceImport() || requiredCheckRuns.isEmpty()) {
      return;
    }

    String owner = project.substring(0, project.indexOf('/'));
    String repo = project.substring(project.indexOf('/') + 1);

    ImmutableList<CheckRun> checkRuns =
        api.getCheckRunsByNameFilter(owner, repo, prData.getHead().getSha(), requiredCheckRuns);

    ImmutableListMultimap.Builder<String, CheckRun> checkRunsByName =
        ImmutableListMultimap.builder();
    for (CheckRun run : checkRuns) {
      if (run.getName() != null) {
        checkRunsByName.put(run.getName(), run);
      }
    }
    validateRequiredCheckRuns(checkRunsByName.build(), requiredCheckRuns, project, prData);
  }

  /**
   * Check that the PR has a conclusion of "success" for each check_run whose name is in the list
   * provided in the `required_check_runs` param
   */
  private void checkRequiredCheckRuns(GitHubApi api, String project, PullRequest prData)
      throws ValidationException, RepoException {
    Set<String> requiredCheckRuns = getRequiredCheckRuns();
    if (forceImport() || requiredCheckRuns.isEmpty()) {
      return;
    }

    try (ProfilerTask ignore = generalOptions.profiler().start("github_api_get_combined_status")) {
      // If there is a small number of required check runs, we can just use the API to filter by
      // name.
      ImmutableListMultimap<String, CheckRun> observedCheckRuns =
          requiredCheckRuns.size() <= MANUAL_CHECK_RUN_LOOKUP_THRESHOLD
              ? getCheckRunsByName(api, project, prData, requiredCheckRuns)
              : getCheckRuns(api, project, prData);
      validateRequiredCheckRuns(observedCheckRuns, requiredCheckRuns, project, prData);
    }
  }

  private void validateRequiredCheckRuns(
      ImmutableListMultimap<String, CheckRun> observedCheckRuns,
      Set<String> requiredCheckRuns,
      String project,
      PullRequest prData)
      throws EmptyChangeException {
    ImmutableSet.Builder<String> missingCheckRunsAggregator = ImmutableSet.builder();

    for (String requiredCheckRun : requiredCheckRuns) {
      if (!observedCheckRuns.containsKey(requiredCheckRun)) {
        missingCheckRunsAggregator.add(requiredCheckRun);
        continue;
      }
      ImmutableList<CheckRun> matchingCheckRuns = observedCheckRuns.get(requiredCheckRun);
      console.warnFmtIf(
          matchingCheckRuns.size() > 1,
          "Matching check run with name '%s' seen %s times. Consider using a"
              + " more specific name to avoid ambiguity. The instances of this check run are: %s",
          requiredCheckRun,
          matchingCheckRuns.size(),
          matchingCheckRuns);
      boolean hasMatch =
          Iterables.any(matchingCheckRuns, e -> Objects.equals(e.getConclusion(), "success"));
      if (!hasMatch) {
        missingCheckRunsAggregator.add(requiredCheckRun);
      }
    }

    if (!missingCheckRunsAggregator.build().isEmpty()) {
      throw new MissingPreconditionException(
          String.format(
              "Missing checks: %s - Cannot migrate https://%s/%s/pull/%d",
              missingCheckRunsAggregator.build(),
              gitHubIdentifier.getHostName(),
              project,
              prData.getNumber()),
          ImmutableList.of(prData.getHead().getSha(), Long.toString(prData.getNumber())));
    }
  }

  private ImmutableListMultimap<String, CheckRun> getCheckRunsByName(
      GitHubApi api, String project, PullRequest prData, Set<String> requiredCheckRuns)
      throws ValidationException, RepoException {
    ImmutableListMultimap.Builder<String, CheckRun> checkRunAggregator =
        ImmutableListMultimap.builder();
    try (ProfilerTask ignore =
        generalOptions.profiler().start("github_api_get_check_runs_by_name")) {
      for (String requiredCheckRun : requiredCheckRuns) {
        ImmutableList<CheckRun> specificCheckRuns =
            api.getCheckRuns(project, prData.getHead().getSha(), requiredCheckRun);
        checkRunAggregator.putAll(requiredCheckRun, specificCheckRuns);
      }
    }
    return checkRunAggregator.build();
  }

  private ImmutableListMultimap<String, CheckRun> getCheckRuns(
      GitHubApi api, String project, PullRequest prData) throws ValidationException, RepoException {
    try (ProfilerTask ignore = generalOptions.profiler().start("github_api_get_check_runs")) {
      ImmutableList<CheckRun> allCheckRuns =
          api.getCheckRuns(project, prData.getHead().getSha(), /* checkName= */ null);
      return allCheckRuns.stream()
          .collect(toImmutableListMultimap(CheckRun::getName, value -> value));
    }
  }

  /**
   * Check that the PR has been approved by sufficient reviewers of the correct types, in accordance
   * with the values provided in the `review_state` and `review_approvers` params
   */
  private void checkReviewApprovers(
      GitHubApi api,
      String project,
      PullRequest prData,
      ImmutableListMultimap.Builder<String, String> labelsBuilder)
      throws ValidationException, RepoException {
    if (reviewState == null) {
      return;
    }
    ImmutableList<Review> reviews = api.getReviews(project, prData.getNumber());
    ApproverState approverState =
        reviewState.shouldMigrate(reviews, reviewApprovers, prData.getHead().getSha());
    if (!forceImport() && !approverState.shouldMigrate()) {
      String rejected = "";
      if (!approverState.rejectedReviews().isEmpty()) {
        rejected =
            String.format(
                "\nThe following reviews were ignored because they don't meet "
                    + "the association requirement of %s:\n%s",
                Joiner.on(", ").join(reviewApprovers),
                approverState.rejectedReviews().entries().stream()
                    .map(e -> String.format("User %s - Association: %s", e.getKey(), e.getValue()))
                    .collect(joining("\n")));
      }
      throw new MissingPreconditionException(
          String.format(
              "Missing approvals - Cannot migrate https://%s/%s/pull/%d (origin is configured as"
                  + " %s).%s",
              gitHubIdentifier.getHostName(), project, prData.getNumber(), reviewState, rejected),
          ImmutableList.of(prData.getHead().getSha(), Long.toString(prData.getNumber())));
    }
    Set<String> approvers = new HashSet<>();
    Set<String> others = new HashSet<>();
    for (Review review : reviews) {
      if (reviewApprovers.contains(review.getAuthorAssociation())) {
        approvers.add(review.getUser().getLogin());
      } else {
        others.add(review.getUser().getLogin());
      }
    }
    labelsBuilder.putAll(GITHUB_PR_REVIEWER_APPROVER, approvers);
    labelsBuilder.putAll(GITHUB_PR_REVIEWER_OTHER, others);
  }

  @VisibleForTesting
  public GitRepository getRepository() throws RepoException {
    GitRepository repo = gitOptions.cachedBareRepoForUrl(url);
    if (credentials != null) {
      try {
        credentials.install(repo, gitOptions.getConfigCredsFile(generalOptions));
      } catch (IOException e) {
        throw new RepoException("Unable to store credentials", e);
      }
    }
    return repo;
  }

  @Override
  public Reader<GitRevision> newReader(Glob originFiles, Authoring authoring)
      throws ValidationException {
    return new ReaderImpl(
        url,
        originFiles,
        authoring,
        gitOptions,
        gitOriginOptions,
        generalOptions,
        /* includeBranchCommitLogs= */ false,
        submoduleStrategy,
        excludedSubmodules,
        firstParent,
        partialFetch,
        patchTransformation,
        /* configPath= */ null,
        /* workflowName= */ null,
        credentials,
        gitRepositoryHook) {

      /** Disable rebase since this is controlled by useMerge field. */
      @Override
      protected void maybeRebase(GitRepository repo, GitRevision ref, Path workdir)
          throws RepoException, CannotResolveRevisionException {}

      @Override
      public Optional<Baseline<GitRevision>> findBaseline(GitRevision startRevision, String label)
          throws RepoException, ValidationException {
        if (!baselineFromBranch) {
          return super.findBaseline(startRevision, label);
        }
        return findBaselinesWithoutLabel(startRevision, /* limit= */ 1).stream()
            .map(e -> new Baseline<>(e.getHash(), e))
            .findFirst();
      }

      @Override
      public ImmutableList<GitRevision> findBaselinesWithoutLabel(
          GitRevision startRevision, int limit) throws RepoException, ValidationException {
        String baseline =
            Iterables.getLast(
                startRevision.associatedLabels().get(GITHUB_BASE_BRANCH_SHA),
                Iterables.getLast(
                    startRevision.associatedLabels().get(GITHUB_BASE_BRANCH_SHA1), null));
        checkNotNull(
            baseline, "%s label should be present in %s", GITHUB_BASE_BRANCH_SHA, startRevision);

        GitRevision baselineRev = getRepository().resolveReference(baseline);
        // Don't skip the first change as it is already the baseline
        BaselinesWithoutLabelVisitor<GitRevision> visitor =
            new BaselinesWithoutLabelVisitor<>(
                originFiles, limit, Optional.empty(), /* skipFirst= */ false);
        visitChanges(baselineRev, visitor);
        return visitor.getResult();
      }

      @Override
      public Endpoint getFeedbackEndPoint(Console console) throws ValidationException {
        gitHubOptions.validateEndpointChecker(endpointChecker);
        return new GitHubEndPoint(
            gitHubOptions.newGitHubApiSupplier(url, endpointChecker, credentials, ghHost),
            url,
            console,
            ghHost,
            credentials);
      }

      /**
       * Deal with the case of useMerge. We have a new commit (the merge) and first-parent from that
       * commit doesn't work for this case.
       */
      @Override
      public ChangesResponse<GitRevision> changes(@Nullable GitRevision fromRef, GitRevision toRef)
          throws RepoException, ValidationException {
        checkCondition(
            toRef.associatedLabels().containsKey(GITHUB_PR_USE_MERGE),
            "Cannot determine whether 'use_merge' was set.");
        if (toRef.associatedLabel(GITHUB_PR_USE_MERGE).contains("false")) {
          return super.changes(fromRef, toRef);
        }
        GitLogEntry merge =
            Iterables.getOnlyElement(getRepository().log(toRef.getHash()).withLimit(1).run());
        // Fast-forward merge
        if (merge.parents().size() == 1) {
          return super.changes(fromRef, toRef);
        }
        // HEAD of the Pull Request
        GitRevision gitRevision = merge.parents().get(1).withLabels(toRef.associatedLabels());
        ChangesResponse<GitRevision> prChanges = super.changes(fromRef, gitRevision);
        // Merge might have an effect, but we are not interested on it if the PR doesn't touch
        // origin_files
        if (prChanges.isEmpty()) {
          return prChanges;
        }
        try {
          return ChangesResponse.forChanges(
              ImmutableList.<Change<GitRevision>>builder()
                  .addAll(prChanges.getChanges())
                  // merge commit is sourced from git log which doesn't have url context
                  .add(change(merge.commit().withUrl(url)))
                  .build());
        } catch (EmptyChangeException e) {
          throw new RepoException("Error getting the merge commit information: " + merge, e);
        }
      }
    };
  }

  @Override
  public String getLabelName() {
    return GitRepository.GIT_ORIGIN_REV_ID;
  }

  @Override
  public String getType() {
    return "git.github_pr_origin";
  }

  @VisibleForTesting
  public ReviewState getReviewState() {
    return reviewState;
  }

  @VisibleForTesting
  public Set<String> getRequiredLabels() {
    return gitHubPrOriginOptions.getRequiredLabels(requiredLabelsField);
  }

  @VisibleForTesting
  public Set<String> getRequiredStatusContextNames() {
    return gitHubPrOriginOptions.getRequiredStatusContextNames(requiredStatusContextNamesField);
  }

  @VisibleForTesting
  public Set<String> getRequiredCheckRuns() {
    return gitHubPrOriginOptions.getRequiredCheckRuns(requiredCheckRunsField);
  }

  @VisibleForTesting
  public Set<String> getRetryableLabels() {
    return gitHubPrOriginOptions.getRetryableLabels(retryableLabelsField);
  }

  @Override
  public ImmutableSetMultimap<String, String> describe(Glob originFiles) {
    ImmutableSetMultimap.Builder<String, String> builder =
        new ImmutableSetMultimap.Builder<String, String>()
            .put("type", getType())
            .put("url", url);
    if (branch != null) {
      builder.put("branch", branch);
    }
    if (!originFiles.roots().isEmpty() && !originFiles.roots().contains("")) {
      builder.putAll("root", originFiles.roots());
    }
    if (reviewState != null) {
      builder.put("review_state", reviewState.name());
      builder.putAll(
          "review_approvers", reviewApprovers.stream().map(Enum::name).collect(toImmutableList()));
    }
    if (!getRequiredLabels().isEmpty()) {
      builder.putAll(GitHubUtil.REQUIRED_LABELS, getRequiredLabels());
    }
    if (!getRequiredStatusContextNames().isEmpty()) {
      builder.putAll(GitHubUtil.REQUIRED_STATUS_CONTEXT_NAMES, getRequiredStatusContextNames());
    }
    if (!getRequiredCheckRuns().isEmpty()) {
      builder.putAll(GitHubUtil.REQUIRED_CHECK_RUNS, getRequiredCheckRuns());
    }
    if (!getRetryableLabels().isEmpty()) {
      builder.putAll(GitHubUtil.RETRYABLE_LABELS, getRetryableLabels());
    }
    return builder.build();
  }

  private boolean forceImport() {
    return generalOptions.isForced() || gitHubPrOriginOptions.forceImport;
  }

  @Override
  public ApprovalsProvider getApprovalsProvider() {
    return provider;
  }

  /** Only migrate PR in one of the following states: */
  public enum StateFilter {
    OPEN {
      @Override
      public boolean accepts(PullRequest pr) {
        return "open".equals(pr.getState());
      }
    },
    CLOSED {
      @Override
      public boolean accepts(PullRequest pr) {
        return "closed".equals(pr.getState());
      }
    },
    ALL {
      @Override
      public boolean accepts(PullRequest pr) {
        return true;
      }
    };

    public abstract boolean accepts(PullRequest pr);
  }

  @VisibleForTesting
  public enum ReviewState {
    /**
     * Requires that the current head commit has at least one valid approval
     */
    HEAD_COMMIT_APPROVED {
      @Override
      boolean shouldMigrate(ImmutableList<Review> reviews, String sha) {
        return latestOpinionatedReviews(reviews).stream()
            .filter(e -> sha.equals(e.getCommitId()))
            .anyMatch(Review::isApproved);
      }
    },
    /**
     * Any valid approval, even for old commits is good.
     */
    ANY_COMMIT_APPROVED {
      @Override
      boolean shouldMigrate(ImmutableList<Review> reviews, String sha) {
        return latestOpinionatedReviews(reviews).stream().anyMatch(Review::isApproved);
      }
    },
    /**
     * There are reviewers in the change that have commented, asked for changes or approved
     */
    HAS_REVIEWERS {
      @Override
      boolean shouldMigrate(ImmutableList<Review> reviews, String sha) {
        return !reviews.isEmpty();
      }
    },
    /**
     * Import the change regardless of the the review state. It will populate the appropriate
     * labels if found
     */
    ANY {
      @Override
      boolean shouldMigrate(ImmutableList<Review> reviews, String sha) {
        return true;
      }
    };

    ApproverState shouldMigrate(
        ImmutableList<Review> reviews, ImmutableSet<AuthorAssociation> approvers, String sha)
        throws RepoException {
      ImmutableList.Builder<Review> authorReviews = ImmutableList.builder();
      ImmutableList.Builder<Review> rejectedReviews = ImmutableList.builder();

      for (Review review : reviews) {
        // Only take into account reviews by valid approverTypes
        if (approvers.contains(review.getAuthorAssociation())) {
          authorReviews.add(review);
        } else {
          rejectedReviews.add(review);
        }
      }
      return ApproverState.create(
          shouldMigrate(authorReviews.build(), sha), rejectedReviews.build());
    }

    abstract boolean shouldMigrate(ImmutableList<Review> reviews, String sha);

    /**
     * Collapses chronological REST reviews to each reviewer's latest opinionated review ({@code
     * APPROVED}, {@code CHANGES_REQUESTED}, or {@code DISMISSED}), so that a subsequent {@code
     * CHANGES_REQUESTED} or {@code DISMISSED} supersedes an earlier {@code APPROVED} review.
     */
    private static ImmutableList<Review> latestOpinionatedReviews(ImmutableList<Review> reviews) {
      Map<String, Review> latestByUser = new LinkedHashMap<>();
      for (Review review : reviews) {
        if (!review.isOpinionated()
            || review.getUser() == null
            || review.getUser().getLogin() == null) {
          continue;
        }
        latestByUser.put(review.getUser().getLogin(), review);
      }
      return ImmutableList.copyOf(latestByUser.values());
    }
  }

  @AutoValue
  abstract static class ApproverState {
    public abstract boolean shouldMigrate();
    public abstract ImmutableListMultimap<String, String> rejectedReviews();

    public static ApproverState create(boolean shouldMigrate, ImmutableList<Review> rejectedReviews)
        throws RepoException {
      ImmutableListMultimap.Builder<String, String> rejected = ImmutableListMultimap.builder();
      for (Review review : rejectedReviews) {
        rejected.put(review.getUser().getLogin(), review.getAuthorAssociation().toString());
      }
      return new AutoValue_GitHubPrOrigin_ApproverState(shouldMigrate, rejected.build());
    }
  }

  @Override
  public ImmutableList<ImmutableSetMultimap<String, String>> describeCredentials() {
    if (credentials == null) {
      return ImmutableList.of();
    }
    return credentials.describeCredentials();
  }

  @Override
  public String toString() {
    ToStringHelper helper =
        MoreObjects.toStringHelper(this).add("ghHost", ghHost.getHost()).add("url", url);
    return helper.toString();
  }
}