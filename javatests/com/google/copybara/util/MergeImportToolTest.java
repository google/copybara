/*
 * Copyright (C) 2022 Google Inc.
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.google.common.collect.ImmutableList;
import com.google.copybara.exception.ValidationException;
import com.google.copybara.testing.OptionsBuilder;
import com.google.copybara.util.MergeImportTool.MergeRunner;
import com.google.copybara.util.console.Message.MessageType;
import com.google.copybara.util.console.testing.TestingConsole;
import com.google.re2j.Pattern;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.Mockito;

@RunWith(JUnit4.class)
public final class MergeImportToolTest {

  @Rule public final TemporaryFolder tmpFolder = new TemporaryFolder();
  private String diff3Bin;
  private Glob glob;
  private Path packagePath;
  private Path originWorkdir;
  private Path destinationWorkdir;
  private Path baselineWorkdir;
  private Path diffToolWorkdir;
  private MergeRunner commandLineDiffUtil;
  private MergeImportTool underTest;
  private TestingConsole console;

  @Before
  public void setUp() throws IOException {
    diff3Bin = new OptionsBuilder().general.getDiffBin();
    Path rootPath = tmpFolder.getRoot().toPath();
    packagePath = Path.of("");
    glob = Glob.createGlob(ImmutableList.of("**"));
    originWorkdir = createDir(rootPath, "origin");
    destinationWorkdir = createDir(rootPath, "destination");
    baselineWorkdir = createDir(rootPath, "baseline");
    diffToolWorkdir = createDir(rootPath, "diffTool");
    console = new TestingConsole();
    commandLineDiffUtil = new CommandLineDiffUtil(diff3Bin, null, null);
    underTest = new MergeImportTool(console, commandLineDiffUtil, 10, null);
  }

  @Test
  public void testMergeSuccess() throws Exception {
    String fileName = "foo.txt";
    String commonFileContents = "a\nb\nc\n";
    writeFile(baselineWorkdir, fileName, commonFileContents);
    writeFile(originWorkdir, fileName, "foo\n".concat(commonFileContents));
    writeFile(destinationWorkdir, fileName, commonFileContents.concat("bar\n"));

    var unused =
        underTest.mergeImport(
            originWorkdir, destinationWorkdir, baselineWorkdir, diffToolWorkdir, glob, packagePath);

    assertThat(Files.readString(originWorkdir.resolve(fileName)))
        .isEqualTo("foo\n".concat(commonFileContents).concat("bar\n"));
  }

  @Test
  public void testMergeDebug() throws Exception {
    Pattern p = Pattern.compile(".*foo.txt");
    commandLineDiffUtil = new CommandLineDiffUtil(diff3Bin, null, p);
    underTest = new MergeImportTool(console, commandLineDiffUtil, 10, p);

    String commonFileContents = "a\nb\nc\n";
    writeFile(baselineWorkdir, "foo.txt", commonFileContents);
    writeFile(originWorkdir, "foo.txt", "foo\n".concat(commonFileContents));
    writeFile(destinationWorkdir, "foo.txt", commonFileContents.concat("bar\n"));

    writeFile(baselineWorkdir, "bar.txt", commonFileContents);
    writeFile(originWorkdir, "bar.txt", "foo\n".concat(commonFileContents));
    writeFile(destinationWorkdir, "bar.txt", commonFileContents.concat("bar\n"));

    var unused =
        underTest.mergeImport(
            originWorkdir, destinationWorkdir, baselineWorkdir, diffToolWorkdir, glob, packagePath);

    console.assertThat().timesInLog(3, MessageType.VERBOSE, "MERGE_DEBUG.*foo.txt.*");
    console.assertThat().timesInLog(0, MessageType.VERBOSE, "MERGE_DEBUG.*bar.txt.*");

    assertThat(Files.readString(originWorkdir.resolve("foo.txt")))
        .isEqualTo("foo\n".concat(commonFileContents).concat("bar\n"));
    assertThat(Files.readString(originWorkdir.resolve("bar.txt")))
        .isEqualTo("foo\n".concat(commonFileContents).concat("bar\n"));
  }

  @Test
  public void testDestinationOnlyFilePersists() throws Exception {
    // file only exists in destination, not in baseline or origin
    String destinationFilename = "foo/destination.txt";
    String destinationFileContents = "destination only stuff";
    writeFile(destinationWorkdir, destinationFilename, "destination only stuff");

    var unused =
        underTest.mergeImport(
            originWorkdir, destinationWorkdir, baselineWorkdir, diffToolWorkdir, glob, packagePath);

    assertThat(Files.readString(originWorkdir.resolve(destinationFilename)))
        .isEqualTo(destinationFileContents);
  }

  @Test
  public void testDeletedFileDoesNotPersist() throws Exception {
    // file exists at baseline and in destination, but not in origin
    String fileName = "foo.txt";
    String fileContents = "a\nb\nc\n";
    writeFile(baselineWorkdir, fileName, fileContents);
    writeFile(destinationWorkdir, fileName, fileContents);

    var unused =
        underTest.mergeImport(
            originWorkdir, destinationWorkdir, baselineWorkdir, diffToolWorkdir, glob, packagePath);

    assertThat(Files.exists(originWorkdir.resolve(fileName))).isFalse();
  }

  @Test
  public void testBinaryFileSkipped() throws Exception {
    String fileName = "foo.bin";
    Files.createDirectories(originWorkdir.resolve(fileName).getParent());
    writeBinaryFile(originWorkdir, fileName, new byte[] {1, 2, 3, 4, 5});
    Files.createDirectories(baselineWorkdir.resolve(fileName).getParent());
    writeBinaryFile(baselineWorkdir, fileName, new byte[] {});
    Files.createDirectories(destinationWorkdir.resolve(fileName).getParent());
    writeBinaryFile(
        destinationWorkdir,
        fileName,
        // captured from problematic binary file
        "\n˝\u000E\n#unittest_import_public_proto3.proto\u0012\u0018protobuf_unittest_import\"#\n\u0013PublicImportMessage\u0012\f\n\u0001e\u0018\u0001 \u0001(\u0005R\u0001eB\u001D™\u0002\u001AGoogle.Protobuf.TestProtosJÔ\n\u0006\u0012\u0004 \u0000(\u0001\nˆ\f\n \u0001\f\u0012\u0003 \u0000\u00122¡\f"
            .getBytes(UTF_8));

    var unused =
        underTest.mergeImport(
            originWorkdir, destinationWorkdir, baselineWorkdir, diffToolWorkdir, glob, packagePath);

    console
        .assertThat()
        .logContains(
            MessageType.WARNING,
            String.format(
                "diff3 exited with code 2 for path %s, skipping", originWorkdir.resolve(fileName)));
  }

  @Test
  public void testNoUtf8Normalization() throws Exception {
    String fileName = "foo.bin";
    // hex string that diff
    byte[] fileContents = {(byte) 0xef, (byte) 0xbf};

    // all files are the same
    Files.createDirectories(originWorkdir.resolve(fileName).getParent());
    writeBinaryFile(originWorkdir, fileName, fileContents);
    Files.createDirectories(baselineWorkdir.resolve(fileName).getParent());
    writeBinaryFile(baselineWorkdir, fileName, fileContents);
    Files.createDirectories(destinationWorkdir.resolve(fileName).getParent());
    writeBinaryFile(destinationWorkdir, fileName, fileContents);

    var unused =
        underTest.mergeImport(
            originWorkdir, destinationWorkdir, baselineWorkdir, diffToolWorkdir, glob, packagePath);

    assertThat(Files.readAllBytes(originWorkdir.resolve(fileName))).isEqualTo(fileContents);
  }

  @Test
  public void testMergeConflict() throws Exception {
    String fileName = "foo.txt";
    writeFile(baselineWorkdir, fileName, "a\nb\nc\n");
    writeFile(originWorkdir, fileName, "d\ne\nf\n");
    writeFile(destinationWorkdir, fileName, "g\nh\ni");

    var unused =
        underTest.mergeImport(
            originWorkdir, destinationWorkdir, baselineWorkdir, diffToolWorkdir, glob, packagePath);

    console
        .assertThat()
        .logContains(
            MessageType.WARNING,
            String.format("Merge error for path %s", originWorkdir.resolve(fileName)));
    assertThat(Files.readString(originWorkdir.resolve(fileName)))
        .isEqualTo(
            """
            <<<<<<< origin/foo.txt
            d
            e
            f
            =======
            g
            h
            i>>>>>>> destination/foo.txt
            """);
  }

  @Test
  public void testSameHunkInOriginAndDestinationWithUnrelatedEdit_mergesCleanly() throws Exception {
    String fileName = "foo.txt";
    writeFile(baselineWorkdir, fileName, "a\nb\nc\nd\ne\n");
    writeFile(originWorkdir, fileName, "origin_edit\na\nb\nc\nd\nsame_hunk\n");
    writeFile(destinationWorkdir, fileName, "a\nb\nc\nd\nsame_hunk\n");

    ImmutableList<String> mergeErrors =
        underTest.mergeImport(
            originWorkdir, destinationWorkdir, baselineWorkdir, diffToolWorkdir, glob, packagePath);

    assertThat(mergeErrors).isEmpty();
    assertThat(Files.readString(originWorkdir.resolve(fileName)))
        .isEqualTo("origin_edit\na\nb\nc\nd\nsame_hunk\n");
  }

  @Test
  public void testNoDestinationEdits_noMergeImport() throws Exception {
    commandLineDiffUtil = Mockito.mock(MergeRunner.class);
    String fileName = "foo.txt";
    String commonFileContents = "a\nb\nc\n";
    writeFile(baselineWorkdir, fileName, commonFileContents);
    writeFile(originWorkdir, fileName, "foo\n".concat(commonFileContents));
    writeFile(destinationWorkdir, fileName, commonFileContents);
    underTest = new MergeImportTool(console, commandLineDiffUtil, 10, null);

    var unused =
        underTest.mergeImport(
            originWorkdir, destinationWorkdir, baselineWorkdir, diffToolWorkdir, glob, packagePath);

    verify(commandLineDiffUtil, times(0))
        .merge(any(Path.class), any(Path.class), any(Path.class), any(Path.class));
  }

  @Test
  public void testOriginEqualsDestination_noMergeImport() throws Exception {
    commandLineDiffUtil = Mockito.mock(MergeRunner.class);
    String fileName = "foo.txt";
    String commonFileContents = "a\nb\nc\n";
    String additionalFileContents = "foo\n";
    writeFile(baselineWorkdir, fileName, commonFileContents);
    writeFile(originWorkdir, fileName, commonFileContents.concat(additionalFileContents));
    writeFile(destinationWorkdir, fileName, commonFileContents.concat(additionalFileContents));
    underTest = new MergeImportTool(console, commandLineDiffUtil, 10, null);

    var unused =
        underTest.mergeImport(
            originWorkdir, destinationWorkdir, baselineWorkdir, diffToolWorkdir, glob, packagePath);

    verify(commandLineDiffUtil, never())
        .merge(any(Path.class), any(Path.class), any(Path.class), any(Path.class));
  }

  @Test
  public void testDestinationOnlyFileNotCopiedThroughOriginSymlink() throws Exception {
    Path outside = createDir(tmpFolder.getRoot().toPath(), "outside");
    Files.createSymbolicLink(originWorkdir.resolve("foo"), outside);
    writeFile(destinationWorkdir, "foo/destination.txt", "destination only stuff");

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                underTest.mergeImport(
                    originWorkdir,
                    destinationWorkdir,
                    baselineWorkdir,
                    diffToolWorkdir,
                    glob,
                    packagePath));

    assertThat(e).hasMessageThat().contains("origin: foo/destination.txt");
    assertThat(Files.exists(outside.resolve("destination.txt"))).isFalse();
  }

  @Test
  public void testFileNotMergedThroughDestinationSymlink() throws Exception {
    Path outside = createDir(tmpFolder.getRoot().toPath(), "outside");
    String commonFileContents = "a\nb\nc\n";
    writeFile(outside, "foo.txt", commonFileContents.concat("secret\n"));
    Files.createSymbolicLink(destinationWorkdir.resolve("dir"), outside);
    writeFile(baselineWorkdir, "dir/foo.txt", commonFileContents);
    writeFile(originWorkdir, "dir/foo.txt", "foo\n".concat(commonFileContents));

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                underTest.mergeImport(
                    originWorkdir,
                    destinationWorkdir,
                    baselineWorkdir,
                    diffToolWorkdir,
                    glob,
                    packagePath));

    assertThat(e).hasMessageThat().contains("destination: dir/foo.txt");
    assertThat(Files.readString(originWorkdir.resolve("dir/foo.txt")))
        .isEqualTo("foo\n".concat(commonFileContents));
  }

  @Test
  public void testFileMergedThroughSymlinkInsideWorkdir() throws Exception {
    String commonFileContents = "a\nb\nc\n";
    writeFile(destinationWorkdir, "real/foo.txt", commonFileContents.concat("bar\n"));
    Files.createSymbolicLink(destinationWorkdir.resolve("dir"), destinationWorkdir.resolve("real"));
    writeFile(baselineWorkdir, "dir/foo.txt", commonFileContents);
    writeFile(originWorkdir, "dir/foo.txt", "foo\n".concat(commonFileContents));

    var _ =
        underTest.mergeImport(
            originWorkdir, destinationWorkdir, baselineWorkdir, diffToolWorkdir, glob, packagePath);

    assertThat(Files.readString(originWorkdir.resolve("dir/foo.txt")))
        .isEqualTo("foo\n".concat(commonFileContents).concat("bar\n"));
  }

  @Test
  public void testFileNotMergedThroughBaselineSymlink() throws Exception {
    Path outside = createDir(tmpFolder.getRoot().toPath(), "outside");
    String commonFileContents = "a\nb\nc\n";
    writeFile(outside, "foo.txt", commonFileContents);
    Files.createSymbolicLink(baselineWorkdir.resolve("foo.txt"), outside.resolve("foo.txt"));
    writeFile(originWorkdir, "foo.txt", "foo\n".concat(commonFileContents));
    writeFile(destinationWorkdir, "foo.txt", commonFileContents.concat("bar\n"));

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                underTest.mergeImport(
                    originWorkdir,
                    destinationWorkdir,
                    baselineWorkdir,
                    diffToolWorkdir,
                    glob,
                    packagePath));

    assertThat(e).hasMessageThat().contains("baseline: foo.txt");
    assertThat(Files.readString(originWorkdir.resolve("foo.txt")))
        .isEqualTo("foo\n".concat(commonFileContents));
  }

  @Test
  public void testDestinationOnlyFileCopiedThroughOriginSymlinkInsideWorkdir() throws Exception {
    Files.createDirectories(originWorkdir.resolve("bar"));
    Files.createSymbolicLink(originWorkdir.resolve("foo"), Path.of("bar"));
    writeFile(destinationWorkdir, "foo/destination.txt", "destination only stuff");

    var _ =
        underTest.mergeImport(
            originWorkdir, destinationWorkdir, baselineWorkdir, diffToolWorkdir, glob, packagePath);

    assertThat(Files.readString(originWorkdir.resolve("bar/destination.txt")))
        .isEqualTo("destination only stuff");
  }

  @Test
  public void testFailsWhenOriginSymlinkCannotBeResolved() throws Exception {
    // A symlink loop makes resolving the path fail with an IOException.
    Files.createSymbolicLink(originWorkdir.resolve("loop"), Path.of("loop"));
    writeFile(destinationWorkdir, "loop/destination.txt", "destination only stuff");

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                underTest.mergeImport(
                    originWorkdir,
                    destinationWorkdir,
                    baselineWorkdir,
                    diffToolWorkdir,
                    glob,
                    packagePath));

    assertThat(e).hasMessageThat().contains("origin: loop/destination.txt");
  }

  @Test
  public void testDestinationFile_baselineSymlinkOutside_fails() throws Exception {
    Path outside = createDir(tmpFolder.getRoot().toPath(), "outside");
    writeFile(outside, "foo.txt", "a\nb\nc\n");
    Files.createSymbolicLink(baselineWorkdir.resolve("foo.txt"), outside.resolve("foo.txt"));
    writeFile(destinationWorkdir, "foo.txt", "a\nb\nc\n");

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                underTest.mergeImport(
                    originWorkdir,
                    destinationWorkdir,
                    baselineWorkdir,
                    diffToolWorkdir,
                    glob,
                    packagePath));

    assertThat(e).hasMessageThat().contains("baseline: foo.txt");
    assertThat(Files.readString(outside.resolve("foo.txt"))).isEqualTo("a\nb\nc\n");
    assertThat(Files.isSymbolicLink(baselineWorkdir.resolve("foo.txt"))).isTrue();
    assertThat(Files.exists(destinationWorkdir.resolve("foo.txt"))).isTrue();
    assertThat(Files.exists(originWorkdir.resolve("foo.txt"))).isFalse();
  }

  @Test
  public void testDeletePropagation_destinationDirSymlinkOutside_isNotWalked() throws Exception {
    // The destination walk must not follow symlinked dirs: the delete-propagation branch only
    // checks the origin and baseline paths, so following one would delete files outside.
    Path outside = createDir(tmpFolder.getRoot().toPath(), "outside");
    writeFile(outside, "foo.txt", "a\nb\nc\n");
    Files.createSymbolicLink(destinationWorkdir.resolve("dir"), outside);
    writeFile(baselineWorkdir, "dir/foo.txt", "a\nb\nc\n");

    var _ =
        underTest.mergeImport(
            originWorkdir, destinationWorkdir, baselineWorkdir, diffToolWorkdir, glob, packagePath);

    assertThat(Files.readString(outside.resolve("foo.txt"))).isEqualTo("a\nb\nc\n");
    assertThat(Files.exists(originWorkdir.resolve("dir"))).isFalse();
  }

  @Test
  public void testDestinationFile_danglingOriginSymlink_fails() throws Exception {
    Files.createSymbolicLink(originWorkdir.resolve("foo.txt"), Path.of("/nonexistent/foo.txt"));
    writeFile(baselineWorkdir, "foo.txt", "a\nb\nc\n");
    writeFile(destinationWorkdir, "foo.txt", "a\nb\nc\n");

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                underTest.mergeImport(
                    originWorkdir,
                    destinationWorkdir,
                    baselineWorkdir,
                    diffToolWorkdir,
                    glob,
                    packagePath));

    assertThat(e).hasMessageThat().contains("origin: foo.txt");
    assertThat(Files.readSymbolicLink(originWorkdir.resolve("foo.txt")).toString())
        .isEqualTo("/nonexistent/foo.txt");
    assertThat(Files.exists(destinationWorkdir.resolve("foo.txt"))).isTrue();
  }

  @Test
  public void testDestinationOnlyFile_originDirSymlinkOutside_listsPathsRegardlessOfExistence()
      throws Exception {
    Path outside = createDir(tmpFolder.getRoot().toPath(), "outside");
    writeFile(outside, "present.txt", "outside content");
    Files.createSymbolicLink(originWorkdir.resolve("dir"), outside);
    writeFile(destinationWorkdir, "dir/present.txt", "destination only stuff");
    writeFile(destinationWorkdir, "dir/missing.txt", "destination only stuff");

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                underTest.mergeImport(
                    originWorkdir,
                    destinationWorkdir,
                    baselineWorkdir,
                    diffToolWorkdir,
                    glob,
                    packagePath));

    assertThat(Files.readString(outside.resolve("present.txt"))).isEqualTo("outside content");
    assertThat(Files.exists(outside.resolve("missing.txt"))).isFalse();
    // The escape check runs before exists(), so whether the outside path exists doesn't show.
    assertThat(e).hasMessageThat().contains("origin: dir/missing.txt");
    assertThat(e).hasMessageThat().contains("origin: dir/present.txt");
  }

  private Path createDir(Path parent, String name) throws IOException {
    Path path = parent.resolve(name);
    Files.createDirectories(path);
    return path;
  }

  private void writeBinaryFile(Path parent, String fileName, byte[] fileContents) throws Exception {
    Path filePath = parent.resolve(fileName);
    Files.createDirectories(filePath.getParent());
    Files.write(filePath, fileContents);
  }

  private void writeFile(Path parent, String fileName, String fileContents) throws IOException {
    Path filePath = parent.resolve(fileName);
    Files.createDirectories(filePath.getParent());
    Files.writeString(parent.resolve(filePath), fileContents);
  }
}
