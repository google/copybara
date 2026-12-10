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

package com.google.copybara.util;

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.copybara.util.SymlinkSafeFileVisitor.SymlinkPolicy;
import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class SymlinkSafeFileVisitorTest {

  private Path checkout;
  private Path outside;

  @Before
  public void setUp() throws IOException {
    Path temp = Files.createTempDirectory("SymlinkSafeFileVisitorTest");
    checkout = Files.createDirectory(temp.resolve("checkout"));
    outside = Files.createDirectory(temp.resolve("outside"));
    write(outside.resolve("secret.txt"));
    write(outside.resolve("dir/secret.txt"));
  }

  @Test
  public void visitsFilesInsideRoot() throws Exception {
    write(checkout.resolve("dir/file.txt"));
    RecordingVisitor visitor = new RecordingVisitor(SymlinkPolicy.PRESERVE);

    Files.walkFileTree(checkout.resolve("dir"), visitor);

    assertThat(visitor.visited).containsExactly("dir/file.txt");
  }

  @Test
  public void failsIfWalkStartsOutsideOfRootThroughSymlink() throws Exception {
    Files.createSymbolicLink(checkout.resolve("link"), outside);
    RecordingVisitor visitor = new RecordingVisitor(SymlinkPolicy.PRESERVE);

    SymlinkException e =
        assertThrows(
            SymlinkException.class,
            () -> Files.walkFileTree(checkout.resolve("link/dir"), visitor));

    assertThat(e).hasMessageThat().contains("link/dir");
    assertThat(visitor.visited).isEmpty();
  }

  @Test
  public void failsIfWalkStartsAtFileOutsideOfRootThroughSymlink() throws Exception {
    Files.createSymbolicLink(checkout.resolve("link"), outside);
    RecordingVisitor visitor = new RecordingVisitor(SymlinkPolicy.PRESERVE);

    assertThrows(
        SymlinkException.class,
        () -> Files.walkFileTree(checkout.resolve("link/secret.txt"), visitor));

    assertThat(visitor.visited).isEmpty();
  }

  @Test
  public void walkCanStartThroughSymlinkInsideOfRoot() throws Exception {
    write(checkout.resolve("real/dir/file.txt"));
    Files.createSymbolicLink(checkout.resolve("link"), checkout.resolve("real"));
    RecordingVisitor visitor = new RecordingVisitor(SymlinkPolicy.PRESERVE);

    Files.walkFileTree(checkout.resolve("link/dir"), visitor);

    assertThat(visitor.visited).containsExactly("link/dir/file.txt");
  }

  @Test
  public void walkStartingAtSymlink_visitsOnlyTheSymlink() throws Exception {
    write(checkout.resolve("dir/file.txt"));
    Files.createSymbolicLink(checkout.resolve("inside_link"), checkout.resolve("dir"));
    Files.createSymbolicLink(checkout.resolve("outside_link"), outside);
    RecordingVisitor preserve = new RecordingVisitor(SymlinkPolicy.PRESERVE);
    RecordingVisitor skip = new RecordingVisitor(SymlinkPolicy.SKIP);

    for (RecordingVisitor visitor : ImmutableList.of(preserve, skip)) {
      Files.walkFileTree(checkout.resolve("inside_link"), visitor);
      Files.walkFileTree(checkout.resolve("outside_link"), visitor);
    }

    assertThat(preserve.visited).containsExactly("inside_link", "outside_link");
    assertThat(skip.visited).isEmpty();
  }

  @Test
  public void preservePolicy_visitsSymlinksWithoutFollowingThem() throws Exception {
    createSymlinks();
    RecordingVisitor visitor = new RecordingVisitor(SymlinkPolicy.PRESERVE);

    Files.walkFileTree(checkout, visitor);

    assertThat(visitor.visited)
        .containsExactly(
            "dir/file.txt",
            "file_link",
            "dir_link",
            "absolute_link",
            "through_link",
            "chain",
            "root_link",
            "dangling",
            "dangling_absolute",
            "dangling_through_link",
            "dangling_chain",
            "outside_file_link",
            "outside_dir_link",
            "outside_relative_link",
            "outside_dangling_link");
  }

  @Test
  public void skipPolicy_skipsSymlinks() throws Exception {
    createSymlinks();
    RecordingVisitor visitor = new RecordingVisitor(SymlinkPolicy.SKIP);

    Files.walkFileTree(checkout, visitor);

    assertThat(visitor.visited).containsExactly("dir/file.txt");
  }

  @Test
  public void reusedVisitor_checksEveryWalk() throws Exception {
    write(checkout.resolve("dir/file.txt"));
    Files.createSymbolicLink(checkout.resolve("link"), outside);
    RecordingVisitor visitor = new RecordingVisitor(SymlinkPolicy.PRESERVE);

    Files.walkFileTree(checkout.resolve("dir"), visitor);

    assertThrows(
        SymlinkException.class, () -> Files.walkFileTree(checkout.resolve("link/dir"), visitor));
    assertThat(visitor.visited).containsExactly("dir/file.txt");
  }

  @Test
  public void walkWithFollowLinks_fails() throws Exception {
    write(checkout.resolve("real/file.txt"));
    Files.createSymbolicLink(checkout.resolve("link"), checkout.resolve("real"));
    RecordingVisitor visitor = new RecordingVisitor(SymlinkPolicy.PRESERVE);

    EnumSet<FileVisitOption> options = EnumSet.of(FileVisitOption.FOLLOW_LINKS);
    assertThrows(
        IllegalStateException.class,
        () -> Files.walkFileTree(checkout, options, Integer.MAX_VALUE, visitor));
  }

  @Test
  public void walkWithFollowLinks_startingAtInsideSymlink_fails() throws Exception {
    write(checkout.resolve("real/file.txt"));
    Path link = Files.createSymbolicLink(checkout.resolve("link"), checkout.resolve("real"));
    RecordingVisitor visitor = new RecordingVisitor(SymlinkPolicy.PRESERVE);

    EnumSet<FileVisitOption> options = EnumSet.of(FileVisitOption.FOLLOW_LINKS);
    assertThrows(
        IllegalStateException.class,
        () -> Files.walkFileTree(link, options, Integer.MAX_VALUE, visitor));
    assertThat(visitor.visited).isEmpty();
  }

  @Test
  public void walkWithFollowLinks_fileSymlink_fails() throws Exception {
    Files.createSymbolicLink(checkout.resolve("file_link"), outside.resolve("secret.txt"));
    RecordingVisitor visitor = new RecordingVisitor(SymlinkPolicy.SKIP);

    EnumSet<FileVisitOption> options = EnumSet.of(FileVisitOption.FOLLOW_LINKS);
    assertThrows(
        IllegalStateException.class,
        () -> Files.walkFileTree(checkout, options, Integer.MAX_VALUE, visitor));
    assertThat(visitor.visited).isEmpty();
  }

  @Test
  public void checkResolvesInsideRoot() throws Exception {
    Files.createDirectories(checkout.resolve("real"));
    Files.createSymbolicLink(checkout.resolve("inside_link"), checkout.resolve("real"));
    Files.createSymbolicLink(checkout.resolve("link"), outside);
    Files.createSymbolicLink(checkout.resolve("dangling"), checkout.resolve("missing"));
    RecordingVisitor visitor = new RecordingVisitor(SymlinkPolicy.PRESERVE);

    visitor.checkResolvesInsideRoot(checkout.resolve("new/file.txt"));
    visitor.checkResolvesInsideRoot(checkout.resolve("inside_link/new.txt"));
    Path escaped = checkout.resolve("link/new/file.txt");
    SymlinkException e =
        assertThrows(SymlinkException.class, () -> visitor.checkResolvesInsideRoot(escaped));
    assertThat(e)
        .hasMessageThat()
        .isEqualTo(
            String.format("'%s' resolves outside of '%s' through a symlink", escaped, checkout));
    Path dangling = checkout.resolve("dangling");
    Path danglingChild = checkout.resolve("dangling/new.txt");
    Path dotDot = checkout.resolve("link/../new.txt");
    assertThrows(SymlinkException.class, () -> visitor.checkResolvesInsideRoot(dangling));
    assertThrows(SymlinkException.class, () -> visitor.checkResolvesInsideRoot(danglingChild));
    assertThrows(IllegalArgumentException.class, () -> visitor.checkResolvesInsideRoot(dotDot));
  }

  @Test
  public void checkResolvesInsideRoot_symlinkLoop() throws Exception {
    Path a = checkout.resolve("a");
    Path b = checkout.resolve("b");
    Files.createSymbolicLink(a, Path.of("b"));
    Files.createSymbolicLink(b, Path.of("a"));
    RecordingVisitor visitor = new RecordingVisitor(SymlinkPolicy.PRESERVE);

    assertThrows(IOException.class, () -> visitor.checkResolvesInsideRoot(a));
  }

  @Test
  public void walkWithMaxDepthZero_checksStartPathDirectly() throws Exception {
    RecordingVisitor visitor = new RecordingVisitor(SymlinkPolicy.PRESERVE);
    EnumSet<FileVisitOption> options = EnumSet.noneOf(FileVisitOption.class);

    Files.walkFileTree(checkout, options, /* maxDepth= */ 0, visitor);
    assertThat(visitor.visited).containsExactly("");

    Path parentViaDotDot = checkout.resolve("..");
    assertThrows(
        IllegalArgumentException.class,
        () -> Files.walkFileTree(parentViaDotDot, options, /* maxDepth= */ 0, visitor));
    Path fsRoot = checkout.getRoot();
    assertThrows(
        SymlinkException.class,
        () -> Files.walkFileTree(fsRoot, options, /* maxDepth= */ 0, visitor));
    assertThat(visitor.visited).containsExactly("");
  }

  @Test
  public void visitFileFailed_checksWalkStart() throws Exception {
    Files.createSymbolicLink(checkout.resolve("link"), outside);
    RecordingVisitor visitor = new RecordingVisitor(SymlinkPolicy.PRESERVE);

    Path outsideMissing = checkout.resolve("link/missing.txt");
    assertThrows(SymlinkException.class, () -> Files.walkFileTree(outsideMissing, visitor));
    Path insideMissing = checkout.resolve("missing.txt");
    assertThrows(NoSuchFileException.class, () -> Files.walkFileTree(insideMissing, visitor));
  }

  @Test
  public void reusedVisitor_afterTerminate_checksNextWalkStart() throws Exception {
    Path dir = checkout.resolve("dir");
    Path file = dir.resolve("file.txt");
    write(file);
    List<String> visited = new ArrayList<>();
    SymlinkSafeFileVisitor visitor =
        new SymlinkSafeFileVisitor(SymlinkPolicy.PRESERVE, checkout) {
          @Override
          protected FileVisitResult visitCheckedFile(Path f, BasicFileAttributes attrs) {
            visited.add(checkout.relativize(f).toString());
            return FileVisitResult.TERMINATE;
          }
        };

    Files.walkFileTree(dir, visitor);
    assertThat(visited).containsExactly("dir/file.txt");

    // Replace dir with an escaping symlink and reuse the same visitor on a child of dir.
    Files.delete(file);
    Files.delete(dir);
    Files.createSymbolicLink(dir, outside);
    Path escapedChild = dir.resolve("secret.txt");
    assertThrows(SymlinkException.class, () -> Files.walkFileTree(escapedChild, visitor));
    assertThat(visited).containsExactly("dir/file.txt");
  }

  @Test
  public void checkSymlinksInside_symlinksInsideOfRoot() throws Exception {
    write(checkout.resolve("dir/file.txt"));
    Files.createSymbolicLink(checkout.resolve("file_link"), Path.of("dir/file.txt"));
    Files.createSymbolicLink(checkout.resolve("dir/parent_link"), Path.of(".."));

    SymlinkSafeFileVisitor.checkSymlinksInside(checkout);
  }

  @Test
  public void checkSymlinksInside_symlinksOutsideOfRootOrUnresolvable() throws Exception {
    write(checkout.resolve("dir/file.txt"));
    Files.createSymbolicLink(checkout.resolve("dir/outside_link"), outside.resolve("secret.txt"));
    Files.createSymbolicLink(checkout.resolve("relative_link"), Path.of("../outside"));
    Files.createSymbolicLink(checkout.resolve("dangling"), Path.of("missing/file.txt"));
    Files.createSymbolicLink(checkout.resolve("loop"), Path.of("loop"));
    Files.createSymbolicLink(checkout.resolve("inside_link"), Path.of("dir/file.txt"));

    SymlinkException e =
        assertThrows(
            SymlinkException.class, () -> SymlinkSafeFileVisitor.checkSymlinksInside(checkout));

    assertThat(e)
        .hasMessageThat()
        .isEqualTo(
            String.format(
                "Symlinks that point outside of '%s' or cannot be resolved: dangling,"
                    + " dir/outside_link, loop, relative_link",
                checkout));
  }

  @Test
  public void checkSymlinksInside_absoluteOrReenteringSymlinks_fails() throws Exception {
    write(checkout.resolve("dir/file.txt"));
    String checkoutName = checkout.getFileName().toString();
    String outsideName = outside.getFileName().toString();
    Files.createSymbolicLink(checkout.resolve("abs_inside"), checkout.resolve("dir/file.txt"));
    Files.createSymbolicLink(
        checkout.resolve("reenter"), Path.of("../" + checkoutName + "/dir/file.txt"));
    Files.createSymbolicLink(
        checkout.resolve("reenter_sibling"),
        Path.of("../" + outsideName + "/../" + checkoutName + "/dir/file.txt"));
    Files.createSymbolicLink(checkout.resolve("dir/parent_link"), Path.of(".."));
    Files.createSymbolicLink(
        checkout.resolve("dir/chained_reenter"),
        Path.of("parent_link/../" + checkoutName + "/dir/file.txt"));

    SymlinkException e =
        assertThrows(
            SymlinkException.class, () -> SymlinkSafeFileVisitor.checkSymlinksInside(checkout));

    assertThat(e)
        .hasMessageThat()
        .isEqualTo(
            String.format(
                "Symlinks that point outside of '%s' or cannot be resolved: abs_inside,"
                    + " dir/chained_reenter, reenter, reenter_sibling",
                checkout));
  }

  private void createSymlinks() throws IOException {
    write(checkout.resolve("dir/file.txt"));
    Files.createSymbolicLink(checkout.resolve("file_link"), Path.of("dir/file.txt"));
    Files.createSymbolicLink(checkout.resolve("dir_link"), Path.of("dir"));
    Files.createSymbolicLink(checkout.resolve("absolute_link"), checkout.resolve("dir/file.txt"));
    Files.createSymbolicLink(checkout.resolve("through_link"), Path.of("dir_link/file.txt"));
    Files.createSymbolicLink(checkout.resolve("chain"), Path.of("file_link"));
    Files.createSymbolicLink(checkout.resolve("root_link"), Path.of("."));
    Files.createSymbolicLink(checkout.resolve("dangling"), Path.of("missing/file.txt"));
    Files.createSymbolicLink(checkout.resolve("dangling_absolute"), checkout.resolve("missing"));
    Files.createSymbolicLink(
        checkout.resolve("dangling_through_link"), Path.of("dir_link/missing"));
    Files.createSymbolicLink(checkout.resolve("dangling_chain"), Path.of("dangling"));
    Files.createSymbolicLink(checkout.resolve("outside_file_link"), outside.resolve("secret.txt"));
    Files.createSymbolicLink(checkout.resolve("outside_dir_link"), outside.resolve("dir"));
    Files.createSymbolicLink(checkout.resolve("outside_relative_link"), Path.of("../outside"));
    Files.createSymbolicLink(
        checkout.resolve("outside_dangling_link"), outside.resolve("missing.txt"));
  }

  /** Records the files that it visits, relative to the checkout. */
  private class RecordingVisitor extends SymlinkSafeFileVisitor {

    private final List<String> visited = new ArrayList<>();

    RecordingVisitor(SymlinkPolicy symlinkPolicy) {
      super(symlinkPolicy, checkout);
    }

    @Override
    protected FileVisitResult visitCheckedFile(Path file, BasicFileAttributes attrs) {
      visited.add(checkout.relativize(file).toString());
      return FileVisitResult.CONTINUE;
    }
  }

  private static void write(Path file) throws IOException {
    Files.createDirectories(file.getParent());
    Files.writeString(file, "content", UTF_8);
  }
}
