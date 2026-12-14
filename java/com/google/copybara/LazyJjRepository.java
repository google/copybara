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

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;

import com.google.copybara.exception.RepoException;
import com.google.copybara.exception.ValidationException;
import com.google.copybara.jj.JjOptions;
import com.google.copybara.jj.JjRepository;
import com.google.copybara.jj.JjRepositoryHandle;
import com.google.copybara.util.Glob;
import com.google.copybara.util.console.Console;
import java.nio.file.Path;
import javax.annotation.Nullable;

/**
 * Lazily creates a {@link JjRepository} for one migration step and releases it on {@link
 * #close()}.
 *
 * <p>Transformations only see the {@link LazyResourceLoader} side, so they can use the repository
 * but not close it. The repository is created on the first {@link #load} and closed only if it was
 * created.
 */
final class LazyJjRepository implements LazyResourceLoader<JjRepository>, AutoCloseable {

  private final JjOptions jjOptions;
  private final Path workdir;
  private final Glob destinationFiles;
  private final String destinationType;
  @Nullable private JjRepositoryHandle handle;
  private boolean closed;

  LazyJjRepository(
      JjOptions jjOptions, Path workdir, Glob destinationFiles, String destinationType) {
    this.jjOptions = checkNotNull(jjOptions);
    this.workdir = checkNotNull(workdir);
    this.destinationFiles = checkNotNull(destinationFiles);
    this.destinationType = checkNotNull(destinationType);
  }

  @Override
  public JjRepository load(@Nullable Console console) throws RepoException, ValidationException {
    checkState(!closed, "jj repository is already closed");
    if (handle == null) {
      handle =
          checkNotNull(jjOptions.createRepo(workdir, console, destinationFiles, destinationType));
    }
    return handle.repo();
  }

  /** Closes the repository if it was created. Later calls do nothing. */
  @Override
  public void close() throws RepoException {
    if (closed) {
      return;
    }
    closed = true;
    if (handle != null) {
      handle.close();
    }
  }
}
