/*
 * Copyright (C) 2025 Google LLC.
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
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.google.copybara.exception.ValidationException;
import com.google.copybara.testing.OptionsBuilder;
import com.google.copybara.util.console.testing.TestingConsole;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class GitHubOptionsTest {
  private GitHubOptions githubOptions;

  @Before
  public void setUp() throws Exception {
    OptionsBuilder optionsBuilder = new OptionsBuilder();
    githubOptions = new GitHubOptions(optionsBuilder.general, optionsBuilder.git);
  }

  @Test
  public void getGitRepositoryHook_returnsGitHubRepositoryHookInstance() throws Exception {
    GitRepositoryHook hook =
        githubOptions.getGitRepositoryHook(
            new GitRepositoryHook.GitRepositoryData("123", "https://github.com/foo/bar"),
            mock(CredentialFileHandler.class));

    assertThat(hook).isInstanceOf(GitHubRepositoryHook.class);
  }

  @Test
  public void getCredentialsRepo_doesNotPassFetchUrl() throws Exception {
    OptionsBuilder optionsBuilder = new OptionsBuilder().setOutputRootToTmpDir();
    GitOptions gitOptions = spy(optionsBuilder.git);
    GitHubOptions options = new GitHubOptions(optionsBuilder.general, gitOptions);

    GitRepository repo = options.getCredentialsRepo(/* creds= */ null);

    assertThat(repo).isNotNull();
    verify(gitOptions).cachedBareRepoForUrl("just_for_github_api", (String) null);
  }

  @Test
  public void newGitHubApiSupplier_infersCustomHostFromUrl() throws Exception {
    OptionsBuilder optionsBuilder = new OptionsBuilder().setOutputRootToTmpDir();
    GitHubOptions options = spy(new GitHubOptions(optionsBuilder.general, optionsBuilder.git));
    TestingConsole console = new TestingConsole();

    var unused =
        options
            .newGitHubApiSupplier("https://ghop.example.com/my-org/my-repo", null, null)
            .load(console);

    verify(options)
        .newGitHubRestApi(
            eq("ghop.example.com"), eq("my-org/my-repo"), eq(null), eq(null), eq(console));
  }

  @Test
  public void newGitHubGraphQlApiSupplier_infersCustomHostFromUrl() throws Exception {
    OptionsBuilder optionsBuilder = new OptionsBuilder().setOutputRootToTmpDir();
    GitHubOptions options = spy(new GitHubOptions(optionsBuilder.general, optionsBuilder.git));
    TestingConsole console = new TestingConsole();

    var unused =
        options
            .newGitHubGraphQlApiSupplier("https://ghop.example.com/my-org/my-repo", null, null)
            .load(console);

    verify(options)
        .newGitHubGraphQLApi(
            eq("ghop.example.com"), eq("my-org/my-repo"), eq(null), eq(null), eq(console));
  }

  @Test
  public void newGitHubApiSupplier_invalidUrl_throwsValidationException() {
    TestingConsole console = new TestingConsole();

    ValidationException thrown =
        assertThrows(
            ValidationException.class,
            () ->
                githubOptions
                    .newGitHubApiSupplier("https://github.com/only-org", null, null)
                    .load(console));

    assertThat(thrown)
        .hasMessageThat()
        .contains("Cannot parse GitHub URL: https://github.com/only-org");
  }

  @Test
  public void newGitHubApiSupplier_emptyUrl_throwsValidationException() {
    TestingConsole console = new TestingConsole();

    ValidationException thrown =
        assertThrows(
            ValidationException.class,
            () -> githubOptions.newGitHubApiSupplier("", null, null).load(console));

    assertThat(thrown).hasMessageThat().contains("Empty url");
  }
}
