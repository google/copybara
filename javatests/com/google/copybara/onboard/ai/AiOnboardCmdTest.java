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

package com.google.copybara.onboard.ai;

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.copybara.CommandEnv;
import com.google.copybara.ConfigLoader;
import com.google.copybara.ConfigLoaderProvider;
import com.google.copybara.config.Config;
import com.google.copybara.config.ConfigValidator;
import com.google.copybara.config.ValidationResult;
import com.google.copybara.exception.ValidationException;
import com.google.copybara.onboard.core.AskInputProvider.Mode;
import com.google.copybara.testing.FakeLlmClient;
import com.google.copybara.testing.OptionsBuilder;
import com.google.copybara.testing.SkylarkTestExecutor;
import com.google.copybara.util.ExitCode;
import com.google.copybara.util.console.Message.MessageType;
import com.google.copybara.util.console.testing.TestingConsole;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class AiOnboardCmdTest {

  private static final String ARCHETYPE = "# Test archetype\nUse core.workflow.";

  private static final String CONFIG =
      """
      core.workflow(
          name = "default",
          origin = git.origin(url = "https://github.com/example/origin"),
          destination = git.destination(url = "https://github.com/example/dest"),
          authoring = authoring.pass_thru("Example <example@example.com>"),
      )
      """;

  private static final String INVALID_CONFIG =
      "core.workflow(name = \"default\", origin = unknown_function())\n";

  private final OptionsBuilder optionsBuilder = new OptionsBuilder();
  private final FakeLlmClient llmClient = new FakeLlmClient();
  private final List<String> loadedPaths = new ArrayList<>();
  private TestingConsole console;
  private Path cwd;
  private AiOnboardCmd cmd;

  @Before
  public void setUp() throws Exception {
    cwd = Files.createTempDirectory("ai_onboard");
    console = new TestingConsole();
    optionsBuilder.setConsole(console).setWorkdirToRealTempDir(cwd.toString());
    optionsBuilder.aiOnboard =
        new AiOnboardOptions() {
          @Override
          public LlmClient getLlmClient() {
            return llmClient;
          }

          @Override
          public String getArchetype() {
            return ARCHETYPE;
          }
        };
    cmd = new AiOnboardCmd();
  }

  @Test
  public void failsWithoutLlmBackend() {
    optionsBuilder.aiOnboard = new AiOnboardOptions();

    ValidationException e = assertThrows(ValidationException.class, () -> run());

    assertThat(e).hasMessageThat().contains("No LLM backend is configured");
  }

  @Test
  public void failsWithoutArchetype() {
    optionsBuilder.aiOnboard =
        new AiOnboardOptions() {
          @Override
          public LlmClient getLlmClient() {
            return llmClient;
          }
        };

    ValidationException e = assertThrows(ValidationException.class, () -> run());

    assertThat(e).hasMessageThat().contains("No archetype is configured");
  }

  @Test
  public void inputsFlagAnswersWithoutAsking() throws Exception {
    optionsBuilder.generator.inputs =
        ImmutableMap.of(
            "ai_origin_path", "third_party/example",
            "ai_destination_url", "https://github.com/example/dest",
            "ai_default_author", "Example <example@example.com>");
    // FAIL never asks, so this also checks that --generator-ask is respected.
    optionsBuilder.generator.askMode = Mode.FAIL;
    llmClient.respondWith(CONFIG);

    assertThat(run()).isEqualTo(ExitCode.SUCCESS);

    String prompt = llmClient.getPrompts().get(0);
    assertThat(prompt).contains("origin_path: \"third_party/example\"");
    assertThat(prompt).contains("default_author: \"Example <example@example.com>\"");
    assertThat(prompt).contains("destination_branch: \"main\"");
  }

  @Test
  public void missingRequiredInputInFailModeReturnsCommandLineError() throws Exception {
    optionsBuilder.generator.askMode = Mode.FAIL;

    assertThat(run()).isEqualTo(ExitCode.COMMAND_LINE_ERROR);

    console
        .assertThat()
        .onceInLog(MessageType.ERROR, "Cannot resolve input field: .*ai_origin_path.*");
    assertThat(llmClient.getPrompts()).isEmpty();
  }

  @Test
  public void writesConfigFromFencedResponse() throws Exception {
    answerSurvey();
    llmClient.respondWith("Here is your config:\n```starlark\n" + CONFIG + "```\nGood luck!");

    ExitCode exit = run();

    assertThat(exit).isEqualTo(ExitCode.SUCCESS);
    assertThat(readOutput(AiOnboardCmd.DEFAULT_OUTPUT_FILE)).isEqualTo(CONFIG);
    console.assertThat().onceInLog(MessageType.PROGRESS, "Generating Copybara config\\.\\.\\.");
  }

  @Test
  public void writesToNestedPathGivenAsArgument() throws Exception {
    answerSurvey();
    llmClient.respondWith(CONFIG);

    assertThat(run("new/dir/my.bara.sky")).isEqualTo(ExitCode.SUCCESS);

    assertThat(readOutput("new/dir/my.bara.sky")).isEqualTo(CONFIG);
  }

  @Test
  public void promptContainsArchetypeAndSurveyAnswers() throws Exception {
    answerSurvey();
    llmClient.respondWith(CONFIG);

    assertThat(run()).isEqualTo(ExitCode.SUCCESS);

    assertThat(llmClient.getPrompts()).hasSize(1);
    String prompt = llmClient.getPrompts().get(0);
    assertThat(prompt).startsWith(ARCHETYPE);
    assertThat(prompt).contains("origin_path: \"third_party/example\"");
    assertThat(prompt).contains("destination_path: \"https://github.com/example/dest\"");
    assertThat(prompt).contains("destination_branch: \"release\"");
    assertThat(prompt).contains("default_author: \"Example <example@example.com>\"");
    assertThat(prompt).contains("desired_origin_files: \"everything except tests\"");
    assertThat(prompt).contains("desired_destination_files: \"everything except docs\"");
    assertThat(prompt).contains("desired_transformations: \"move the package to the root\"");
    assertThat(prompt).contains("other_requests: \"import GitHub PRs\"");
    assertThat(prompt).doesNotContain("## Repository Context");
  }

  @Test
  public void promptContainsRepoContext() throws Exception {
    List<ImmutableMap<String, String>> contextAnswers = new ArrayList<>();
    optionsBuilder.aiOnboard =
        new AiOnboardOptions() {
          @Override
          public LlmClient getLlmClient() {
            return llmClient;
          }

          @Override
          public String getArchetype() {
            return ARCHETYPE;
          }

          @Override
          public Optional<String> getRepoContext(ImmutableMap<String, String> answers) {
            contextAnswers.add(answers);
            return Optional.of("src/\n  main.py");
          }
        };
    answerSurvey();
    llmClient.respondWith(CONFIG);

    assertThat(run()).isEqualTo(ExitCode.SUCCESS);

    assertThat(contextAnswers.get(0)).containsEntry("origin_path", "third_party/example");
    assertThat(llmClient.getPrompts().get(0))
        .endsWith(
            """
            other_requests: "import GitHub PRs"

            ---
            ## Repository Context
            src/
              main.py
            """);
  }

  @Test
  public void llmFailureReturnsEnvironmentErrorAndWritesNothing() throws Exception {
    answerSurvey();
    llmClient.failWith(new LlmException("backend unavailable"));

    ExitCode exit = run();

    assertThat(exit).isEqualTo(ExitCode.ENVIRONMENT_ERROR);
    assertThat(Files.exists(cwd.resolve(AiOnboardCmd.DEFAULT_OUTPUT_FILE))).isFalse();
    console
        .assertThat()
        .onceInLog(MessageType.ERROR, "Failed to generate config: backend unavailable");
  }

  @Test
  public void emptyResponseReturnsConfigurationErrorAndWritesNothing() throws Exception {
    answerSurvey();
    llmClient.respondWith("```starlark\n\n```");

    ExitCode exit = run();

    assertThat(exit).isEqualTo(ExitCode.CONFIGURATION_ERROR);
    assertThat(Files.exists(cwd.resolve(AiOnboardCmd.DEFAULT_OUTPUT_FILE))).isFalse();
  }

  @Test
  public void existingFileIsKeptWhenUserDeclines() throws Exception {
    Path output = cwd.resolve(AiOnboardCmd.DEFAULT_OUTPUT_FILE);
    Files.writeString(output, "# original\n", UTF_8);
    console.respondNo();

    ExitCode exit = run();

    assertThat(exit).isEqualTo(ExitCode.NO_OP);
    assertThat(Files.readString(output, UTF_8)).isEqualTo("# original\n");
    // Declining happens before the survey, so the model is never called.
    assertThat(llmClient.getPrompts()).isEmpty();
  }

  @Test
  public void invalidAuthorIsRejectedAndAskedAgain() throws Exception {
    console
        .respondWithString("third_party/example")
        .respondWithString("https://github.com/example/dest")
        .respondWithString("")
        .respondWithString("not an author")
        .respondWithString("Example <example@example.com>")
        .respondWithString("")
        .respondWithString("")
        .respondWithString("")
        .respondWithString("");
    llmClient.respondWith(CONFIG);

    assertThat(run()).isEqualTo(ExitCode.SUCCESS);

    console.assertThat().onceInLog(MessageType.ERROR, "Invalid author\\..*");
    String prompt = llmClient.getPrompts().get(0);
    assertThat(prompt).contains("default_author: \"Example <example@example.com>\"");
    // Empty answers use the defaults.
    assertThat(prompt).contains("destination_branch: \"main\"");
    assertThat(prompt).contains("other_requests: \"none\"");
  }

  @Test
  public void name() {
    assertThat(cmd.name()).isEqualTo("ai_onboard");
  }

  @Test
  public void validConfigIsValidated() throws Exception {
    cmd = new AiOnboardCmd(new ConfigValidator() {}, configLoaderProvider());
    answerSurvey();
    llmClient.respondWith(CONFIG);

    assertThat(run()).isEqualTo(ExitCode.SUCCESS);

    assertThat(loadedPaths)
        .containsExactly(cwd.resolve(AiOnboardCmd.DEFAULT_OUTPUT_FILE).toString());
    console.assertThat().onceInLog(MessageType.INFO, "Wrote a valid config to .*");
  }

  @Test
  public void starlarkErrorIsReportedAndFileIsKept() throws Exception {
    cmd = new AiOnboardCmd(new ConfigValidator() {}, configLoaderProvider());
    answerSurvey();
    llmClient.respondWith("core.workflow(name = \"default\", origin = unknown_function())\n");

    assertThat(run()).isEqualTo(ExitCode.CONFIGURATION_ERROR);

    assertThat(readOutput(AiOnboardCmd.DEFAULT_OUTPUT_FILE)).contains("unknown_function");
    console.assertThat().logContains(MessageType.ERROR, "(?s).*unknown_function.*");
    console.assertThat().onceInLog(MessageType.ERROR, "Wrote generated config to .*isn't valid.*");
  }

  @Test
  public void validatorErrorIsReported() throws Exception {
    ConfigValidator validator =
        new ConfigValidator() {
          @Override
          public ValidationResult validate(Config config, String migrationName) {
            return new ValidationResult.Builder().error("Authoring not allowed").build();
          }
        };
    cmd = new AiOnboardCmd(validator, configLoaderProvider());
    answerSurvey();
    llmClient.respondWith(CONFIG);

    assertThat(run()).isEqualTo(ExitCode.CONFIGURATION_ERROR);

    assertThat(readOutput(AiOnboardCmd.DEFAULT_OUTPUT_FILE)).isEqualTo(CONFIG);
    console.assertThat().onceInLog(MessageType.ERROR, "Authoring not allowed");
  }

  @Test
  public void invalidConfigIsRepaired() throws Exception {
    FakeRepairPolicy policy = new FakeRepairPolicy().fixable().repairWith(CONFIG);
    useRepairPolicy(policy, 1);
    answerSurvey();
    llmClient.respondWith(INVALID_CONFIG);

    assertThat(run()).isEqualTo(ExitCode.SUCCESS);

    assertThat(readOutput(AiOnboardCmd.DEFAULT_OUTPUT_FILE)).isEqualTo(CONFIG);
    RepairPolicy.Request request = policy.requests.get(0);
    assertThat(request.archetype()).isEqualTo(ARCHETYPE);
    assertThat(request.config()).isEqualTo(INVALID_CONFIG);
    assertThat(request.answers()).containsEntry("origin_path", "third_party/example");
    // Includes the errors the loader only prints, like Starlark syntax errors.
    assertThat(String.join("\n", request.errors()))
        .contains("name 'unknown_function' is not defined");
    assertThat(request.repoContext()).isNull();
    console.assertThat().onceInLog(MessageType.INFO, "Wrote a valid config to .*");
  }

  @Test
  public void repoContextIsSentToRepair() throws Exception {
    FakeRepairPolicy policy = new FakeRepairPolicy().fixable().repairWith(CONFIG);
    cmd = new AiOnboardCmd(new ConfigValidator() {}, configLoaderProvider());
    optionsBuilder.aiOnboard =
        new AiOnboardOptions() {
          @Override
          public LlmClient getLlmClient() {
            return llmClient;
          }

          @Override
          public String getArchetype() {
            return ARCHETYPE;
          }

          @Override
          public Optional<RepairPolicy> getRepairPolicy() {
            return Optional.of(policy);
          }

          @Override
          public Optional<String> getRepoContext(ImmutableMap<String, String> answers) {
            return Optional.of("src/\n  main.py");
          }
        };
    answerSurvey();
    llmClient.respondWith(INVALID_CONFIG);

    assertThat(run()).isEqualTo(ExitCode.SUCCESS);

    assertThat(policy.requests.get(0).repoContext()).isEqualTo("src/\n  main.py");
  }

  @Test
  public void classifierNeedsUser_stopsWithoutRepairing() throws Exception {
    FakeRepairPolicy policy =
        new FakeRepairPolicy().needsUser("The helper isn't in any library", "Create the helper");
    useRepairPolicy(policy, 2);
    answerSurvey();
    llmClient.respondWith(INVALID_CONFIG);

    assertThat(run()).isEqualTo(ExitCode.CONFIGURATION_ERROR);

    assertThat(policy.repairCalls).isEqualTo(0);
    assertThat(readOutput(AiOnboardCmd.DEFAULT_OUTPUT_FILE)).isEqualTo(INVALID_CONFIG);
    console
        .assertThat()
        .onceInLog(
            MessageType.ERROR,
            "ai_onboard can't fix this automatically: The helper isn't in any library")
        .onceInLog(MessageType.ERROR, "To fix it: Create the helper")
        .onceInLog(MessageType.ERROR, "Wrote generated config to .*isn't valid.*");
  }

  @Test
  public void repairNeedsUser_stops() throws Exception {
    FakeRepairPolicy policy = new FakeRepairPolicy().fixable().repairNeedsUser("Needs a token");
    useRepairPolicy(policy, 2);
    answerSurvey();
    llmClient.respondWith(INVALID_CONFIG);

    assertThat(run()).isEqualTo(ExitCode.CONFIGURATION_ERROR);

    assertThat(policy.repairCalls).isEqualTo(1);
    assertThat(readOutput(AiOnboardCmd.DEFAULT_OUTPUT_FILE)).isEqualTo(INVALID_CONFIG);
    console
        .assertThat()
        .onceInLog(MessageType.ERROR, "ai_onboard can't fix this automatically: Needs a token");
  }

  @Test
  public void sameErrorsAfterRepair_stops() throws Exception {
    FakeRepairPolicy policy =
        new FakeRepairPolicy().fixable().repairWith(INVALID_CONFIG + "# still broken\n");
    useRepairPolicy(policy, 3);
    answerSurvey();
    llmClient.respondWith(INVALID_CONFIG);

    assertThat(run()).isEqualTo(ExitCode.CONFIGURATION_ERROR);

    assertThat(policy.repairCalls).isEqualTo(1);
    console
        .assertThat()
        .onceInLog(MessageType.WARNING, "The fixed config fails with the same errors.*");
  }

  @Test
  public void unchangedConfig_stops() throws Exception {
    FakeRepairPolicy policy = new FakeRepairPolicy().fixable().repairWith(INVALID_CONFIG);
    useRepairPolicy(policy, 3);
    answerSurvey();
    llmClient.respondWith(INVALID_CONFIG);

    assertThat(run()).isEqualTo(ExitCode.CONFIGURATION_ERROR);

    assertThat(policy.repairCalls).isEqualTo(1);
    console.assertThat().onceInLog(MessageType.WARNING, "The model didn't change the config.*");
  }

  @Test
  public void stopsAfterMaxAttempts() throws Exception {
    FakeRepairPolicy policy =
        new FakeRepairPolicy()
            .fixable()
            .repairWith("core.workflow(name = \"default\", origin = other_function())\n")
            .repairWith("core.workflow(name = \"default\", origin = third_function())\n");
    useRepairPolicy(policy, 2);
    answerSurvey();
    llmClient.respondWith(INVALID_CONFIG);

    assertThat(run()).isEqualTo(ExitCode.CONFIGURATION_ERROR);

    assertThat(policy.repairCalls).isEqualTo(2);
    assertThat(readOutput(AiOnboardCmd.DEFAULT_OUTPUT_FILE)).contains("third_function");
  }

  @Test
  public void llmFailureDuringRepair_stops() throws Exception {
    FakeRepairPolicy policy =
        new FakeRepairPolicy().fixable().failRepairWith(new LlmException("backend unavailable"));
    useRepairPolicy(policy, 2);
    answerSurvey();
    llmClient.respondWith(INVALID_CONFIG);

    assertThat(run()).isEqualTo(ExitCode.CONFIGURATION_ERROR);

    console
        .assertThat()
        .onceInLog(
            MessageType.WARNING, "Couldn't fix the config automatically: backend unavailable");
  }

  @Test
  public void zeroAttempts_disablesRepair() throws Exception {
    FakeRepairPolicy policy = new FakeRepairPolicy().fixable().repairWith(CONFIG);
    useRepairPolicy(policy, 0);
    answerSurvey();
    llmClient.respondWith(INVALID_CONFIG);

    assertThat(run()).isEqualTo(ExitCode.CONFIGURATION_ERROR);

    assertThat(policy.requests).isEmpty();
  }

  @Test
  public void defaultAllowsTwoRepairAttempts() throws Exception {
    FakeRepairPolicy policy =
        new FakeRepairPolicy()
            .fixable()
            .repairWith("core.workflow(name = \"default\", origin = other_unknown())\n")
            .repairWith(CONFIG);
    useRepairPolicy(policy, new AiOnboardOptions().maxRepairAttempts);
    answerSurvey();
    llmClient.respondWith(INVALID_CONFIG);

    assertThat(run()).isEqualTo(ExitCode.SUCCESS);

    assertThat(policy.repairCalls).isEqualTo(2);
    assertThat(readOutput(AiOnboardCmd.DEFAULT_OUTPUT_FILE)).isEqualTo(CONFIG);
  }

  @Test
  public void negativeAttempts_fails() {
    useRepairPolicy(new FakeRepairPolicy(), -1);

    ValidationException e = assertThrows(ValidationException.class, this::run);

    assertThat(e)
        .hasMessageThat()
        .contains("--ai-onboard-max-repair-attempts must not be negative");
  }

  /** Validates with the default validator and uses {@code policy} to repair invalid configs. */
  private void useRepairPolicy(RepairPolicy policy, int maxAttempts) {
    cmd = new AiOnboardCmd(new ConfigValidator() {}, configLoaderProvider());
    optionsBuilder.aiOnboard =
        new AiOnboardOptions() {
          @Override
          public LlmClient getLlmClient() {
            return llmClient;
          }

          @Override
          public String getArchetype() {
            return ARCHETYPE;
          }

          @Override
          public Optional<RepairPolicy> getRepairPolicy() {
            return Optional.of(policy);
          }
        };
    optionsBuilder.aiOnboard.maxRepairAttempts = maxAttempts;
  }

  /** A {@link RepairPolicy} with programmed answers that records its requests. */
  private static final class FakeRepairPolicy implements RepairPolicy {
    private final List<Request> requests = new ArrayList<>();
    private final Deque<Object> repairs = new ArrayDeque<>();
    private Classification classification = new Classification(true, "", "");
    private int repairCalls;

    @CanIgnoreReturnValue
    FakeRepairPolicy fixable() {
      classification = new Classification(true, "", "");
      return this;
    }

    @CanIgnoreReturnValue
    FakeRepairPolicy needsUser(String reason, String userAction) {
      classification = new Classification(false, reason, userAction);
      return this;
    }

    @CanIgnoreReturnValue
    FakeRepairPolicy repairWith(String config) {
      repairs.addLast(new Repair(Optional.of(config), "fixed"));
      return this;
    }

    @CanIgnoreReturnValue
    FakeRepairPolicy repairNeedsUser(String reason) {
      repairs.addLast(new Repair(Optional.empty(), reason));
      return this;
    }

    @CanIgnoreReturnValue
    FakeRepairPolicy failRepairWith(LlmException exception) {
      repairs.addLast(exception);
      return this;
    }

    @Override
    public Classification classify(Request request) {
      requests.add(request);
      return classification;
    }

    @Override
    public Repair repair(Request request) throws LlmException {
      repairCalls++;
      Object next = repairs.removeFirst();
      if (next instanceof LlmException e) {
        throw e;
      }
      return (Repair) next;
    }
  }

  /** Loads the config that the command wrote, recording each path it's asked to load. */
  private ConfigLoaderProvider configLoaderProvider() {
    SkylarkTestExecutor skylark = new SkylarkTestExecutor(optionsBuilder);
    return (configPath, sourceRef) -> {
      loadedPaths.add(configPath);
      return new ConfigLoader(
          skylark.createModuleSet(),
          skylark.createConfigFile("copy.bara.sky", Files.readString(Path.of(configPath))),
          optionsBuilder.general.getStarlarkMode());
    };
  }

  private void answerSurvey() {
    console
        .respondWithString("third_party/example")
        .respondWithString("https://github.com/example/dest")
        .respondWithString("release")
        .respondWithString("Example <example@example.com>")
        .respondWithString("everything except tests")
        .respondWithString("everything except docs")
        .respondWithString("move the package to the root")
        .respondWithString("import GitHub PRs");
  }

  private ExitCode run(String... args) throws Exception {
    return cmd.run(new CommandEnv(cwd, optionsBuilder.build(), ImmutableList.copyOf(args)));
  }

  private String readOutput(String relativePath) throws Exception {
    return Files.readString(cwd.resolve(relativePath), UTF_8);
  }
}
