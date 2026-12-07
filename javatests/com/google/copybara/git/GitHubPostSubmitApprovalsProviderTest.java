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
public final class GitHubPostSubmitApprovalsProviderTest {
  private OptionsBuilder builder;
  private GitTestUtil gitTestUtil;
  private TestingConsole console;
  private GitRepository gitRepository;
  private GetCommitHistoryParams params;
  private static final String PROJECT_URL = "https://github.com/google/copybara";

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
    Path repoGitDir = Files.createTempDirectory("githubPostSubmitApprovalProvider-repoGitDir");
    gitRepository = GitRepository.newRepo(true, repoGitDir, GitTestUtil.getGitEnv()).init();
    gitTestUtil = new GitTestUtil(builder);
    gitTestUtil.mockRemoteGitRepos();
  }

  private ApprovalsProvider getApprovalProviderUnderTest(
      GitHubOptions gitHubOptions, String projectUrl, String branch) throws Exception {
    return new GitHubPostSubmitApprovalsProvider(
        branch,
        new GitHubSecuritySettingsValidator(
            gitHubOptions.newGitHubApiSupplier(projectUrl, null, null), console),
        new GitHubUserApprovalsValidator(
            gitHubOptions.newGitHubApiSupplier(projectUrl, null, null),
            gitHubOptions.newGitHubGraphQlApiSupplier(projectUrl, null, null),
            console,
            params));
  }

  private ApprovalsProvider getApprovalProviderUnderTest(GitHubOptions gitHubOptions, String branch)
      throws Exception {
    return getApprovalProviderUnderTest(gitHubOptions, PROJECT_URL, branch);
  }

  private ApprovalsProvider getApprovalProviderUnderTest(GitHubOptions gitHubOptions)
      throws Exception {
    return getApprovalProviderUnderTest(gitHubOptions, "main");
  }

  private ImmutableList<ChangeWithApprovals> generateChangeList(
      GitRepository gitRepository, String project, String... shas) throws Exception {
    return generateChangeListWithHost(gitRepository, "github.com", project, shas);
  }

  private ImmutableList<ChangeWithApprovals> generateChangeListWithHost(
      GitRepository gitRepository, String host, String project, String... shas) throws Exception {
    ImmutableList.Builder<ChangeWithApprovals> changes = ImmutableList.builder();
    for (String sha : shas) {
      GitRevision revision =
          new GitRevision(
              gitRepository,
              sha,
              "reviewRef_unused",
              "main",
              ImmutableListMultimap.of(),
              String.format("https://%s/%s", host, project));
      Change<GitRevision> change =
          new Change<>(
              revision,
              new Author("copybarauser", "copybarauser@google.com"),
              "placeholder message",
              ZonedDateTime.now(ZoneId.of("America/Los_Angeles")),
              ImmutableListMultimap.of());
      ChangeWithApprovals changeWithApprovals = new ChangeWithApprovals(change);
      changes.add(changeWithApprovals);
    }
    return changes.build();
  }

  @Test
  public void testGitHubPostSubmitApprovalsProvider_withEmptyChangeList() throws Exception {
    ApprovalsProvider underTest = getApprovalProviderUnderTest(builder.github);
    ImmutableList<ChangeWithApprovals> changes = ImmutableList.of();
    ApprovalsResult approvalsResult = underTest.computeApprovals(changes, null, console);
    assertThat(approvalsResult.getChanges()).isEmpty();
  }

  @Test
  public void
      testGitHubPostSubmitApprovalsProvider_fullyCompliantChangeListWithNullSetBranch_infersDefaultBranch()
          throws Exception {
    gitTestUtil.mockApi(
        eq("GET"),
        eq("https://api.github.com/repos/google/copybara"),
        GitTestUtil.mockResponse("{" + "\"default_branch\": \"main\"" + "}"));
    gitTestUtil.mockApi(
        eq("GET"),
        eq("https://api.github.com/orgs/google"),
        GitTestUtil.mockResponse("{\"two_factor_requirement_enabled\":true}"));
    gitTestUtil.mockApi(
        eq("POST"),
        eq("https://api.github.com/graphql"),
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
    ApprovalsProvider underTest = getApprovalProviderUnderTest(builder.github, null);
    ImmutableList<ChangeWithApprovals> changes =
        generateChangeList(
            gitRepository, "google/copybara", "3368ee55bcad7df67a18b588144e0888d6fa93ac");
    ApprovalsResult approvalsResult = underTest.computeApprovals(changes, null, console);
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
  public void testGitHubPostSubmitApprovalsProvider_withFullyCompliantChangeList()
      throws Exception {
    gitTestUtil.mockApi(
        eq("GET"),
        eq("https://api.github.com/orgs/google"),
        GitTestUtil.mockResponse("{\"two_factor_requirement_enabled\":true}"));
    gitTestUtil.mockApi(
        eq("POST"),
        eq("https://api.github.com/graphql"),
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
    ApprovalsProvider underTest = getApprovalProviderUnderTest(builder.github);
    ImmutableList<ChangeWithApprovals> changes =
        generateChangeList(
            gitRepository, "google/copybara", "3368ee55bcad7df67a18b588144e0888d6fa93ac");
    ApprovalsResult approvalsResult = underTest.computeApprovals(changes, null, console);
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
  public void testGitHubPostSubmitApprovalsProvider_withCompliantOrgSettingsButNoApprovals()
      throws Exception {
    gitTestUtil.mockApi(
        eq("GET"),
        eq("https://api.github.com/orgs/google"),
        GitTestUtil.mockResponse("{\"two_factor_requirement_enabled\":true}"));
    gitTestUtil.mockApi(
        eq("POST"),
        eq("https://api.github.com/graphql"),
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
                                            "state": "CHANGES_REQUESTED"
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
    ApprovalsProvider underTest = getApprovalProviderUnderTest(builder.github);
    ImmutableList<ChangeWithApprovals> changes =
        generateChangeList(
            gitRepository, "google/copybara", "3368ee55bcad7df67a18b588144e0888d6fa93ac");
    ApprovalsResult approvalsResult =
        underTest.computeApprovals(changes, /* labelFinder= */ null, console);
    assertThat(approvalsResult.getChanges()).isNotEmpty();
    assertThat(Iterables.getOnlyElement(approvalsResult.getChanges()).getPredicates())
        .containsExactly(
            new UserPredicate(
                "copybaraauthor",
                UserPredicate.UserPredicateType.OWNER,
                Iterables.getLast(changes).getChange().getRevision().getUrl(),
                "GitHub user 'copybaraauthor' authored change with sha"
                    + " '3368ee55bcad7df67a18b588144e0888d6fa93ac'."),
            new StatementPredicate(
                GitHubSecuritySettingsValidator.TWO_FACTOR_PREDICATE_TYPE,
                "Whether the organization that the change originated from has two factor"
                    + " authentication requirement enabled.",
                Iterables.getLast(changes).getChange().getRevision().getUrl()));
  }

  @Test
  public void testGitHubPostSubmitApprovalsProvider_withUnTrustWorthyOrgAndRepoSettings()
      throws Exception {
    gitTestUtil.mockApi(
        "GET",
        "https://api.github.com/orgs/google/installations?per_page=100",
        GitTestUtil.mockResponse("{\"installations\":[{\"app_id\": -1}]}"));
    gitTestUtil.mockApi(
        "GET",
        "https://api.github.com/orgs/google",
        GitTestUtil.mockResponse("{\"two_factor_requirement_enabled\":false}"));
    gitTestUtil.mockApi(
        eq("POST"),
        eq("https://api.github.com/graphql"),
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
                            "oid": \"3368ee55bcad7df67a18b588144e0888d6fa93ac\",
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
    ApprovalsProvider underTest = getApprovalProviderUnderTest(builder.github);
    ImmutableList<ChangeWithApprovals> changes =
        generateChangeList(
            gitRepository, "google/copybara", "3368ee55bcad7df67a18b588144e0888d6fa93ac");
    ApprovalsResult approvalsResult = underTest.computeApprovals(changes, null, console);
    assertThat(approvalsResult.getChanges().size()).isEqualTo(changes.size());
    assertThat(Iterables.getOnlyElement(approvalsResult.getChanges()).getPredicates())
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
  public void testGitHubPostSubmitApprovalsProvider_withFullyCompliantChangeList_withRetry()
      throws Exception {
    gitTestUtil.mockApi(
        eq("GET"),
        eq("https://api.github.com/orgs/google"),
        GitTestUtil.mockResponse("{\"two_factor_requirement_enabled\":true}"));
    gitTestUtil.mockApi(
        eq("POST"),
        eq("https://api.github.com/graphql"),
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
                            "oid": "3368ee55bcad7df67a18b588144e0888d6fa93aa",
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
                          },
                          {
                            "id": "C_notreadatall",
                            "oid": "3368ee55bcad7df67a18b588144e0888d6fa93ab",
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
                          },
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
                          },
                          {
                            "id": "C_notreadatall",
                            "oid": "3368ee55bcad7df67a18b588144e0888d6fa93ad",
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
                          },
                          {
                            "id": "C_notreadatall",
                            "oid": "3368ee55bcad7df67a18b588144e0888d6fa93ae",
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
            """),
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
                            "oid": "3368ee55bcad7df67a18b588144e0888d6fa93aa",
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
                          },
                          {
                            "id": "C_notreadatall",
                            "oid": "3368ee55bcad7df67a18b588144e0888d6fa93ab",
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
                          },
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
                          },
                          {
                            "id": "C_notreadatall",
                            "oid": "3368ee55bcad7df67a18b588144e0888d6fa93ad",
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
                          },
                          {
                            "id": "C_notreadatall",
                            "oid": "3368ee55bcad7df67a18b588144e0888d6fa93ae",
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
                          },
                          {
                            "id": "C_notreadatall",
                            "oid": "3368ee55bcad7df67a18b588144e0888d6fa93af",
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
    ApprovalsProvider underTest = getApprovalProviderUnderTest(builder.github);
    ImmutableList<ChangeWithApprovals> changes =
        generateChangeList(
            gitRepository,
            "google/copybara",
            "3368ee55bcad7df67a18b588144e0888d6fa93aa",
            "3368ee55bcad7df67a18b588144e0888d6fa93ab",
            "3368ee55bcad7df67a18b588144e0888d6fa93ac",
            "3368ee55bcad7df67a18b588144e0888d6fa93ad",
            "3368ee55bcad7df67a18b588144e0888d6fa93ae",
            "3368ee55bcad7df67a18b588144e0888d6fa93af");
    ApprovalsResult approvalsResult = underTest.computeApprovals(changes, null, console);
    assertThat(approvalsResult.getChanges()).hasSize(changes.size());
    for (ChangeWithApprovals change : changes) {
      ChangeWithApprovals resultChange =
          approvalsResult.getChanges().stream()
              .filter(c -> c.getChange().getRevision().equals(change.getChange().getRevision()))
              .findFirst()
              .orElse(null);
      assertThat(resultChange).isNotNull();

      String sha = change.getChange().getRevision().fixedReference();
      assertThat(resultChange.getPredicates())
          .containsExactly(
              new StatementPredicate(
                  GitHubSecuritySettingsValidator.TWO_FACTOR_PREDICATE_TYPE,
                  "Whether the organization that the change originated from has two factor"
                      + " authentication requirement enabled.",
                  change.getChange().getRevision().getUrl()),
              new UserPredicate(
                  "copybaraauthor",
                  UserPredicate.UserPredicateType.OWNER,
                  change.getChange().getRevision().getUrl(),
                  String.format(
                      "GitHub user 'copybaraauthor' authored change with sha '%s'.", sha)),
              new UserPredicate(
                  "copybarareviewer",
                  UserPredicate.UserPredicateType.LGTM,
                  change.getChange().getRevision().getUrl(),
                  String.format(
                      "GitHub user 'copybarareviewer' approved change with sha '%s'.", sha)));
    }
  }

  @Test
  public void testGitHubPostSubmitApprovalsProvider_withCustomHost() throws Exception {
    String customHost = "ghop.example.com";
    String customUrl = "https://" + customHost + "/google/copybara";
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
    ApprovalsProvider underTest = getApprovalProviderUnderTest(builder.github, customUrl, "main");
    ImmutableList<ChangeWithApprovals> changes =
        generateChangeListWithHost(
            gitRepository, customHost, "google/copybara", "3368ee55bcad7df67a18b588144e0888d6fa93ac");

    ApprovalsResult approvalsResult = underTest.computeApprovals(changes, null, console);

    assertThat(approvalsResult.getChanges()).isNotEmpty();
    assertThat(Iterables.getOnlyElement(approvalsResult.getChanges()).getPredicates())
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
  public void testGitHubPostSubmitApprovalsProvider_withMismatchedHost_skipsApprovals()
      throws Exception {
    ApprovalsProvider underTest = getApprovalProviderUnderTest(builder.github);
    ImmutableList<ChangeWithApprovals> changes =
        ImmutableList.<ChangeWithApprovals>builder()
            .addAll(
                generateChangeListWithHost(
                    gitRepository,
                    "ghop.example.com",
                    "google/copybara",
                    "3368ee55bcad7df67a18b588144e0888d6fa93aa"))
            .addAll(
                generateChangeListWithHost(
                    gitRepository,
                    "github.com",
                    "google/copybara",
                    "3368ee55bcad7df67a18b588144e0888d6fa93ab"))
            .build();

    ApprovalsResult approvalsResult = underTest.computeApprovals(changes, null, console);

    assertThat(approvalsResult.getChanges()).containsExactlyElementsIn(changes).inOrder();
    assertThat(approvalsResult.getChanges().get(0).getPredicates()).isEmpty();
    assertThat(approvalsResult.getChanges().get(1).getPredicates()).isEmpty();
  }
}
