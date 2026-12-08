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

package com.google.copybara.jj;

import static com.google.copybara.config.SkylarkUtil.stringToEnum;

import com.google.common.collect.ImmutableList;
import com.google.copybara.Transformation;
import com.google.copybara.doc.annotations.UsesFlags;
import com.google.copybara.transform.patch.PatchTransformation;
import net.starlark.java.annot.Param;
import net.starlark.java.annot.ParamType;
import net.starlark.java.annot.StarlarkBuiltin;
import net.starlark.java.annot.StarlarkMethod;
import net.starlark.java.eval.EvalException;
import net.starlark.java.eval.Sequence;
import net.starlark.java.eval.Starlark;
import net.starlark.java.eval.StarlarkThread;
import net.starlark.java.eval.StarlarkValue;

/** Starlark module that provides jj operations. */
@StarlarkBuiltin(name = "jj", doc = "Set of functions to perform jj operations.")
@UsesFlags(JjOptions.class)
public final class JjModule implements StarlarkValue {

  /** How the unpatched baseline (V_old) is reconstructed. */
  private enum BaselineReconstructionMethod {
    /**
     * Reads the destination files and applies the reverse of each transformation, in reverse order.
     */
    REVERSE_APPLY,
  }

  @StarlarkMethod(
      name = "patch_on_baseline_and_rebase",
      doc =
          """
          Experimental. Applies `transformations` (patches) to the unpatched baseline instead of \
          the newly imported files, then rebases the result onto the newly imported files with a \
          jj 3-way merge. Requires the jj CLI (see `--jj-bin`).

          The baseline is reconstructed by reading the destination files and applying the \
          reverse of each transformation, in reverse order. Each transformation is then applied \
          to the baseline as a separate jj commit, and that stack of commits is rebased onto the \
          imported files. If the rebase is clean, the result is written to the checkout \
          directory. If it has conflicts, the migration fails and the conflicted stack is kept in \
          the jj repository so it can be resolved with `jj edit`. With the jj CLI, that \
          repository is the `jj_repo` directory in the Copybara workdir, so it is only available \
          when Copybara runs locally, and only until the next migration in the same workdir.

          The checkout directory must use the same layout as the destination (for example, use \
          this after moving files into the destination path) and this should be the last \
          transformation that modifies files. On the first migration, when there is no previous \
          migration and no destination files, the transformations are applied directly.

          Because the baseline is rebuilt from the destination, the destination must contain the \
          current output of every transformation. To add or change a transformation, move it out \
          of `transformations` for one migration and then move it back in. This transformation \
          is not reversible, so the workflow needs `reversible_check = False` in \
          `CHANGE_REQUEST` mode.

          Not supported with `merge_import` or `smart_prune`. With `merge_import`, destination \
          edits next to a patch stop the patch from reversing on the destination files. On \
          baseline passes (for example, the one `regenerate` runs), the transformations are \
          applied directly without rebasing.\
          """,
      parameters = {
        @Param(
            name = "transformations",
            named = true,
            allowedTypes = {@ParamType(type = Sequence.class, generic1 = Transformation.class)},
            doc =
                """
                The `patch.apply` transformations to apply to the baseline, in order. Each one \
                becomes one commit in the rebased stack. Other transformations are not supported; \
                run them before or after this one in the workflow.\
                """),
        @Param(
            name = "baseline_reconstruction_method",
            named = true,
            allowedTypes = {@ParamType(type = String.class)},
            doc =
                """
                How to reconstruct the baseline that `transformations` are applied to. The only \
                supported value is `'REVERSE_APPLY'`, which applies the reverse of each \
                transformation to the destination files, in reverse order.\
                """),
      },
      useStarlarkThread = true)
  public JjRebaseTransformation patchOnBaselineAndRebase(
      Sequence<?> transformations, String baselineReconstructionMethod, StarlarkThread thread)
      throws EvalException {
    ImmutableList.Builder<PatchTransformation> patches = ImmutableList.builder();
    for (Transformation transformation :
        Sequence.cast(transformations, Transformation.class, "transformations")) {
      // Only patches can be replayed as fixed diffs: a rule such as core.replace would not be
      // applied to lines that are new in the imported files.
      if (!(transformation instanceof PatchTransformation patch)) {
        throw Starlark.errorf(
            "jj.patch_on_baseline_and_rebase only supports patch.apply transformations, but got"
                + " '%s'. Run other transformations before or after it in the workflow.",
            transformation.describe());
      }
      patches.add(patch);
    }
    ImmutableList<PatchTransformation> patchList = patches.build();
    if (patchList.isEmpty()) {
      throw Starlark.errorf("'transformations' cannot be empty");
    }
    // REVERSE_APPLY is the only method, so the value is only validated for now.
    var _ =
        stringToEnum(
            "baseline_reconstruction_method",
            baselineReconstructionMethod,
            BaselineReconstructionMethod.class);
    return new JjRebaseTransformation(patchList, thread.getCallerLocation());
  }
}
