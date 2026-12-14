/*
 * Copyright (C) 2018 Google Inc.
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

package com.google.copybara;

import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.copybara.config.Config;
import com.google.copybara.config.ConfigValidator;
import com.google.copybara.config.ValidationResult;
import com.google.copybara.exception.RepoException;
import com.google.copybara.exception.ValidationException;
import com.google.copybara.revision.Revision;
import com.google.copybara.testing.CountingJjOptions;
import com.google.copybara.testing.DummyOrigin;
import com.google.copybara.testing.OptionsBuilder;
import com.google.copybara.testing.RecordsProcessCallDestination;
import com.google.copybara.testing.RecordsProcessCallDestination.DestinationInfoImpl;
import com.google.copybara.testing.SkylarkTestExecutor;
import com.google.copybara.util.Glob;
import com.google.copybara.util.console.Console;
import com.google.copybara.util.console.StarlarkMode;
import java.io.IOException;
import java.nio.file.Files;
import net.starlark.java.annot.Param;
import net.starlark.java.annot.StarlarkBuiltin;
import net.starlark.java.annot.StarlarkMethod;
import net.starlark.java.eval.StarlarkValue;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class ReadConfigFromChangeWorkflowTest {

  private OptionsBuilder options;
  private DummyOrigin origin;
  private RecordsProcessCallDestination destination;
  private SkylarkTestExecutor skylark;

  @Before
  public void setup() {
    options = new OptionsBuilder();
    origin = new DummyOrigin();
    destination = new RecordsProcessCallDestination();
    options.testingOptions.origin = origin;
    options.testingOptions.destination = destination;
    options.general.starlarkMode = StarlarkMode.STRICT.name();
    skylark = new SkylarkTestExecutor(options);
  }

  /**
   * A test that check that we can mutate the glob in iterative mode
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testWriterStateMaintained() throws Exception {
    options.workflowOptions.lastRevision = "0";
    String configCode = mutatingWorkflow("*");
    Config cfg = skylark.loadConfig(configCode);
    ConfigLoader constantConfigLoader =
        new ConfigLoader(
            skylark.createModuleSet(),
            skylark.createConfigFile("copy.bara.sky", configCode),
            options.general.getStarlarkMode()) {
          @Override
          protected Config doLoadForRevision(Console console, Revision revision)
              throws ValidationException {
            try {
              return skylark.loadConfig(mutatingWorkflow(revision.asString()));
            } catch (IOException e) {
              throw new AssertionError("Should not fail", e);
            }
          }
        };
    ReadConfigFromChangeWorkflow<?, ?> wf = new ReadConfigFromChangeWorkflow<>(
        (Workflow) cfg.getMigration("default"),
        options.build(),
        constantConfigLoader, new ConfigValidator() {
      @Override
      public ValidationResult validate(Config config, String migrationName) {
        return ValidationResult.EMPTY;
      }
    });

    origin.singleFileChange(0, "base", "fileB", "b");
    origin.singleFileChange(1, "one", "file1", "b");
    origin.singleFileChange(2, "two", "file2", "b");
    origin.singleFileChange(3, "three", "file3", "b");

    wf.run(Files.createTempDirectory("workdir"), ImmutableList.of("3"));
    assertThat(destination.processed).hasSize(3);
    assertThat(destination.processed.get(0).getDestinationFiles().toString()).contains("file1");
    assertThat(destination.processed.get(0).getWorkdir()).containsExactly("file1", "b");
    assertThat(destination.processed.get(1).getDestinationFiles().toString()).contains("file2");
    assertThat(destination.processed.get(1).getWorkdir()).containsExactly("file2", "b");
    assertThat(destination.processed.get(2).getDestinationFiles().toString()).contains("file3");
    assertThat(destination.processed.get(2).getWorkdir()).containsExactly("file3", "b");

    DestinationInfoImpl destinationInfo1 =
        (DestinationInfoImpl) destination.processed.get(0).getDestinationInfo();
    assertThat((Iterable<?>) destinationInfo1.getValues("filename")).containsExactly("file1");
    DestinationInfoImpl destinationInfo2 =
        (DestinationInfoImpl) destination.processed.get(1).getDestinationInfo();
    assertThat((Iterable<?>) destinationInfo2.getValues("filename")).containsExactly("file2");
    DestinationInfoImpl destinationInfo3 =
        (DestinationInfoImpl) destination.processed.get(2).getDestinationInfo();
    assertThat((Iterable<?>) destinationInfo3.getValues("filename")).containsExactly("file3");
  }

  @Test
  public void jjRepo_createdWithChangeConfigDestinationFiles() throws Exception {
    CountingJjOptions jjOptions = new CountingJjOptions(options.general);
    options.jj = jjOptions;
    options.workflowOptions.lastRevision = "0";
    skylark = new SkylarkTestExecutor(options).withStaticModules(ImmutableSet.of(JjTest.class));
    String headConfig = jjWorkflow("head");
    ConfigLoader changeConfigLoader =
        new ConfigLoader(
            skylark.createModuleSet(),
            skylark.createConfigFile("copy.bara.sky", headConfig),
            options.general.getStarlarkMode()) {
          @Override
          protected Config doLoadForRevision(Console console, Revision revision)
              throws ValidationException {
            try {
              return skylark.loadConfig(jjWorkflow("change"));
            } catch (IOException e) {
              throw new AssertionError("Should not fail", e);
            }
          }
        };
    ReadConfigFromChangeWorkflow<?, ?> wf =
        new ReadConfigFromChangeWorkflow<>(
            (Workflow<?, ?>) skylark.loadConfig(headConfig).getMigration("default"),
            options.build(),
            changeConfigLoader,
            new ConfigValidator() {});
    origin.singleFileChange(0, "base", "change/a", "0");
    origin.singleFileChange(1, "one", "change/a", "1");

    wf.run(Files.createTempDirectory("workdir"), ImmutableList.of("1"));

    assertThat(jjOptions.lastDestinationFiles)
        .isEqualTo(Glob.createGlob(ImmutableList.of("change/**")));
  }

  @Test
  public void testGetDefinitionStack() throws Exception {
    String configCode = mutatingWorkflow("*");
    Config cfg = skylark.loadConfig(configCode);
    Workflow<?, ?> wf = (Workflow<?, ?>) cfg.getMigration("default");
    assertThat(wf.getDefinitionStack().get(0).location.file()).matches("copy\\.bara\\.sky");
    assertThat(wf.getDefinitionStack().get(1).name).matches("workflow");
  }

  private static String jjWorkflow(String dir) {
    return """
    def _use_jj(ctx):
        jj_test.use_jj_repo(ctx)
    core.workflow(
        name = 'default',
        origin = testing.origin(),
        origin_files = glob(['%1$s/**']),
        destination_files = glob(['%1$s/**']),
        destination = testing.destination(),
        transformations = [_use_jj],
        authoring = authoring.pass_thru('foo <foo@foo.com>')
    )\
    """
        .formatted(dir);
  }

  /** Loads the workflow's jj repository from a transformation. */
  @StarlarkBuiltin(name = "jj_test", documented = false, doc = "Test helpers.")
  public static final class JjTest implements StarlarkValue {
    @StarlarkMethod(
        name = "use_jj_repo",
        documented = false,
        parameters = {@Param(name = "ctx")})
    public void useJjRepo(TransformWork work) throws RepoException, ValidationException {
      var _ = work.getJjRepository();
    }
  }

  private String mutatingWorkflow(String suffix) {
    return """
        def _dynamicTransform(ctx):
            ctx.destination_info().add_value('filename', 'file%1$s')
        core.workflow(
            name = 'default',
            origin = testing.origin(),
            mode = 'ITERATIVE',
            origin_files = glob(['file%1$s']),
            destination_files = glob(['file%1$s']),
            destination = testing.destination(),
            transformations = [core.dynamic_transform(_dynamicTransform)],
            authoring = authoring.pass_thru('foo <foo@foo.com>')
        )"""
        .formatted(suffix);
  }
}
