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

import static com.google.common.base.Preconditions.checkNotNull;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import javax.annotation.Nullable;

/**
 * A {@link SimpleFileVisitor} for walks inside of a root directory, e.g. a checkout, that handles
 * symlinks the same way for all walks.
 *
 * <p>The walk never follows symlinks, even those whose targets stay inside the root: visitors
 * either act on symlinks as symlinks ({@link SymlinkPolicy#PRESERVE}) or skip them ({@link
 * SymlinkPolicy#SKIP}) so targets are only visited if they match directly. Before calling the
 * subclass, it fails with a {@link SymlinkException} if the walk starts at a path that resolves
 * outside of the root, e.g. because one of its parents is a symlink to another directory.
 *
 * <p>Explicit path checks ({@link #checkResolvesInsideRoot}) delegate to {@link
 * FileUtil#resolvesOutsideRoot}, allowing symlinks whose targets exist inside the root while
 * rejecting dangling symlinks and {@code ..} segments. Subclasses implement {@link
 * #visitCheckedFile}, and optionally {@link #preVisitCheckedDirectory}, {@link
 * #visitCheckedFileFailed}, and {@link #postVisitCheckedDirectory}. Subclasses that write to paths
 * that they didn't visit should check them with {@link #checkResolvesInsideRoot}. Don't walk with
 * {@link java.nio.file.FileVisitOption#FOLLOW_LINKS}.
 */
public abstract class SymlinkSafeFileVisitor extends SimpleFileVisitor<Path> {

  /** What the walk does with symlinks. */
  public enum SymlinkPolicy {
    /**
     * Visit them. Only for visitors that act on the symlinks themselves, e.g. that copy, move or
     * delete them as symlinks, and not on the files they point to.
     */
    PRESERVE,
    /** Don't visit them. For visitors that read or write the files they visit. */
    SKIP,
  }

  private final SymlinkPolicy symlinkPolicy;
  private final Path root;
  @Nullable private Path realRoot;
  // The directories that the current walk is in, innermost first. After its start, the walk only
  // visits the entries of these directories, so it can't have left the root.
  private final Deque<Path> openDirs = new ArrayDeque<>();

  /**
   * Creates a visitor for walks that start at {@code root}, or at a file or directory inside of it.
   */
  protected SymlinkSafeFileVisitor(SymlinkPolicy symlinkPolicy, Path root) {
    this.symlinkPolicy = checkNotNull(symlinkPolicy);
    this.root = checkNotNull(root);
  }

  /** Called by {@link #visitFile} for the files that pass the checks. */
  protected abstract FileVisitResult visitCheckedFile(Path file, BasicFileAttributes attrs)
      throws IOException;

  /** Called by {@link #preVisitDirectory} for the directories that pass the checks. */
  protected FileVisitResult preVisitCheckedDirectory(Path dir, BasicFileAttributes attrs)
      throws IOException {
    return FileVisitResult.CONTINUE;
  }

  /** Called by {@link #visitFileFailed}. */
  protected FileVisitResult visitCheckedFileFailed(Path file, IOException exc) throws IOException {
    throw exc;
  }

  /** Called by {@link #postVisitDirectory}. */
  protected FileVisitResult postVisitCheckedDirectory(Path dir, @Nullable IOException exc)
      throws IOException {
    if (exc != null) {
      throw exc;
    }
    return FileVisitResult.CONTINUE;
  }

  @Override
  public final FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
      throws IOException {
    if (Files.isSymbolicLink(dir)) {
      // The walk only enters a symlinked directory with FOLLOW_LINKS.
      openDirs.clear();
      throw new IllegalStateException(
          "Walks with a SymlinkSafeFileVisitor can't follow symlinks: " + dir);
    }
    if (isWalkStart(dir)) {
      startWalk(dir);
    }
    FileVisitResult result = runChecked(() -> preVisitCheckedDirectory(dir, attrs));
    if (result == FileVisitResult.CONTINUE) {
      openDirs.push(dir.toAbsolutePath());
    }
    return result;
  }

