/*
 * Copyright (C) 2019 Google LLC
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
import com.google.api.client.util.NullValue;
import com.google.api.client.util.Value;
import com.google.common.base.MoreObjects;
import com.google.common.collect.ImmutableList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.annotation.Nullable;
import net.starlark.java.annot.StarlarkBuiltin;
import net.starlark.java.annot.StarlarkMethod;
import net.starlark.java.eval.StarlarkValue;

/**
 * Represents a GitHub App's checkRun detail.
 * https://developer.github.com/v3/checks/runs/#create-a-check-run
 * https://developer.github.com/v3/checks/runs/#response
 */
@StarlarkBuiltin(
    name = "github_check_run_obj",
    doc =
        "Detail about a check run as defined in "
            + "https://developer.github.com/v3/checks/runs/#create-a-check-run")
public class CheckRun implements StarlarkValue {

  @Key("details_url")
  @Nullable
  private String detailUrl;

  @Key("status")
  private Status status;

  @Key
  @Nullable
  private Conclusion conclusion;

  @Key("head_sha")
  private String sha;

  @Key("name")
  private String name;

  @Key private GitHubApp app;

  @Key @Nullable private Output output;

  @Key("pull_requests") private List<PullRequest> pullRequests;

  public CheckRun() {}

  public CheckRun(
      @Nullable String detailUrl,
      Status status,
      @Nullable Conclusion conclusion,
      String sha,
      String name,
      @Nullable GitHubApp app,
      @Nullable Output output,
      @Nullable List<PullRequest> pullRequests) {
    this.detailUrl = detailUrl;
    this.status = status;
    this.conclusion = conclusion;
    this.sha = sha;
    this.name = name;
    this.app = app;
    this.output = output;
    this.pullRequests = pullRequests;
  }

  @StarlarkMethod(
      name = "detail_url",
      doc = "The URL of the integrator's site that has the full details of the check.",
      structField = true,
      allowReturnNones = true
  )
  @Nullable
  public String getDetailUrl() {
    return detailUrl;
  }

  @StarlarkMethod(
      name = "status",
      doc = "The current status of the check run. Can be one of queued, in_progress, or completed.",
      structField = true
  )
  public String getStatus() {
    return status.toString().toLowerCase();
  }

  @StarlarkMethod(
      name = "conclusion",
      doc = "The final conclusion of the check. Can be one of success, failure, neutral, "
          + "cancelled, timed_out, or action_required.",
      structField = true,
      allowReturnNones = true
  )
  @Nullable
  public String getConclusion() {
    return conclusion == null ? null : conclusion.getApiVal();
  }

  @StarlarkMethod(name = "sha", doc = "The SHA the check run is based on", structField = true)
  public String getSha() {
    return sha;
  }

  @StarlarkMethod(
      name = "name",
      doc = "The name of the check",
      structField = true
  )
  public String getName() {
    return name;
  }

  @StarlarkMethod(
      name = "app",
      doc = "The detail of a GitHub App, such as id, slug, and name",
      structField = true
  )
  public GitHubApp getApp() {
    return app;
  }

  @StarlarkMethod(
      name = "output",
      doc = "The description of a GitHub App's run, including title, summary, text.",
      structField = true,
      allowReturnNones = true
  )
  @Nullable
  public Output getOutput() {
    // Explicit null values in JSON data are not automatically converted to Java null; see
    // https://googleapis.github.io/google-http-java-client/json.html#json-null
    return Data.isNull(output) ? null : output;
  }


  @StarlarkMethod(
      name = "pulls",
      doc = "Pull requests associated with this check_run ('number' only)",
      structField = true
  )
  public ImmutableList<PullRequest> getPullRequests() {
    if (pullRequests == null) {
      return ImmutableList.of();
    }
    return ImmutableList.copyOf(pullRequests);
  }

  /**
   * Status of a check run
   */
  public enum Status {
    @Value("queued") QUEUED,
    @Value("in_progress") IN_PROGRESS,
    @Value("completed") COMPLETED,
    @Value("pending") PENDING;
  }

  /**
   * Conclusion of a check run status
   */
  public enum Conclusion {
    @NullValue NONE("none"),
    @Value("success") SUCCESS("success"),
    @Value("failure") FAILURE("failure"),
    @Value("neutral") NEUTRAL("neutral"),
    @Value("timed_out") TIMEDOUT("timed_out"),
    @Value("cancelled") CANCELLED("cancelled"),
    @Value("action_required") ACTIONREQUIRED("action_required"),
    @Value("skipped") SKIPPED("skipped"),
    @Value("stale") STALE("stale"),
    @Value("startup_failure") STARTUPFAILURE("startup_failure");

    private final String apiVal;

    public String getApiVal() {
      return apiVal;
    }

    Conclusion(String value) {
      this.apiVal = value;
    }

    /**
     * Given a String value of Conclusion as returned by GitHub API, it returns the equivalent
     * Enum object or none if not found.
     */
    public static Optional<Conclusion> fromValue(String val) {
      for (Conclusion value : values()) {
        if (value.apiVal.equals(val)) {
          return Optional.of(value);
        }
      }
      return Optional.empty();
    }
  }

  @Override
  public String toString() {
    return MoreObjects.toStringHelper(this)
        .add("details_url", detailUrl)
        .add("status", status)
        .add("conclusion", conclusion)
        .add("sha", sha)
        .add("name", name)
        .add("app", app)
        .add("output", output)
        .add("pulls", pullRequests)
        .toString();
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof CheckRun other)) {
      return false;
    }
    return Objects.equals(detailUrl, other.detailUrl)
        && status == other.status
        && conclusion == other.conclusion
        && Objects.equals(sha, other.sha)
        && Objects.equals(name, other.name)
        && Objects.equals(app, other.app)
        && Objects.equals(getOutput(), other.getOutput())
        && Objects.equals(pullRequests, other.pullRequests);
  }

  @Override
  public int hashCode() {
    return Objects.hash(detailUrl, status, conclusion, sha, name, app, getOutput(), pullRequests);
  }

  /** PR submessage in check_run. */
  @StarlarkBuiltin(name = "PullRequest", documented = false)
  public static class PullRequest implements StarlarkValue {
    @Key int number;

    public PullRequest() {}

    public PullRequest(int number) {
      this.number = number;
    }

    @StarlarkMethod(
        name = "number",
        doc = "Number of a PR liked to the check_run",
        structField = true)
    public int getNumber() {
      return number;
    }

    @Override
    public String toString() {
      return MoreObjects.toStringHelper(this).add("number", number).toString();
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof PullRequest other)) {
        return false;
      }
      return number == other.number;
    }

    @Override
    public int hashCode() {
      return Integer.hashCode(number);
    }
  }
}
