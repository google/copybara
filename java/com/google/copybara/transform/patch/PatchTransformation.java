/*
 * Copyright (C) 2016 Google Inc.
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

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.copybara.GeneralOptions.OUTPUT_ROOT_FLAG;

import com.google.common.base.MoreObjects;

import com.google.common.collect.ImmutableList;
import com.google.copybara.TransformWork;
import com.google.copybara.Transformation;
import com.google.copybara.TransformationStatus;
import com.google.copybara.config.ConfigFile;
import com.google.copybara.exception.ValidationException;
import com.google.copybara.util.InsideGitDirException;
import com.google.copybara.util.console.Console;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.stream.Collectors;
import javax.annotation.Nullable;
import net.starlark.java.syntax.Location;

/**
 * Transformation for applying patch file during a workflow. Instantiated by {@link PatchModule}.
 */
public class PatchTransformation implements Transformation {

  private final ImmutableList<ConfigFile> patches;
  private final ImmutableList<String> excludedPaths;
  private final boolean reverse;
  private final PatchingOptions options;
  private final int strip;
  private final String directory;
  private final Location location;

  PatchTransformation(
      ImmutableList<ConfigFile> patches,
      ImmutableList<String> excludedPaths,
      PatchingOptions options,
      boolean reverse,
      int strip,
      String directory,
      Location location) {
    this.patches = patches;
    this.excludedPaths = excludedPaths;
    this.reverse = reverse;
    this.options = options;
    this.strip = strip;
    this.directory = directory;
    this.location = checkNotNull(location);
  }

  @Override
  public TransformationStatus transform(TransformWork work)
      throws ValidationException, IOException {
    try {
      patch(work.getConsole(), work.getCheckoutDir(), /*gitDir=*/null);
    } catch (InsideGitDirException e) {
      throw new ValidationException(
          String.format(
              "Cannot use patch.apply because Copybara temporary directory (%s) is inside a git"
                  + " directory (%s). Please remove the git repository or use %s flag.",
              e.getPath(), e.getGitDirPath(), OUTPUT_ROOT_FLAG));
    }
    return TransformationStatus.success();
  }

  /**
   * Tries to apply all patches in this transformation to {@code checkoutDir} with zero fuzz,
   * without logging to a console.
   *
   * @return the path of the first patch file that failed to apply, or empty if all patches applied
   *     cleanly.
   */
  public Optional<String> tryApplyStrictly(Path checkoutDir)
      throws IOException, ValidationException {
    Path targetDir = checkoutDir.resolve(directory);
    for (ConfigFile patch : patches) {
      if (options.isSkippedPatch(patch)) {
        continue;
      }
      byte[] diffContents;
      try {
        diffContents = patch.readContentBytes();
      } catch (IOException e) {
        throw new ValidationException(
            String.format("Error applying patch %s: %s", patch.getIdentifier(), e.getMessage()), e);
      }
      if (diffContents.length == 0) {
        continue;
      }
      if (!Files.isDirectory(targetDir)) {
        return Optional.of(patch.path());
      }
      boolean applied =
          options.tryPatchNoFuzz(targetDir, diffContents, excludedPaths, strip, reverse);
      if (!applied) {
        return Optional.of(patch.path());
      }
    }
    return Optional.empty();
  }

  public void patch(Console console, Path checkoutDir, @Nullable Path gitDir)
      throws ValidationException, InsideGitDirException {
    for (int i = 0; i < patches.size(); i++) {
      ConfigFile patch = patches.get(i);
      if (options.isSkippedPatch(patch)) {
        console.infoFmt("Skipping patch %s.", patch.path());
        continue;
      }
      try {
        console.infoFmt("Applying patch %d/%d: '%s'.", i + 1, patches.size(), patch.path());
        options.patch(
            checkoutDir.resolve(directory),
            patch.readContentBytes(),
            excludedPaths,
            strip,
            reverse,
            gitDir);
      } catch (IOException ioException) {
        String msg = String.format("Error applying patch %s: %s", patch.getIdentifier(),
            ioException.getMessage());
        console.error(msg);
        throw new ValidationException(msg, ioException);
      }
    }
  }

  @Override
  public Transformation reverse() {
    return new PatchTransformation(
        patches.reverse(), excludedPaths, options, !reverse, strip, directory, location);
  }

  @Override
  public String toString() {
    return MoreObjects.toStringHelper(this)
        .add("patches", patches.stream().map(ConfigFile::path).collect(toImmutableList()))
        .add("excludedPaths", excludedPaths)
        .add("reverse", reverse)
        .add("strip", strip)
        .add("directory", directory)
        .add("location", location)
        .toString();
  }

  @Override
  public String describe() {
    return
        "Patch.apply: " + patches.stream().map(ConfigFile::path).collect(Collectors.joining(", "));
  }

  @Override
  public Location location() {
    return location;
  }
}
