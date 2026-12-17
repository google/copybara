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

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.copybara.jj.JjRepository.CommitId;
import com.google.copybara.jj.JjRepository.RebaseResult;
import com.google.copybara.jj.PatchConflictException.Kind;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class PatchConflictExceptionTest {

  private static final CommitId BASE = new CommitId("base0001");
  private static final CommitId PATCH_1 = new CommitId("patch001");
  private static final CommitId PATCH_2 = new CommitId("patch002");

  @Test
  public void constructor_fromRebaseResult_copiesFields() {
    RebaseResult result =
        new RebaseResult(
            /* hasConflicts= */ true,
            PATCH_2,
            BASE,
            ImmutableList.of(PATCH_1, PATCH_2),
            ImmutableList.of(PATCH_1));

    PatchConflictException e = new PatchConflictException("conflict", Kind.CONFLICT, result);

    assertThat(e.getKind()).isEqualTo(Kind.CONFLICT);
    assertThat(e.getTipCommitId()).isEqualTo(PATCH_2);
    assertThat(e.getBaseCommitId()).isEqualTo(BASE);
    assertThat(e.getRebasedCommitIds()).containsExactly(PATCH_1, PATCH_2).inOrder();
    assertThat(e.getConflictedCommitIds()).containsExactly(PATCH_1);
  }

  @Test
  public void constructor_stalePatchWithoutConflicts_succeeds() {
    PatchConflictException e =
        new PatchConflictException(
            "stale",
            Kind.STALE_PATCH,
            PATCH_2,
            BASE,
            ImmutableList.of(PATCH_1, PATCH_2),
            ImmutableList.of());

    assertThat(e.getKind()).isEqualTo(Kind.STALE_PATCH);
    assertThat(e.getConflictedCommitIds()).isEmpty();
  }

  @Test
  public void constructor_stalePatchWithConflictedCommits_throwsIllegalArgumentException() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PatchConflictException(
                "stale",
                Kind.STALE_PATCH,
                PATCH_2,
                BASE,
                ImmutableList.of(PATCH_1, PATCH_2),
                ImmutableList.of(PATCH_1)));
  }

  @Test
  public void constructor_conflictedCommitNotInRebased_throwsIllegalArgumentException() {
    CommitId unknown = new CommitId("other999");

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PatchConflictException(
                "conflict",
                Kind.CONFLICT,
                PATCH_2,
                BASE,
                ImmutableList.of(PATCH_1, PATCH_2),
                ImmutableList.of(unknown)));
  }
}
