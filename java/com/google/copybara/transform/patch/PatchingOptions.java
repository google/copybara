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

package com.google.copybara.transform.patch;

import static com.google.copybara.exception.ValidationException.checkCondition;

import com.beust.jcommander.Parameter;
import com.beust.jcommander.Parameters;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import com.google.common.base.StandardSystemProperty;
import com.google.common.collect.ImmutableList;
import com.google.copybara.GeneralOptions;
import com.google.copybara.Option;
import com.google.copybara.config.ConfigFile;
import com.google.copybara.exception.ValidationException;
import com.google.copybara.git.GitEnvironment;
import com.google.copybara.util.BadExitStatusWithOutputException;
import com.google.copybara.util.CommandOutputWithStatus;
import com.google.copybara.util.CommandRunner;
import com.google.copybara.util.DiffUtil;
import com.google.copybara.util.InsideGitDirException;
import com.google.copybara.shell.Command;
import com.google.copybara.shell.CommandException;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.Nullable;

/**
 * Options related to applying patches to directories (non-git).
 */
@Parameters(separators = "=")
public class PatchingOptions implements Option {

  private static final Pattern PATCH_VERSION_FORMAT =
      Pattern.compile("[\\w ]+ (?<major>[0-9]+)\\.(?<minor>[0-9]+)(\\.[0-9]+)?.*", Pattern.DOTALL);
  public static final String SKIP_VERSION_CHECK_FLAG = "--patch-skip-version-check";
  private final GeneralOptions generalOptions;

  public PatchingOptions(GeneralOptions generalOptions) {
    this.generalOptions = Preconditions.checkNotNull(generalOptions);
  }

  @Parameter(
      names = "--patch-validate-on-load",
      arity = 1,
      description = "Override transform's validation level and force full or no validation")
  public Boolean validateOnLoad = null;

  public ImmutableList<String> skippedPatchFiles = ImmutableList.of();

  public boolean isSkippedPatch(ConfigFile patch) {
    if (skippedPatchFiles.isEmpty()) {
      return false;
    }
    // we only compare the patch file name + parent folder name to identify the patch to skip.
    // doing an exact full path resolution was deemed too complex and not worth it due to only minor
    // edge case benefits.
    // complexities include: config files (which is how patch files are given) and workspace
    // or destination aren't necessarily in the same file system or are guaranteed to share the same
    // path format / prefix.
    // ConfigFile identifier is also not stable and shouldn't be parsed, so extracting a common root
    // if it exists isn't a full solution either.
    String patchSuffix = getSignificantSuffix(patch.getIdentifier());
    for (String skipped : skippedPatchFiles) {
      if (patchSuffix.equals(getSignificantSuffix(skipped))) {
        return true;
      }
    }
    return false;
  }

  private String getSignificantSuffix(String pathStr) {
    Path path = Path.of(pathStr);
    int nameCount = path.getNameCount();
    if (nameCount <= 2) {
      return path.toString();
    }
    return path.subpath(nameCount - 2, nameCount).toString();
  }

  @Parameter(names = SKIP_VERSION_CHECK_FLAG, description =
      "Skip checking the version of patch and assume it is fine")
  public boolean skipVersionCheck = false;

  @Parameter(names = "--patch-use-git-apply", description =
      "Don't use GNU Patch and instead use 'git apply'",
      // TODO(malcon): Remove arity. This is to have the flexiblity to switch on/off internally
      // until it is well tested.
      arity = 1)
  public boolean useGitApply = true;

  @Parameter(names = "--quilt-bin", description = "Path to quilt command")
  String quiltBin = "quilt";

  /**
   * Controls whether Quilt Transformation calls `quilt refresh` to recreate fuzzily-matched
   * patches.
   */
  public boolean quiltRefreshPatches = true;

  /**
   * Applies the diff into a directory tree.
   *
   * <p>{@code diffContents} is the result of invoking {@link DiffUtil#diff}.
   */
  public void patch(Path rootDir, byte[] diffContents, ImmutableList<String> excludedPaths,
      int stripSlashes, boolean reverse, @Nullable Path gitDir)
      throws IOException, InsideGitDirException, ValidationException {
    var _ =
        applyDiff(
            rootDir,
            diffContents,
            excludedPaths,
            stripSlashes,
            reverse,
            gitDir,
            /* strict= */ false);
  }

