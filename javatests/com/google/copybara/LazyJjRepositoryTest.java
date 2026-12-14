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

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.copybara.jj.JjRepository;
import com.google.copybara.testing.CountingJjOptions;
import com.google.copybara.testing.OptionsBuilder;
import com.google.copybara.util.Glob;
import com.google.copybara.util.console.testing.TestingConsole;
import java.nio.file.Path;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class LazyJjRepositoryTest {

  @Rule public final TemporaryFolder tempFolder = new TemporaryFolder();

  private CountingJjOptions jjOptions;
  private Path workdir;
  private TestingConsole console;

  @Before
  public void setUp() throws Exception {
    jjOptions = new CountingJjOptions(new OptionsBuilder().general);
    workdir = tempFolder.newFolder("workdir").toPath();
    console = new TestingConsole();
  }

  @Test
  public void load_createsOnceAndCloseClosesOnce() throws Exception {
    Glob destinationFiles = Glob.createGlob(ImmutableList.of("foo/**"));
    try (LazyJjRepository lazyRepo =
        new LazyJjRepository(jjOptions, workdir, destinationFiles, "testing.destination")) {
      JjRepository repo = lazyRepo.load(console);
      assertThat(lazyRepo.load(console)).isSameInstanceAs(repo);
      lazyRepo.close();
    }

    assertThat(jjOptions.opens.get()).isEqualTo(1);
    assertThat(jjOptions.closes.get()).isEqualTo(1);
    assertThat(jjOptions.lastDestinationFiles).isEqualTo(destinationFiles);
    assertThat(jjOptions.lastDestinationType).isEqualTo("testing.destination");
  }

  @Test
  public void close_withoutLoad_createsNothingAndBlocksLaterLoads() throws Exception {
    LazyJjRepository lazyRepo =
        new LazyJjRepository(jjOptions, workdir, Glob.ALL_FILES, "testing.destination");

    lazyRepo.close();

    assertThrows(IllegalStateException.class, () -> lazyRepo.load(console));
    assertThat(jjOptions.opens.get()).isEqualTo(0);
    assertThat(jjOptions.closes.get()).isEqualTo(0);
  }
}
