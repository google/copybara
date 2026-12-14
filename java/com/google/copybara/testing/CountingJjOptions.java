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

package com.google.copybara.testing;

import com.google.common.collect.ImmutableMap;
import com.google.copybara.GeneralOptions;
import com.google.copybara.exception.RepoException;
import com.google.copybara.jj.CliJjRepository;
import com.google.copybara.jj.JjOptions;
import com.google.copybara.jj.JjRepository;
import com.google.copybara.jj.JjRepositoryHandle;
import com.google.copybara.util.Glob;
import com.google.copybara.util.console.Console;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;

/**
 * A {@link JjOptions} that counts how many repository handles are created and closed, without
 * running {@code jj}.
 *
 * <p>The returned repositories are never initialized on disk. Set {@link #closeException} to make
 * every {@link JjRepositoryHandle#close()} throw.
 */
public final class CountingJjOptions extends JjOptions {

  public final AtomicInteger opens = new AtomicInteger();
  public final AtomicInteger closes = new AtomicInteger();
  @Nullable public RepoException closeException;
  @Nullable public volatile Glob lastDestinationFiles;
  @Nullable public volatile String lastDestinationType;

  public CountingJjOptions(GeneralOptions generalOptions) {
    super(generalOptions);
  }

  @Override
  public JjRepositoryHandle createRepo(
      Path workdir, Console console, Glob destinationFiles, String destinationType) {
    opens.incrementAndGet();
    lastDestinationFiles = destinationFiles;
    lastDestinationType = destinationType;
    JjRepository repo =
        new CliJjRepository(
            workdir.resolve("jj_repo"),
            jjBin,
            ImmutableMap.of(),
            /* verbose= */ false,
            Duration.ofMinutes(1));
    return new JjRepositoryHandle() {
      @Override
      public JjRepository repo() {
        return repo;
      }

      @Override
      public void close() throws RepoException {
        closes.incrementAndGet();
        if (closeException != null) {
          throw closeException;
        }
      }
    };
  }
}