  /**
   * Tries to apply the diff into a directory tree without fuzz.
   *
   * @return {@code true} if the diff applied cleanly (or was empty), or {@code false} if the patch
   *     tool rejected the diff with a non-zero exit status. Environment and configuration errors
   *     still throw.
   */
  public boolean tryPatchNoFuzz(
      Path rootDir,
      byte[] diffContents,
      ImmutableList<String> excludedPaths,
      int stripSlashes,
      boolean reverse)
      throws IOException, ValidationException {
    return applyDiff(
        rootDir,
        diffContents,
        excludedPaths,
        stripSlashes,
        reverse,
        /* gitDir= */ null,
        /* strict= */ true);
  }

  GeneralOptions getGeneralOptions() {
    return generalOptions;
  }

  @VisibleForTesting
  class Version {

    private final int major;
    private final int minor;

    public Version(int major, int minor) {
      this.major = major;
      this.minor = minor;
    }

    @Override
    public String toString() {
      return major + "." + minor;
    }

    /** If GNU Patch is too old for understanding renames, etc. (at least 2.7.0) */
    public boolean isTooOld() {
      return major <= 2 && (major != 2 || minor < 7);
    }
  }

  private boolean shouldUsePatch(@Nullable Path gitDir, ImmutableList<String> excludedPaths)
      throws ValidationException {
    // We are going to patch a git checkout dir. We should use git apply three way.
    if (gitDir != null) {
      return false;
    }
    if (skipVersionCheck) {
      ValidationException.checkCondition(excludedPaths.isEmpty(),
          "%s is incompatible with patch transformations that uses excluded paths: %s",
          SKIP_VERSION_CHECK_FLAG, excludedPaths);
      return true;
    }
    // GNU Patch doesn't have a way to exclude paths
    if (useGitApply || !excludedPaths.isEmpty()) {
      return false;
    }

    try {
      Version version = getPatchVersion(generalOptions.patchBin);
      if (!version.isTooOld()) {
        return true;
      }

      if (isMac()) {
        generalOptions
            .console()
            .warnFmt(
                "GNU Patch version is too old (%s) to be used by Copybara. "
                    + "Defaulting to 'git apply'. Use %s if patch is available in a different"
                    + " location",
                version, GeneralOptions.PATCH_BIN_FLAG);
        return false;
      }

      throw new ValidationException(
          String.format(
              "Too old version of GNU Patch (%s). Copybara required at least 2.7 version."
                  + " Path used: %s. Use %s to use a different path",
              version, generalOptions.patchBin, GeneralOptions.PATCH_BIN_FLAG));

    } catch (CommandException e) {
      // While this might be an environment error, normally it is attributable to the user
      // (not having patch available).
      throw new ValidationException(
          String.format(
              "Error using GNU Patch. Path used: %s. Use %s to use a different path",
              generalOptions.patchBin, GeneralOptions.PATCH_BIN_FLAG),
          e);
    }
  }

  Version getPatchVersion(String patchBin) throws CommandException, ValidationException {

    String out = new CommandRunner(new Command(new String[]{patchBin, "-v"}))
        .withVerbose(generalOptions.isVerbose())
        .execute()
        .getStdout()
        .trim();
    Matcher matcher = PATCH_VERSION_FORMAT.matcher(out);
    checkCondition(
        matcher.matches(),
        "Unknown version of GNU Patch. Path used: %s. Use %s to use a different path",
        patchBin,
        GeneralOptions.PATCH_BIN_FLAG);
    int major = Integer.parseInt(matcher.group("major"));
    int minor = Integer.parseInt(matcher.group("minor"));
    return new Version(major, minor);
  }

  private boolean isMac() {
    return "Mac OS X".equals(StandardSystemProperty.OS_NAME.value());
  }

