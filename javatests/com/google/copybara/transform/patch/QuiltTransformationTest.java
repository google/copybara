/*
 * Copyright (C) 2021 Google Inc.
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

package com.google.copybara.transform.patch;

import static com.google.common.truth.Truth.assertThat;
import static com.google.copybara.testing.FileSubjects.assertThatPath;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.copybara.GeneralOptions;
import com.google.copybara.config.ConfigFile;
import com.google.copybara.config.MapConfigFile;
import com.google.copybara.exception.ValidationException;
import com.google.copybara.testing.OptionsBuilder;
import com.google.copybara.testing.SkylarkTestExecutor;
import com.google.copybara.testing.TransformWorks;
import com.google.copybara.util.console.Message.MessageType;
import com.google.copybara.util.console.testing.TestingConsole;
import com.google.copybara.shell.Command;
import com.google.copybara.shell.CommandException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Optional;
import net.starlark.java.syntax.Location;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class QuiltTransformationTest {

  private static final String OLDDIFF =
      """
      --- a/file1.txt
      +++ b/file1.txt
      @@ -1,3 +1,3 @@
       line1
      -foo
      +bar
       line3
      \\ No newline at end of file
      --- a/file2.txt
      +++ b/file2.txt
      @@ -1 +1 @@
      -bar
      +new bar
      """;

  private static final String SERIES =
      """
      # Comment line
      diff.patch
      """;

  private OptionsBuilder options;
  private PatchingOptions patchingOptions;
  private Path checkoutDir;
  private TestingConsole console;
  private SkylarkTestExecutor skylark;
  private ConfigFile patchFile;
  private ConfigFile seriesFile;

  @Before
  public void setUp() throws IOException {
    checkoutDir = Files.createTempDirectory("workdir");
    Files.createDirectories(checkoutDir);
    console = new TestingConsole();
    // QuiltTransformation needs to write and read from to real temp directory.
    options = new OptionsBuilder().setWorkdirToRealTempDir().setConsole(console);
    // GeneralOptions.getDirFactory() requires $HOME to be set. We set --output-root instead.
    options.setOutputRootToTmpDir();
    patchingOptions = options.build().get(PatchingOptions.class);
    patchingOptions.quiltBin = setUpQuiltBin(patchingOptions.getGeneralOptions());
    skylark = new SkylarkTestExecutor(options);
    ImmutableMap<String, byte[]> configFiles =
        ImmutableMap.of(
            "patches/diff.patch", OLDDIFF.getBytes(UTF_8),
            "patches/series", SERIES.getBytes(UTF_8));
    patchFile = new MapConfigFile(configFiles, "patches/diff.patch");
    seriesFile = new MapConfigFile(configFiles, "patches/series");
  }

  // Returns "quilt" if the "quilt" command can execute successfully. Otherwise, returns the path
  // to the quilt binary from build-time data dependency.
  private static String setUpQuiltBin(GeneralOptions options) {
    // Try executing "quilt --version" to see if "quilt" command can run.
    Command cmd =
        new Command(new String[]{"quilt", "--version"}, options.getEnvironment(), null);
    boolean success = false;
    try {
      options.newCommandRunner(cmd).execute();
      success = true;
    } catch (CommandException e) {
      // "success" remains false.
    }
    if (success) {
      return "quilt";
    }
    Path runtime = Paths.get(System.getenv("TEST_SRCDIR"))
        .resolve(System.getenv("TEST_WORKSPACE"))
        .resolve("third_party/quilt");
    return runtime.resolve("quilt").toAbsolutePath().toString();
  }

  @Test
  public void transformationZeroChangeTest() throws Exception {
    Files.write(checkoutDir.resolve("file1.txt"), "line1\nfoo\nline3".getBytes(UTF_8));
    Files.write(checkoutDir.resolve("file2.txt"), "bar\n".getBytes(UTF_8));
    QuiltTransformation transform =
        new QuiltTransformation(
            Optional.of(seriesFile),
            ImmutableList.of(patchFile),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "",
            Location.BUILTIN,
            "patches",
            /* stripHunkHeaders= */ false);

    transform.transform(TransformWorks.of(checkoutDir, "testmsg", console));

    assertThatPath(checkoutDir)
        .containsFile("file1.txt", "line1\nbar\nline3")
        .containsFile("file2.txt", "new bar\n")
        .containsFile("patches/diff.patch", OLDDIFF)
        .containsFile("patches/series", SERIES)
        .containsNoMoreFiles();
  }

  @Test
  public void skipSkippedPatchTest() throws Exception {
    Files.write(checkoutDir.resolve("file1.txt"), "line1\nfoo\nline3".getBytes(UTF_8));
    Files.write(checkoutDir.resolve("file2.txt"), "bar\n".getBytes(UTF_8));
    patchingOptions.skippedPatchFiles =
        ImmutableList.of("some/other/prefix/" + patchFile.getIdentifier());
    QuiltTransformation transform =
        new QuiltTransformation(
            Optional.of(seriesFile),
            ImmutableList.of(patchFile),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "",
            Location.BUILTIN,
            "patches",
            /* stripHunkHeaders= */ false);

    transform.transform(TransformWorks.of(checkoutDir, "testmsg", console));

    // verify that quilt skipped applying
    assertThatPath(checkoutDir)
        .containsFile("file1.txt", "line1\nfoo\nline3")
        .containsFile("file2.txt", "bar\n")
        .containsFile("patches/series", SERIES)
        .containsNoMoreFiles();
  }

  @Test
  public void transformationUpdatePatchTest() throws Exception {
    String expectedNewDiff =
        """
        --- a/file1.txt
        +++ b/file1.txt
        @@ -1,5 +1,5 @@
         new line
        \s
         line1
        -foo
        +bar
         line3
        \\ No newline at end of file
        --- a/file2.txt
        +++ b/file2.txt
        @@ -1 +1 @@
        -bar
        +new bar
        """;
    Files.write(checkoutDir.resolve("file1.txt"), "new line\n\nline1\nfoo\nline3".getBytes(UTF_8));
    Files.write(checkoutDir.resolve("file2.txt"), "bar\n".getBytes(UTF_8));
    QuiltTransformation transform =
        new QuiltTransformation(
            Optional.of(seriesFile),
            ImmutableList.of(patchFile),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "",
            Location.BUILTIN,
            "patches",
            /* stripHunkHeaders= */ false);

    transform.transform(TransformWorks.of(checkoutDir, "testmsg", console));

    assertThatPath(checkoutDir)
        .containsFile("file1.txt", "new line\n\nline1\nbar\nline3")
        .containsFile("file2.txt", "new bar\n")
        .containsFile("patches/diff.patch", expectedNewDiff)
        .containsFile("patches/series", SERIES)
        .containsNoMoreFiles();
  }

  @Test
  public void transformationNoUpdatePatchTest() throws Exception {
    patchingOptions.quiltRefreshPatches = false;
    Files.write(checkoutDir.resolve("file1.txt"), "new line\n\nline1\nfoo\nline3".getBytes(UTF_8));
    Files.write(checkoutDir.resolve("file2.txt"), "bar\n".getBytes(UTF_8));
    QuiltTransformation transform =
        new QuiltTransformation(
            Optional.of(seriesFile),
            ImmutableList.of(patchFile),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "",
            Location.BUILTIN,
            "patches",
            /* stripHunkHeaders= */ false);

    transform.transform(TransformWorks.of(checkoutDir, "testmsg", console));

    assertThatPath(checkoutDir)
        .containsFile("file1.txt", "new line\n\nline1\nbar\nline3")
        .containsFile("file2.txt", "new bar\n")
        .containsFile("patches/diff.patch", OLDDIFF)
        .containsFile("patches/series", SERIES)
        .containsNoMoreFiles();
  }

  @Test
  public void transformationExistingPatchesDirThrowsValidationException() throws Exception {
    Files.write(checkoutDir.resolve("file1.txt"), "new line\n\nline1\nfoo\nline3".getBytes(UTF_8));
    Files.write(checkoutDir.resolve("file2.txt"), "bar\n".getBytes(UTF_8));

    Path patchesDir = checkoutDir.resolve("patches");
    Files.createDirectories(patchesDir);
    Files.write(patchesDir.resolve("series"), "stale_series".getBytes(UTF_8));

    QuiltTransformation transform =
        new QuiltTransformation(
            Optional.of(seriesFile),
            ImmutableList.of(patchFile),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "",
            Location.BUILTIN,
            "patches",
            /* stripHunkHeaders= */ false);

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> transform.transform(TransformWorks.of(checkoutDir, "testmsg", console)));
    assertThat(e).hasMessageThat().contains("Destination already has a 'patches' directory");
  }

  @Test
  public void transformationExistingPatchesPathThrowsValidationException() throws Exception {
    Files.write(checkoutDir.resolve("file1.txt"), "line1\nfoo\nline3".getBytes(UTF_8));
    Files.write(checkoutDir.resolve("file2.txt"), "bar\n".getBytes(UTF_8));
    Files.createSymbolicLink(checkoutDir.resolve("patches"), checkoutDir.resolve("missing_target"));

    QuiltTransformation transform =
        new QuiltTransformation(
            Optional.of(seriesFile),
            ImmutableList.of(patchFile),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "",
            Location.BUILTIN,
            "patches",
            /* stripHunkHeaders= */ false);

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> transform.transform(TransformWorks.of(checkoutDir, "testmsg", console)));
    assertThat(e).hasMessageThat().contains("Destination already has a 'patches' directory");
  }

  @Test
  public void transformationExistingPcPathThrowsValidationException() throws Exception {
    Files.write(checkoutDir.resolve("file1.txt"), "line1\nfoo\nline3".getBytes(UTF_8));
    Files.write(checkoutDir.resolve("file2.txt"), "bar\n".getBytes(UTF_8));
    Path target = Files.createTempDirectory("existing_target");
    Files.createSymbolicLink(checkoutDir.resolve(".pc"), target);

    QuiltTransformation transform =
        new QuiltTransformation(
            Optional.of(seriesFile),
            ImmutableList.of(patchFile),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "",
            Location.BUILTIN,
            "patches",
            /* stripHunkHeaders= */ false);

    ValidationException liveTargetError =
        assertThrows(
            ValidationException.class,
            () -> transform.transform(TransformWorks.of(checkoutDir, "testmsg", console)));
    assertThat(liveTargetError)
        .hasMessageThat()
        .contains("Destination already has a '.pc' directory");
    assertThat(liveTargetError).hasMessageThat().doesNotContain(target.toString());

    Files.delete(checkoutDir.resolve("patches"));
    Files.delete(checkoutDir.resolve(".pc"));
    Files.createSymbolicLink(checkoutDir.resolve(".pc"), checkoutDir.resolve("missing_target"));

    ValidationException missingTargetError =
        assertThrows(
            ValidationException.class,
            () -> transform.transform(TransformWorks.of(checkoutDir, "testmsg", console)));
    assertThat(missingTargetError)
        .hasMessageThat()
        .contains("Destination already has a '.pc' directory");
  }

  @Test
  public void transformationPreservesUnrelatedRootSeriesFile() throws Exception {
    Files.write(checkoutDir.resolve("file1.txt"), "line1\nfoo\nline3".getBytes(UTF_8));
    Files.write(checkoutDir.resolve("file2.txt"), "bar\n".getBytes(UTF_8));
    Files.write(checkoutDir.resolve("series"), "unrelated.patch\n".getBytes(UTF_8));

    QuiltTransformation transform =
        new QuiltTransformation(
            Optional.of(seriesFile),
            ImmutableList.of(patchFile),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "",
            Location.BUILTIN,
            "patches",
            /* stripHunkHeaders= */ false);

    transform.transform(TransformWorks.of(checkoutDir, "testmsg", console));

    assertThatPath(checkoutDir)
        .containsFile("file1.txt", "line1\nbar\nline3")
        .containsFile("file2.txt", "new bar\n")
        .containsFile("series", "unrelated.patch\n")
        .containsFile("patches/diff.patch", OLDDIFF)
        .containsFile("patches/series", SERIES)
        .containsNoMoreFiles();
  }

  @Test
  public void quiltApplyWithInvalidDirectoryThrowsValidationException() throws Exception {
    Path outsideDir = Files.createTempDirectory("outside");
    Files.createSymbolicLink(checkoutDir.resolve("sub"), outsideDir);

    QuiltTransformation linkedTransform =
        new QuiltTransformation(
            Optional.of(seriesFile),
            ImmutableList.of(patchFile),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "sub/dir",
            Location.BUILTIN,
            "patches",
            /* stripHunkHeaders= */ false);

    ValidationException linkError =
        assertThrows(
            ValidationException.class,
            () -> linkedTransform.transform(TransformWorks.of(checkoutDir, "testmsg", console)));
    assertThat(linkError).hasMessageThat().contains("must not contain symbolic links");
    assertThat(Files.exists(outsideDir.resolve("dir"))).isFalse();

    QuiltTransformation parentEscapeTransform =
        new QuiltTransformation(
            Optional.of(seriesFile),
            ImmutableList.of(patchFile),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "../outside",
            Location.BUILTIN,
            "patches",
            /* stripHunkHeaders= */ false);

    ValidationException escapeError =
        assertThrows(
            ValidationException.class,
            () ->
                parentEscapeTransform.transform(
                    TransformWorks.of(checkoutDir, "testmsg", console)));
    assertThat(escapeError).hasMessageThat().contains("must be inside the checkout directory");
  }

  @Test
  public void transformationUpdateDoesNotApplyError_validationException() throws Exception {
    String diff =
        """
        --- a/file.txt
        +++ b/file.txt
        @@ -1 +1 @@
        -foo
        +new foo
        """;
    Files.write(checkoutDir.resolve("file.txt"), "bar\n".getBytes(UTF_8));
    ImmutableMap<String, byte[]> configFiles =
        ImmutableMap.of(
            "patches/diff.patch", diff.getBytes(UTF_8),
            "patches/series", SERIES.getBytes(UTF_8));
    patchFile = new MapConfigFile(configFiles, "patches/diff.patch");
    seriesFile = new MapConfigFile(configFiles, "patches/series");
    QuiltTransformation transform =
        new QuiltTransformation(
            Optional.of(seriesFile),
            ImmutableList.of(patchFile),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "",
            Location.BUILTIN,
            "patches",
            /* stripHunkHeaders= */ false);

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> transform.transform(TransformWorks.of(checkoutDir, "testmsg", console)));

    assertThat(e).hasMessageThat().contains("Patch file does not apply.");
  }

  @Test
  public void parseSkylarkTest() throws Exception {
    Files.write(checkoutDir.resolve("file1.txt"), "line1\nfoo\nline3".getBytes(UTF_8));
    Files.write(checkoutDir.resolve("file2.txt"), "bar\n".getBytes(UTF_8));
    skylark.addConfigFile("patches/diff.patch", patchFile.readContent());
    skylark.addConfigFile("patches/series", seriesFile.readContent());
    QuiltTransformation transformation =
        skylark.eval(
            "r",
            """
            r = patch.quilt_apply(
              series = 'patches/series',
            )
            """);

    transformation.transform(TransformWorks.of(checkoutDir, "testmsg", console));

    assertThatPath(checkoutDir)
        .containsFile("file1.txt", "line1\nbar\nline3")
        .containsFile("file2.txt", "new bar\n")
        .containsFile("patches/diff.patch", OLDDIFF)
        .containsFile("patches/series", SERIES)
        .containsNoMoreFiles();
  }

  @Test
  public void parseSkylarkWithRootRelativeSeriesTest() throws Exception {
    Files.write(checkoutDir.resolve("file1.txt"), "line1\nfoo\nline3".getBytes(UTF_8));
    Files.write(checkoutDir.resolve("file2.txt"), "bar\n".getBytes(UTF_8));
    skylark.addConfigFile("other/patches/diff.patch", patchFile.readContent());
    skylark.addConfigFile("other/patches/series", seriesFile.readContent());
    QuiltTransformation transformation =
        skylark.evalWithConfigFilePath(
            "r",
            """
            r = patch.quilt_apply(
              series = '//other/patches/series',
            )
            """,
            "sub/dir/copy.bara.sky");

    transformation.transform(TransformWorks.of(checkoutDir, "testmsg", console));

    assertThatPath(checkoutDir)
        .containsFile("file1.txt", "line1\nbar\nline3")
        .containsFile("file2.txt", "new bar\n")
        .containsFile("patches/diff.patch", OLDDIFF)
        .containsFile("patches/series", SERIES)
        .containsNoMoreFiles();
  }

  @Test
  public void parseSkylarkTestNotFoundRelaxedCheck() throws Exception {
    patchingOptions.validateOnLoad = false;
    Files.write(checkoutDir.resolve("file1.txt"), "line1\nfoo\nline3".getBytes(UTF_8));
    Files.write(checkoutDir.resolve("file2.txt"), "bar\n".getBytes(UTF_8));
    skylark.addConfigFile("patches/series", seriesFile.readContent());

    QuiltTransformation transformation =
        skylark.eval(
            "r",
            """
            r = patch.quilt_apply(
              series = 'patches/series',
            )
            """);

    assertThat(transformation).isNotNull();
  }

  @Test
  public void parseSkylarkTestNotFoundStrictCheck() throws Exception {
    Files.write(checkoutDir.resolve("file1.txt"), "line1\nfoo\nline3".getBytes(UTF_8));
    Files.write(checkoutDir.resolve("file2.txt"), "bar\n".getBytes(UTF_8));
    skylark.addConfigFile("patches/series", seriesFile.readContent());

    skylark.evalFails(
        """
        patch.quilt_apply(
          series = 'patches/series',
        )
        """,
        "Cannot resolve 'patches");
  }

  @Test
  public void parseSkylarkTest_emptySeries() throws Exception {
    Files.write(checkoutDir.resolve("file1.txt"), "line1\nfoo\nline3".getBytes(UTF_8));
    Files.write(checkoutDir.resolve("file2.txt"), "bar\n".getBytes(UTF_8));
    skylark.addConfigFile("patches/series", "");
    assertThrows(
        ValidationException.class,
        () -> {
          QuiltTransformation unused =
              skylark.eval(
                  "r",
                  """
                  r = patch.quilt_apply(
                    series = 'patches/series',
                  )
                  """);
        });
  }

  @Test
  public void quiltApplyAbsoluteSeriesPathFails() throws Exception {
    skylark.evalFails(
        """
        patch.quilt_apply(
          series = '/tmp/series',
        )
        """,
        "path must be relative");
  }

  @Test
  public void quiltApplyNonNormalizedSeriesPathFails() throws Exception {
    skylark.evalFails(
        """
        patch.quilt_apply(
          series = 'patches/../series',
        )
        """,
        "unexpected . or .. components");
  }

  @Test
  public void quiltApplyWrongSeriesFileNameFails() throws Exception {
    skylark.evalFails(
        """
        patch.quilt_apply(
          series = 'patches/wrong_series_name',
        )
        """,
        "Custom patch series file names besides `series` are not supported.*");
  }

  @Test
  public void quiltApplyIgnoresUserQuiltConfigurationViaEnvironmentVariableTest() throws Exception {
    Files.write(checkoutDir.resolve("file1.txt"), "line1\nfoo\nline3".getBytes(UTF_8));
    Files.write(checkoutDir.resolve("file2.txt"), "bar\n".getBytes(UTF_8));
    skylark.addConfigFile("patches/diff.patch", patchFile.readContent());
    skylark.addConfigFile("patches/series", seriesFile.readContent());
    QuiltTransformation transformation =
        skylark.eval(
            "r",
            """
            r = patch.quilt_apply(
              series = 'patches/series',
            )
            """);

    // Add some configuration to the environment that will cause quilt to fail. Copybara needs to
    // strip that configuration from the environment before it invokes quilt.
    HashMap<String, String> environment = new HashMap<>(options.general.getEnvironment());
    environment.put("QUILT_PC", "/dev/null");
    environment.put("QUILTRC", "/dev/null");
    options.setEnvironment(environment);

    transformation.transform(TransformWorks.of(checkoutDir, "testmsg", console));
  }

  @Test
  public void quiltApplyWithDirectoryTest() throws Exception {
    Path subdir = Files.createDirectories(checkoutDir.resolve("sub/dir"));
    Files.write(subdir.resolve("file1.txt"), "line1\nfoo\nline3".getBytes(UTF_8));
    Files.write(subdir.resolve("file2.txt"), "bar\n".getBytes(UTF_8));

    // Patch for file in subdirectory
    String subDiff =
        """
        --- a/file1.txt
        +++ b/file1.txt
        @@ -1,3 +1,3 @@
         line1
        -foo
        +bar
         line3
        \\ No newline at end of file
        --- a/file2.txt
        +++ b/file2.txt
        @@ -1 +1 @@
        -bar
        +new bar
        """;

    ImmutableMap<String, byte[]> configFiles =
        ImmutableMap.of(
            "patches/diff.patch", subDiff.getBytes(UTF_8),
            "patches/series", SERIES.getBytes(UTF_8));
    ConfigFile subPatchFile = new MapConfigFile(configFiles, "patches/diff.patch");
    ConfigFile subSeriesFile = new MapConfigFile(configFiles, "patches/series");

    QuiltTransformation transform =
        new QuiltTransformation(
            Optional.of(subSeriesFile),
            ImmutableList.of(subPatchFile),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "sub/dir",
            Location.BUILTIN,
            "patches",
            /* stripHunkHeaders= */ false);

    transform.transform(TransformWorks.of(checkoutDir, "testmsg", console));

    assertThatPath(checkoutDir)
        .containsFile("sub/dir/file1.txt", "line1\nbar\nline3")
        .containsFile("sub/dir/file2.txt", "new bar\n")
        .containsFile("sub/dir/patches/diff.patch", subDiff)
        .containsFile("sub/dir/patches/series", SERIES)
        .containsNoMoreFiles();
  }

  @Test
  public void testValidationLevelDefaultIsFull_missingSeriesThrows() throws Exception {
    skylark.evalFails(
        """
        patch.quilt_apply(
          series = 'patches/missing/series',
        )
        """,
        "Cannot resolve 'patches/missing/series'");
  }

  @Test
  public void testValidationLevelOptionalSeries_missingSeriesNoop() throws Exception {
    QuiltTransformation transformation =
        skylark.eval(
            "r",
            """
            r = patch.quilt_apply(
              series = 'patches/missing/series',
              validation_level = 'OPTIONAL_SERIES',
            )
            """);

    console.assertThat().timesInLog(0, MessageType.INFO, "Cannot load.*");
    console.assertThat().onceInLog(MessageType.VERBOSE, "Cannot load patches/missing/series.*");
    assertThat(transformation.describe())
        .isEqualTo("Patch.quilt_apply: using quilt to apply and update patches: ");
  }

  @Test
  public void testValidationLevelOptionalSeries_missingPatchThrows() throws Exception {
    skylark.addConfigFile("patches/series", "missing.patch\n");

    skylark.evalFails(
        """
        patch.quilt_apply(
          series = 'patches/series',
          validation_level = 'OPTIONAL_SERIES',
        )
        """,
        "Cannot resolve 'patches/missing.patch'");
  }

  @Test
  public void quiltApplyWithDirectoryAndUpdatedPatchTest() throws Exception {
    Path subdir = Files.createDirectories(checkoutDir.resolve("sub/dir"));
    Files.write(subdir.resolve("file1.txt"), "new line\n\nline1\nfoo\nline3".getBytes(UTF_8));
    Files.write(subdir.resolve("file2.txt"), "bar\n".getBytes(UTF_8));

    String expectedNewDiff =
        """
        --- a/file1.txt
        +++ b/file1.txt
        @@ -1,5 +1,5 @@
         new line
        \s
         line1
        -foo
        +bar
         line3
        \\ No newline at end of file
        --- a/file2.txt
        +++ b/file2.txt
        @@ -1 +1 @@
        -bar
        +new bar
        """;

    ImmutableMap<String, byte[]> configFiles =
        ImmutableMap.of(
            "patches/diff.patch", OLDDIFF.getBytes(UTF_8),
            "patches/series", SERIES.getBytes(UTF_8));
    ConfigFile subPatchFile = new MapConfigFile(configFiles, "patches/diff.patch");
    ConfigFile subSeriesFile = new MapConfigFile(configFiles, "patches/series");

    QuiltTransformation transform =
        new QuiltTransformation(
            Optional.of(subSeriesFile),
            ImmutableList.of(subPatchFile),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "sub/dir",
            Location.BUILTIN,
            "patches",
            /* stripHunkHeaders= */ false);

    transform.transform(TransformWorks.of(checkoutDir, "testmsg", console));

    assertThatPath(checkoutDir)
        .containsFile("sub/dir/file1.txt", "new line\n\nline1\nbar\nline3")
        .containsFile("sub/dir/file2.txt", "new bar\n")
        .containsFile("sub/dir/patches/diff.patch", expectedNewDiff)
        .containsFile("sub/dir/patches/series", SERIES)
        .containsNoMoreFiles();
  }

  @Test
  public void transformationCustomPatchesDirTest() throws Exception {
    String expectedNewDiff =
        """
        --- a/file1.txt
        +++ b/file1.txt
        @@ -1,5 +1,5 @@
         new line
        \s
         line1
        -foo
        +bar
         line3
        \\ No newline at end of file
        --- a/file2.txt
        +++ b/file2.txt
        @@ -1 +1 @@
        -bar
        +new bar
        """;
    Files.write(checkoutDir.resolve("file1.txt"), "new line\n\nline1\nfoo\nline3".getBytes(UTF_8));
    Files.write(checkoutDir.resolve("file2.txt"), "bar\n".getBytes(UTF_8));

    ImmutableMap<String, byte[]> configFiles =
        ImmutableMap.of(
            "_GOOGLE_PATCHES/diff.patch", OLDDIFF.getBytes(UTF_8),
            "_GOOGLE_PATCHES/series", "diff.patch\n".getBytes(UTF_8));
    ConfigFile customPatchFile = new MapConfigFile(configFiles, "_GOOGLE_PATCHES/diff.patch");
    ConfigFile customSeriesFile = new MapConfigFile(configFiles, "_GOOGLE_PATCHES/series");

    QuiltTransformation transform =
        new QuiltTransformation(
            Optional.of(customSeriesFile),
            ImmutableList.of(customPatchFile),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "",
            Location.BUILTIN,
            "_GOOGLE_PATCHES",
            /* stripHunkHeaders= */ false);

    transform.transform(TransformWorks.of(checkoutDir, "testmsg", console));

    assertThatPath(checkoutDir)
        .containsFile("file1.txt", "new line\n\nline1\nbar\nline3")
        .containsFile("file2.txt", "new bar\n")
        .containsFile("_GOOGLE_PATCHES/diff.patch", expectedNewDiff)
        .containsFile("_GOOGLE_PATCHES/series", "diff.patch\n")
        .containsNoMoreFiles();
  }

  @Test
  public void quiltApplyWithDirectoryExistingPatchesDirThrowsValidationException()
      throws Exception {
    Path subdir = Files.createDirectories(checkoutDir.resolve("sub/dir"));
    Files.write(subdir.resolve("file1.txt"), "new line\n\nline1\nfoo\nline3".getBytes(UTF_8));
    Files.write(subdir.resolve("file2.txt"), "bar\n".getBytes(UTF_8));

    Path patchesDir = subdir.resolve("patches");
    Files.createDirectories(patchesDir);
    Files.write(patchesDir.resolve("series"), "stale_series".getBytes(UTF_8));

    ImmutableMap<String, byte[]> configFiles =
        ImmutableMap.of(
            "patches/diff.patch", OLDDIFF.getBytes(UTF_8),
            "patches/series", SERIES.getBytes(UTF_8));
    ConfigFile subPatchFile = new MapConfigFile(configFiles, "patches/diff.patch");
    ConfigFile subSeriesFile = new MapConfigFile(configFiles, "patches/series");

    QuiltTransformation transform =
        new QuiltTransformation(
            Optional.of(subSeriesFile),
            ImmutableList.of(subPatchFile),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "sub/dir",
            Location.BUILTIN,
            "patches",
            /* stripHunkHeaders= */ false);

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> transform.transform(TransformWorks.of(checkoutDir, "testmsg", console)));
    assertThat(e).hasMessageThat().contains("Destination already has a 'patches' directory");
  }

  @Test
  public void transformationCustomPatchesDirExistingDirThrowsValidationException()
      throws Exception {
    Files.write(checkoutDir.resolve("file1.txt"), "new line\n\nline1\nfoo\nline3".getBytes(UTF_8));
    Files.write(checkoutDir.resolve("file2.txt"), "bar\n".getBytes(UTF_8));

    Path patchesDir = checkoutDir.resolve("_GOOGLE_PATCHES");
    Files.createDirectories(patchesDir);
    Files.write(patchesDir.resolve("series"), "stale_series".getBytes(UTF_8));

    ImmutableMap<String, byte[]> configFiles =
        ImmutableMap.of(
            "_GOOGLE_PATCHES/diff.patch", OLDDIFF.getBytes(UTF_8),
            "_GOOGLE_PATCHES/series", SERIES.getBytes(UTF_8));
    ConfigFile customPatchFile = new MapConfigFile(configFiles, "_GOOGLE_PATCHES/diff.patch");
    ConfigFile customSeriesFile = new MapConfigFile(configFiles, "_GOOGLE_PATCHES/series");

    QuiltTransformation transform =
        new QuiltTransformation(
            Optional.of(customSeriesFile),
            ImmutableList.of(customPatchFile),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "",
            Location.BUILTIN,
            "_GOOGLE_PATCHES",
            /* stripHunkHeaders= */ false);

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> transform.transform(TransformWorks.of(checkoutDir, "testmsg", console)));
    assertThat(e)
        .hasMessageThat()
        .contains("Destination already has a '_GOOGLE_PATCHES' directory");
  }

  @Test
  public void describeTest() {
    QuiltTransformation transform =
        new QuiltTransformation(
            Optional.of(seriesFile),
            ImmutableList.of(patchFile),
            patchingOptions,
            /* reverse= */ false,
            "",
            Location.BUILTIN,
            "patches",
            /* stripHunkHeaders= */ false);
    assertThat(transform.describe())
        .isEqualTo(
            "Patch.quilt_apply: using quilt to apply and update patches: patches/diff.patch");
  }

  @Test
  public void transformationEmptySeriesNoopTest() throws Exception {
    Files.write(checkoutDir.resolve("file1.txt"), "line1\n".getBytes(UTF_8));
    QuiltTransformation transform =
        new QuiltTransformation(
            Optional.empty(),
            ImmutableList.of(),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "",
            Location.BUILTIN,
            "patches",
            /* stripHunkHeaders= */ false);

    transform.transform(TransformWorks.of(checkoutDir, "testmsg", console));

    assertThatPath(checkoutDir).containsFile("file1.txt", "line1\n").containsNoMoreFiles();
    console
        .assertThat()
        .timesInLog(
            0,
            com.google.copybara.util.console.Message.MessageType.INFO,
            ".*Applying and updating patches with quilt.*");
  }

  @Test
  public void transformationEmptyPatchesCopiesSeriesTest() throws Exception {
    Files.write(checkoutDir.resolve("file1.txt"), "line1\n".getBytes(UTF_8));
    QuiltTransformation transform =
        new QuiltTransformation(
            Optional.of(seriesFile),
            ImmutableList.of(),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "",
            Location.BUILTIN,
            "patches",
            /* stripHunkHeaders= */ false);

    transform.transform(TransformWorks.of(checkoutDir, "testmsg", console));

    assertThatPath(checkoutDir)
        .containsFile("file1.txt", "line1\n")
        .containsFile("patches/series", SERIES)
        .containsNoMoreFiles();
    console
        .assertThat()
        .timesInLog(
            0,
            com.google.copybara.util.console.Message.MessageType.INFO,
            ".*Applying and updating patches with quilt.*");
  }

  @Test
  public void parseSkylarkTest_validateOnLoadOverridesValidationLevelNone() throws Exception {
    patchingOptions.validateOnLoad = true;
    skylark.evalFails(
        """
        patch.quilt_apply(
          series = 'patches/missing/series',
          validation_level = 'NONE',
        )
        """,
        "Cannot resolve 'patches/missing/series'");
  }

  @Test
  public void testQuiltApply_validSeries() throws Exception {
    QuiltTransformation r1 =
        skylark.eval(
            "r", "r = patch.quilt_apply(series = 'foo/series', validation_level = 'NONE')");
    assertThat(r1.getPatchesDirName()).isEqualTo("foo");

    QuiltTransformation r2 =
        skylark.eval(
            "r", "r = patch.quilt_apply(series = 'foo/bar/series', validation_level = 'NONE')");
    assertThat(r2.getPatchesDirName()).isEqualTo("bar");

    QuiltTransformation r3 =
        skylark.eval(
            "r", "r = patch.quilt_apply(series = 'foo/foo/bar/series', validation_level = 'NONE')");
    assertThat(r3.getPatchesDirName()).isEqualTo("bar");

    QuiltTransformation r4 =
        skylark.eval(
            "r", "r = patch.quilt_apply(series = '//foo/bar/series', validation_level = 'NONE')");
    assertThat(r4.getPatchesDirName()).isEqualTo("bar");
  }

  @Test
  public void testQuiltApply_seriesWithoutParentDirThrows() throws Exception {
    skylark.evalFails(
        "patch.quilt_apply(series = 'series', validation_level = 'NONE')",
        "must be inside a subdirectory");
  }

  @Test
  public void testQuiltApply_rootRelativeSeriesWithoutParentDirThrows() throws Exception {
    skylark.evalFails(
        "patch.quilt_apply(series = '//series', validation_level = 'NONE')",
        "must be inside a subdirectory");
  }

  @Test
  public void testQuiltApply_emptySeriesArgThrows() throws Exception {
    skylark.evalFails(
        "patch.quilt_apply(series = '', validation_level = 'NONE')",
        "Series parameter is required and cannot be empty\\.");
  }

  @Test
  public void testQuiltApply_absolutePathThrows() throws Exception {
    skylark.evalFails(
        "patch.quilt_apply(series = '/foo/series', validation_level = 'NONE')",
        "path must be relative");
  }

  @Test
  public void testQuiltApply_dotComponentThrows() throws Exception {
    skylark.evalFails(
        "patch.quilt_apply(series = './foo', validation_level = 'NONE')",
        "path has unexpected \\. or \\.\\. components");
  }

  @Test
  public void testQuiltApply_dotInMiddleThrows() throws Exception {
    skylark.evalFails(
        "patch.quilt_apply(series = 'foo/./bar', validation_level = 'NONE')",
        "path has unexpected \\. or \\.\\. components");
  }

  @Test
  public void testQuiltApply_dotDotComponentThrows() throws Exception {
    skylark.evalFails(
        "patch.quilt_apply(series = '../foo', validation_level = 'NONE')",
        "path has unexpected \\. or \\.\\. components");
  }

  @Test
  public void testQuiltApply_dotDotInMiddleThrows() throws Exception {
    skylark.evalFails(
        "patch.quilt_apply(series = 'foo/../bar', validation_level = 'NONE')",
        "path has unexpected \\. or \\.\\. components");
  }

  @Test
  public void testQuiltRefresh_stripsHunkSectionHeaders() throws Exception {
    String javaClassCode =
        """
        public class MyClass {
          public void myMethod() {
            // context line
            int a = 1;
            int b = 2;
            // modify this line
          }
        }
        """;
    Files.write(checkoutDir.resolve("file1.txt"), javaClassCode.getBytes(UTF_8));
    String initialDiff =
        """
        --- a/file1.txt
        +++ b/file1.txt
        @@ -3,6 +3,6 @@ public class MyClass
             // context line
             int a = 1;
             int b = 2;
        -    // modify this line
        +    // modified line
           }
         }
        """;
    String expectedDiff =
        """
        --- a/file1.txt
        +++ b/file1.txt
        @@ -3,6 +3,6 @@
             // context line
             int a = 1;
             int b = 2;
        -    // modify this line
        +    // modified line
           }
         }
        """;
    ImmutableMap<String, byte[]> configFiles =
        ImmutableMap.of(
            "patches/diff.patch", initialDiff.getBytes(UTF_8),
            "patches/series", SERIES.getBytes(UTF_8));
    ConfigFile customPatchFile = new MapConfigFile(configFiles, "patches/diff.patch");
    ConfigFile customSeriesFile = new MapConfigFile(configFiles, "patches/series");
    QuiltTransformation transform =
        new QuiltTransformation(
            Optional.of(customSeriesFile),
            ImmutableList.of(customPatchFile),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "",
            Location.BUILTIN,
            "patches",
            /* stripHunkHeaders= */ true);

    transform.transform(TransformWorks.of(checkoutDir, "testmsg", console));

    Path refreshedPatch = checkoutDir.resolve("patches/diff.patch");
    String content = Files.readString(refreshedPatch, UTF_8);
    assertThat(content).isEqualTo(expectedDiff);
  }

  @Test
  public void missingQuiltBinaryThrowsValidationExceptionTest() throws Exception {
    Files.write(checkoutDir.resolve("file1.txt"), "line1\nfoo\nline3".getBytes(UTF_8));
    patchingOptions.quiltBin = "nonexistent_quilt_binary";
    QuiltTransformation transform =
        new QuiltTransformation(
            Optional.of(seriesFile),
            ImmutableList.of(patchFile),
            patchingOptions,
            /* reverse= */ false,
            /* directory= */ "",
            Location.BUILTIN,
            "patches",
            /* stripHunkHeaders= */ false);

    ValidationException thrown =
        assertThrows(
            ValidationException.class,
            () -> transform.transform(TransformWorks.of(checkoutDir, "testmsg", console)));
    assertThat(thrown).hasMessageThat().startsWith("Cannot find the `quilt` binary.");
  }
}
