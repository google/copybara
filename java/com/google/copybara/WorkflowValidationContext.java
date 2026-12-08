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

package com.google.copybara;

import com.google.auto.value.AutoValue;

/** Workflow configuration settings passed to {@link Transformation#validate} at config load. */
@AutoValue
public abstract class WorkflowValidationContext {

  /** Whether the workflow enables {@code smart_prune}. */
  public abstract boolean smartPrune();

  /** Whether the workflow enables {@code merge_import}. */
  public abstract boolean mergeImport();

  public static Builder builder() {
    return new AutoValue_WorkflowValidationContext.Builder()
        .setSmartPrune(false)
        .setMergeImport(false);
  }

  /** Builder for {@link WorkflowValidationContext}. */
  @AutoValue.Builder
  public abstract static class Builder {

    public abstract Builder setSmartPrune(boolean smartPrune);

    public abstract Builder setMergeImport(boolean mergeImport);

    public abstract WorkflowValidationContext build();
  }
}
