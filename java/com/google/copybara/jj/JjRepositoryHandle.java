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

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.copybara.exception.RepoException;

/**
 * Owns the lifecycle of a {@link JjRepository} and any backend resources associated with it.
 *
 * <p>{@link JjRepository} itself is not {@link AutoCloseable} so transformations using it cannot
 * close the repository mid-run. Workflow runners hold the handle and close it when the migration
 * step finishes.
 */
public interface JjRepositoryHandle extends AutoCloseable {

  /** Returns the underlying {@link JjRepository}. */
  JjRepository repo();

  /** Closes any backend resources owned by this handle. */
  @Override
  void close() throws RepoException;

  /** Returns a handle for {@code repo} whose {@link #close()} does nothing. */
  static JjRepositoryHandle unowned(JjRepository repo) {
    checkNotNull(repo);
    return new JjRepositoryHandle() {
      @Override
      public JjRepository repo() {
        return repo;
      }

      @Override
      public void close() {}
    };
  }
}
