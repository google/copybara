/*
 * Copyright (C) 2019 Google Inc.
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

package com.google.copybara.git.github.api;

import com.google.api.client.util.Data;
import com.google.api.client.util.Key;
import com.google.common.base.MoreObjects;
import java.util.Objects;
import javax.annotation.Nullable;
import net.starlark.java.annot.StarlarkBuiltin;
import net.starlark.java.annot.StarlarkMethod;
import net.starlark.java.eval.StarlarkValue;

/** Descriptive details about the run. https://developer.github.com/v3/checks/runs/#output-object */
@StarlarkBuiltin(
    name = "output_obj",
    doc = "Descriptive details about the run.")
public class Output implements StarlarkValue {

  @Key
  @Nullable
  private String title;

  @Key
  @Nullable
  private String summary;

  @Key
  @Nullable
  private String text;

  @StarlarkMethod(
      name = "title",
      doc = "The title of the check run, or None if not set.",
      structField = true,
      allowReturnNones = true)
  @Nullable
  public String getTitle() {
    return normalizeJsonNull(title);
  }

  @StarlarkMethod(
      name = "summary",
      doc = "The summary of the check run, or None if not set.",
      structField = true,
      allowReturnNones = true)
  @Nullable
  public String getSummary() {
    return normalizeJsonNull(summary);
  }

  @StarlarkMethod(
      name = "text",
      doc = "The details of the check run, or None if not set.",
      structField = true,
      allowReturnNones = true)
  @Nullable
  public String getText() {
    return normalizeJsonNull(text);
  }

  @Override
  public String toString() {
    return MoreObjects.toStringHelper(this)
        .add("title", getTitle())
        .add("summary", getSummary())
        .add("text", getText())
        .toString();
  }

  @Override
  public boolean equals(@Nullable Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof Output other)) {
      return false;
    }
    return Objects.equals(getTitle(), other.getTitle())
        && Objects.equals(getSummary(), other.getSummary())
        && Objects.equals(getText(), other.getText());
  }

  @Override
  public int hashCode() {
    return Objects.hash(getTitle(), getSummary(), getText());
  }

  @Nullable
  private static String normalizeJsonNull(@Nullable String value) {
    // Explicit null values in JSON data are not automatically converted to Java null; see
    // https://googleapis.github.io/google-http-java-client/json.html#json-null
    return Data.isNull(value) ? null : value;
  }
}