  private boolean applyDiff(
      Path rootDir,
      byte[] diffContents,
      ImmutableList<String> excludedPaths,
      int stripSlashes,
      boolean reverse,
      @Nullable Path gitDir,
      boolean strict)
      throws IOException, ValidationException {
    if (diffContents.length == 0) {
      return true;
    }
    Preconditions.checkArgument(stripSlashes >= 0, "stripSlashes must be >= 0.");
    boolean verbose = generalOptions.isVerbose();
    Map<String, String> env = generalOptions.getEnvironment();
    if (shouldUsePatch(gitDir, excludedPaths)) {
      Preconditions.checkState(excludedPaths.isEmpty(), "Not supported by GNU Patch");
      return patchWithGnuPatch(rootDir, diffContents, stripSlashes, verbose, reverse, env, strict);
    }
    return patchWithGitApply(
        rootDir, diffContents, excludedPaths, stripSlashes, verbose, reverse, env, gitDir, strict);
  }

  private static boolean patchWithGitApply(
      Path rootDir,
      byte[] diffContents,
      ImmutableList<String> excludedPaths,
      int stripSlashes,
      boolean verbose,
      boolean reverse,
      Map<String, String> environment,
      @Nullable Path gitDir,
      boolean strict)
      throws IOException {

    GitEnvironment gitEnv = new GitEnvironment(environment);
    ImmutableList.Builder<String> params = ImmutableList.builder();

    // Show verbose output unconditionally since it is helpful for debugging issues with patches.
    params.add(gitEnv.resolveGitBinary());
    // If there is no git dir, we force it to /dev/null to make sure git
    // doesn't accidentally pick up some git repo from higher up the directory
    // tree.
    params.add("--git-dir=" + (gitDir == null ? "/dev/null" : gitDir.normalize().toAbsolutePath()));
    params.add("apply", "-v", "--stat", "--apply", "-p" + stripSlashes);
    if (gitDir != null) {
      params.add("--3way");
    }
    for (String excludedPath : excludedPaths) {
      params.add("--exclude", excludedPath);
    }
    if (reverse) {
      params.add("-R");
    }

    params.add("-");
    Command cmd =
        new Command(params.build().toArray(new String[0]), environment, rootDir.toFile());
    try {
      new CommandRunner(cmd)
          .withVerbose(verbose)
          .withInput(diffContents)
          .execute();
      return true;
    } catch (BadExitStatusWithOutputException e) {
      if (strict) {
        return false;
      }
      throw new IOException(
          String.format("Error executing 'git apply': %s. Stderr: \n%s", e.getMessage(),
              e.getOutput().getStderr()), e);
    } catch (CommandException e) {
      throw new IOException("Error executing 'git apply'", e);
    }
  }

  private boolean patchWithGnuPatch(
      Path rootDir,
      byte[] diffContents,
      int stripSlashes,
      boolean verbose,
      boolean reverse,
      Map<String, String> environment,
      boolean strict)
      throws IOException {
    ImmutableList.Builder<String> params = ImmutableList.builder();

    // Show verbose output unconditionally since it is helpful for debugging issues with patches.
    // When the patch file doesn't match the file exactly, GNU patch creates backup files, but we
    // disable creating those as they don't make sense for Copybara and otherwise they would need
    // to be excluded
    // See: http://b/112639930
    params.add(generalOptions.patchBin, "--no-backup-if-mismatch", "-t", "-p" + stripSlashes);
    if (strict) {
      params.add("-F", "0");
    }
    if (reverse) {
      params.add("-R");
    }

    // Only apply in the direction requested. Yes, -R --forward semantics is that it reverses
    // and only applies if can be applied like that (-R will try to apply reverse and forward).
    params.add("--forward");

    Command cmd =
        new Command(params.build().toArray(new String[0]), environment, rootDir.toFile());
    try {
      CommandOutputWithStatus output = generalOptions.newCommandRunner(cmd)
          .withVerbose(verbose)
          .withInput(diffContents)
          .execute();
      if (!strict) {
        System.err.println(output);
      }
      return true;
    } catch (BadExitStatusWithOutputException e) {
      if (strict) {
        return false;
      }
      throw new IOException(
          String.format("Error executing 'patch': %s. Stderr: \n%s", e.getMessage(),
              e.getOutput().getStdout()),
          e);
    } catch (CommandException e) {
      throw new IOException("Error executing 'patch'", e);
    }
  }

}