  @Override
  public final FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
    if (!attrs.isSymbolicLink() && Files.isSymbolicLink(file)) {
      // Files.walkFileTree only passes target attributes (attrs.isSymbolicLink() == false) for a
      // symlink when FOLLOW_LINKS is used.
      openDirs.clear();
      throw new IllegalStateException(
          "Walks with a SymlinkSafeFileVisitor can't follow symlinks: " + file);
    }
    if (isWalkStart(file)) {
      if (attrs.isSymbolicLink()) {
        startWalkAtSymlink(file);
      } else {
        startWalk(file);
      }
    }
    if (attrs.isSymbolicLink() && symlinkPolicy == SymlinkPolicy.SKIP) {
      return FileVisitResult.CONTINUE;
    }
    return runChecked(() -> visitCheckedFile(file, attrs));
  }

  @Override
  public final FileVisitResult visitFileFailed(Path file, IOException exc) throws IOException {
    if (isWalkStart(file)) {
      startWalk(file);
    }
    return runChecked(() -> visitCheckedFileFailed(file, exc));
  }

  @Override
  public final FileVisitResult postVisitDirectory(Path dir, @Nullable IOException exc)
      throws IOException {
    if (dir.toAbsolutePath().equals(openDirs.peek())) {
      openDirs.pop();
    }
    return runChecked(() -> postVisitCheckedDirectory(dir, exc));
  }

  /**
   * Fails if accessing {@code path} would follow a symlink outside of the root or through a
   * dangling symlink (see {@link FileUtil#resolvesOutsideRoot}).
   *
   * @throws SymlinkException if {@code path} resolves outside of the root or through a dangling
   *     symlink
   * @throws IllegalArgumentException if {@code path} contains a {@code ..} segment
   */
  protected final void checkResolvesInsideRoot(Path path) throws IOException {
    if (FileUtil.resolvesOutsideRealRoot(realRoot(), path)) {
      throw new SymlinkException(
          String.format("'%s' resolves outside of '%s' through a symlink", path, root));
    }
  }

  /**
   * Fails if {@code root} contains symlinks that are absolute, traverse outside of {@code root}, or
   * cannot be resolved (such as dangling symlinks or symlink loops).
   */
  public static void checkSymlinksInside(Path root) throws IOException {
    Path realRoot = root.toRealPath();
    List<String> outside = new ArrayList<>();
    Files.walkFileTree(
        root,
        new SymlinkSafeFileVisitor(SymlinkPolicy.PRESERVE, root) {
          @Override
          protected FileVisitResult visitCheckedFile(Path file, BasicFileAttributes attrs) {
            if (attrs.isSymbolicLink()) {
              try {
                checkSymlinkTargetStaysInsideRoot(root, realRoot, file);
                checkResolvesInsideRoot(file);
              } catch (IOException e) {
                outside.add(root.relativize(file).toString());
              }
            }
            return FileVisitResult.CONTINUE;
          }
        });
    if (!outside.isEmpty()) {
      Collections.sort(outside);
      throw new SymlinkException(
          String.format(
              "Symlinks that point outside of '%s' or cannot be resolved: %s",
              root, String.join(", ", outside)));
    }
  }

  private static void checkSymlinkTargetStaysInsideRoot(Path root, Path realRoot, Path symlink)
      throws IOException {
    Path target = Files.readSymbolicLink(symlink);
    if (target.isAbsolute()) {
      throw new SymlinkException(
          String.format("'%s' is an absolute symlink to '%s'", symlink, target));
    }
    Path parent = symlink.toAbsolutePath().getParent();
    if (parent == null) {
      throw new SymlinkException(
          String.format("'%s' resolves outside of '%s' through a symlink", symlink, root));
    }
    Path lexical = parent.toRealPath();
    if (!lexical.startsWith(realRoot)) {
      throw new SymlinkException(
          String.format("'%s' resolves outside of '%s' through a symlink", symlink, root));
    }
    Path resolved = lexical;
    for (Path segment : target) {
      String name = segment.toString();
      if (name.isEmpty() || name.equals(".")) {
        continue;
      }
      if (name.equals("..")) {
        if (lexical.equals(realRoot) || resolved.equals(realRoot)) {
          throw new SymlinkException(
              String.format("'%s' traverses outside of '%s' via '%s'", symlink, root, target));
        }
        lexical = lexical.getParent();
        resolved = resolved.getParent();
      } else {
        lexical = lexical.resolve(name);
        resolved = resolved.resolve(name);
        if (Files.isSymbolicLink(resolved)) {
          resolved = resolved.toRealPath();
          if (!resolved.startsWith(realRoot)) {
            throw new SymlinkException(
                String.format("'%s' traverses outside of '%s' via '%s'", symlink, root, target));
          }
        }
      }
    }
  }

  private Path realRoot() throws IOException {
    if (realRoot == null) {
      realRoot = root.toRealPath();
    }
    return realRoot;
  }

  // Files.walkFileTree visits the start of a walk first, and then only the entries of the
  // directories it enters.
  private boolean isWalkStart(Path path) {
    return openDirs.isEmpty() || !openDirs.peek().equals(path.toAbsolutePath().getParent());
  }

  private void startWalk(Path start) throws IOException {
    openDirs.clear();
    checkResolvesInsideRoot(start);
  }

  private void startWalkAtSymlink(Path symlink) throws IOException {
    openDirs.clear();
    // Checked before getParent() so a trailing '..' cannot be dropped.
    FileUtil.checkNoDotDot(symlink);
    Path parent = symlink.toAbsolutePath().getParent();
    if (parent == null) {
      throw new SymlinkException(
          String.format("'%s' resolves outside of '%s' through a symlink", symlink, root));
    }
    checkResolvesInsideRoot(parent);
  }

  @FunctionalInterface
  private interface CheckedVisit {
    FileVisitResult run() throws IOException;
  }

  private FileVisitResult runChecked(CheckedVisit visit) throws IOException {
    try {
      FileVisitResult result = visit.run();
      if (result == FileVisitResult.TERMINATE) {
        openDirs.clear();
      }
      return result;
    } catch (Throwable t) {
      openDirs.clear();
      throw t;
    }
  }
}
