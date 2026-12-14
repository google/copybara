/*
 * Copyright (C) 2016 Google Inc.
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

import static com.google.common.base.Throwables.throwIfInstanceOf;
import static com.google.common.base.Throwables.throwIfUnchecked;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.Streams.stream;
import static com.google.common.truth.Truth.assertThat;
import static com.google.copybara.TransformWork.COPYBARA_CONFIG_PATH_LABEL;
import static com.google.copybara.TransformWork.COPYBARA_CONTEXT_REFERENCE_LABEL;
import static com.google.copybara.TransformWork.COPYBARA_WORKFLOW_NAME_LABEL;
import static com.google.copybara.WorkflowMode.CHANGE_REQUEST;
import static com.google.copybara.WorkflowMode.ITERATIVE;
import static com.google.copybara.WorkflowMode.SQUASH;
import static com.google.copybara.git.GitRepository.GIT_DESCRIBE_ABBREV;
import static com.google.copybara.git.GitRepository.newBareRepo;
import static com.google.copybara.testing.DummyOrigin.HEAD;
import static com.google.copybara.testing.FileSubjects.assertThatPath;
import static com.google.copybara.util.CommandRunner.DEFAULT_TIMEOUT;
import static com.google.copybara.util.DiffUtil.DiffFile.Operation.ADD;
import static com.google.copybara.util.DiffUtil.DiffFile.Operation.DELETE;
import static com.google.copybara.util.DiffUtil.DiffFile.Operation.MODIFIED;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;

import com.google.common.base.Joiner;
import com.google.common.base.StandardSystemProperty;
import com.google.common.base.Strings;
import com.google.common.base.Suppliers;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.hash.Hashing;
import com.google.common.io.BaseEncoding;
import com.google.common.jimfs.Jimfs;
import com.google.copybara.Destination.Writer;
import com.google.copybara.Info.MigrationReference;
import com.google.copybara.authoring.Author;
import com.google.copybara.authoring.AuthorParser;
import com.google.copybara.config.Config;
import com.google.copybara.config.ConfigFile;
import com.google.copybara.config.MapConfigFile;
import com.google.copybara.config.Migration;
import com.google.copybara.config.PathBasedConfigFile;
import com.google.copybara.effect.DestinationEffect;
import com.google.copybara.exception.CannotResolveRevisionException;
import com.google.copybara.exception.ChangeRejectedException;
import com.google.copybara.exception.EmptyChangeException;
import com.google.copybara.exception.MissingPreconditionException;
import com.google.copybara.exception.NotADestinationFileException;
import com.google.copybara.exception.RepoException;
import com.google.copybara.exception.ValidationException;
import com.google.copybara.exception.VoidOperationException;
import com.google.copybara.git.GitEnvironment;
import com.google.copybara.git.GitRepository;
import com.google.copybara.git.GitRepository.GitLogEntry;
import com.google.copybara.git.GitRevision;
import com.google.copybara.hg.HgRepository;
import com.google.copybara.monitor.EventMonitor.ChangeMigrationFinishedEvent;
import com.google.copybara.remotefile.HttpStreamFactory;
import com.google.copybara.revision.Change;
import com.google.copybara.revision.Revision;
import com.google.copybara.testing.CountingJjOptions;
import com.google.copybara.testing.DummyOrigin;
import com.google.copybara.testing.DummyRevision;
import com.google.copybara.testing.FileSubjects;
import com.google.copybara.testing.OptionsBuilder;
import com.google.copybara.testing.RecordsProcessCallDestination;
import com.google.copybara.testing.RecordsProcessCallDestination.ProcessedChange;
import com.google.copybara.testing.SkylarkTestExecutor;
import com.google.copybara.testing.TestingEventMonitor;
import com.google.copybara.testing.TransformResults;
import com.google.copybara.testing.TransformWorks;
import com.google.copybara.testing.git.GitTestUtil;
import com.google.copybara.util.ConsistencyFile;
import com.google.copybara.util.DiffUtil.DiffFile;
import com.google.copybara.util.FileUtil;
import com.google.copybara.util.FileUtil.CopySymlinkStrategy;
import com.google.copybara.util.Glob;
import com.google.copybara.util.console.Console;
import com.google.copybara.util.console.Message;
import com.google.copybara.util.console.Message.MessageType;
import com.google.copybara.util.console.testing.TestingConsole;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoField;
import java.time.temporal.TemporalAccessor;
import java.util.HashSet;
import java.util.List;
import java.util.Map.Entry;
import java.util.Set;
import javax.annotation.Nullable;
import net.starlark.java.annot.Param;
import net.starlark.java.annot.StarlarkBuiltin;
import net.starlark.java.annot.StarlarkMethod;
import net.starlark.java.eval.StarlarkValue;
import org.junit.Before;
import org.junit.Ignore;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.Mockito;

@RunWith(JUnit4.class)
public class WorkflowTest {

  private static final String PREFIX = "TRANSFORMED";
  private static final Author ORIGINAL_AUTHOR =
      new Author("Foo Bar", "foo@bar.com");
  private static final Author NOT_ALLOWED_ORIGINAL_AUTHOR =
      new Author("Secret Coder", "secret@coder.com");
  private static final Author DEFAULT_AUTHOR = new Author("Copybara", "no-reply@google.com");
  private static final String FORCED_MESSAGE = "Test forced message";
  private static final Author FORCED_AUTHOR =
      new Author("Forced Author", "<forcedauthor@google.com>");

  protected DummyOrigin origin;
  private RecordsProcessCallDestination destination;
  protected OptionsBuilder options;
  private String authoring;

  private SkylarkTestExecutor skylark;

  protected ImmutableList<String> transformations;
  protected Path workdir;
  private boolean includeReleaseNotes;
  private String originFiles;
  private String destinationFiles;
  private TestingEventMonitor eventMonitor;
  private TransformWork transformWork;
  private boolean setRevId;
  private boolean smartPrune;
  private String mergeImport;
  private String consistencyFilePath;
  private String autoPatchFileDirectoryPrefix;
  private String autoPatchfileContentsPrefix;
  private String autoPatchfileDirectory;
  private String autoPatchfileSuffix;
  private boolean autoPatchfileStripFilenamesAndLineNumbers;
  private String autoPatchfileGlob;
  private boolean migrateNoopChangesField;
  private ImmutableList<String> extraWorkflowFields = ImmutableList.of();
  private String afterMergeTransformations;
  private String afterMigration;

  public ImmutableMap<String, String> env = ImmutableMap.of();

  @Before
  public void setup() throws Exception {
    options = new OptionsBuilder();
    options.setOutputRootToTmpDir();
    authoring = "authoring.overwrite('" + DEFAULT_AUTHOR + "')";
    includeReleaseNotes = false;
    workdir = Files.createTempDirectory("workdir");
    Files.createDirectories(workdir);
    origin = new DummyOrigin().setAuthor(ORIGINAL_AUTHOR);
    originFiles = "glob(['**'], exclude = ['copy.bara.sky', 'excluded/**'])";
    destinationFiles = "glob(['**'])";
    destination = new RecordsProcessCallDestination();
    transformations =
        ImmutableList.of(
            String.format(
                """
                core.replace(
                    before = '${linestart}${number}',
                    after = '${linestart}%s${number}',
                    regex_groups = {
                      'number'    : '[0-9]+',
                      'linestart' : '^',
                    },
                    multiline = True,
                )\
                """,
                PREFIX));
    TestingConsole console = new TestingConsole();
    options.setConsole(console);
    options.testingOptions.origin = origin;
    options.testingOptions.destination = destination;
    options.setForce(true); // Force by default unless we are testing the flag.
    options.setEnvironment(
        ImmutableMap.<String, String>builder()
            .putAll(options.general.getEnvironment())
            .putAll(env)
            .buildKeepingLast());
    skylark = new SkylarkTestExecutor(options);
    eventMonitor = new TestingEventMonitor();
    options.general.enableEventMonitor("test", eventMonitor);
    transformWork = TransformWorks.of(workdir, "example", console);
    setRevId = true;
    smartPrune = false;
    mergeImport = "False";
    consistencyFilePath = "None";
    autoPatchFileDirectoryPrefix = "";
    autoPatchfileContentsPrefix = "";
    autoPatchfileSuffix = "";
    autoPatchfileDirectory = "";
    autoPatchfileStripFilenamesAndLineNumbers = false;
    autoPatchfileGlob = "None";
    migrateNoopChangesField = false;
    afterMigration = "";
    extraWorkflowFields = ImmutableList.of();
  }

  public GitEnvironment getGitEnv() {
    return GitTestUtil.getGitEnv();
  }

  protected TestingConsole console() {
    return (TestingConsole) options.general.console();
  }

  protected Workflow<?, ?> workflow() throws ValidationException, IOException {
    origin.addSimpleChange(/* timestamp= */ 42);
    return skylarkWorkflow("default", SQUASH);
  }

  private Workflow<?, ?> skylarkWorkflowInDirectory(String name, WorkflowMode mode, String dir)
      throws IOException, ValidationException {
    String config = getConfigString(name, mode);
    System.err.println(config);
    return (Workflow<?, ?>) loadConfigInDirectory(config, dir).getMigration(name);
  }

  private Workflow<?, ?> skylarkWorkflow(String name, WorkflowMode mode)
      throws IOException, ValidationException {
    String config = getConfigString(name, mode);
    System.err.println(config);
    return (Workflow<?, ?>) loadConfig(config).getMigration(name);
  }

  private String getConfigString(String name, WorkflowMode mode) {
    List<String> transformations = Lists.newArrayList(this.transformations);
    if (includeReleaseNotes) {
      transformations.add("metadata.squash_notes()");
    }
    String config =
        """
        core.workflow(
            name = '%s',
            origin = testing.origin(),
            destination = testing.destination(),
            origin_files = %s,
            destination_files = %s,
            transformations = %s,
            authoring = %s,
            set_rev_id = %s,
            smart_prune = %s,
            merge_import = %s,
            consistency_file_path = %s,
            %s
            %s
            ::autopatch_placeholder::
            migrate_noop_changes = %s,
            mode = '%s',
            %s
        )
        """
            .formatted(
                name,
                originFiles,
                destinationFiles,
                transformations,
                authoring,
                (setRevId ? "True" : "False"),
                (smartPrune ? "True" : "False"),
                mergeImport,
                consistencyFilePath,
                (!afterMigration.isEmpty() ? "    after_migration = " + afterMigration + "," : ""),
                (afterMergeTransformations != null
                    ? "after_merge_transformations = " + afterMergeTransformations + ","
                    : ""),
                (migrateNoopChangesField ? "True" : "False"),
                mode,
                (extraWorkflowFields.isEmpty()
                    ? ""
                    : "    " + Joiner.on(",\n    ").join(extraWorkflowFields) + ","));
    if (!Strings.isNullOrEmpty(autoPatchfileContentsPrefix)) {
      config =
          config.replace(
              "::autopatch_placeholder::",
              """
                  autopatch_config = core.autopatch_config(
                      header = %s,
                      suffix = %s,
                      directory_prefix = %s,
                      directory = %s,
                      strip_file_names_and_line_numbers = %s,
                      paths = %s,
                  ),
              """
                  .formatted(
                      autoPatchfileContentsPrefix,
                      autoPatchfileSuffix,
                      autoPatchFileDirectoryPrefix,
                      autoPatchfileDirectory,
                      (autoPatchfileStripFilenamesAndLineNumbers ? "True" : "False"),
                      autoPatchfileGlob));
    } else {
      config = config.replace("::autopatch_placeholder::", "");
    }
    return config;
  }

  private String getConfigString(
      String name, WorkflowMode mode, ImmutableList<String> extraFields) {
    ImmutableList<String> previousExtraFields = this.extraWorkflowFields;
    try {
      this.extraWorkflowFields = extraFields;
      return getConfigString(name, mode);
    } finally {
      this.extraWorkflowFields = previousExtraFields;
    }
  }

  private Workflow<?, ?> iterativeWorkflow(String workflowName, @Nullable String previousRef)
      throws ValidationException, IOException {
    options.workflowOptions.lastRevision = previousRef;
    options.general.enableEventMonitor("test", eventMonitor);
    options.general.setConsoleForTest(console());
    return skylarkWorkflow(workflowName, WorkflowMode.ITERATIVE);
  }

  private Workflow<?, ?> iterativeWorkflow(@Nullable String previousRef)
      throws ValidationException, IOException {
    return iterativeWorkflow("default", previousRef);
  }

  private Workflow<?, ?> changeRequestWorkflow(@Nullable String baseline)
      throws ValidationException, IOException {
    options.workflowOptions.changeBaseline = baseline;
    return skylarkWorkflow("default", WorkflowMode.CHANGE_REQUEST);
  }

  @Test
  public void defaultNameIsDefault() throws Exception {
    assertThat(workflow().getName()).isEqualTo("default");
  }

  @Test
  public void testGetDefinitionStack() throws Exception {
    Workflow<?, ?> workflow = skylarkWorkflow("test_stack", SQUASH);
    assertThat(workflow.getDefinitionStack().get(0).location.file()).isEqualTo("copy.bara.sky");
    assertThat(workflow.getDefinitionStack().get(1).name).isEqualTo("workflow");
  }

  @Test
  public void testGetDefinitionStackWithLoad() throws Exception {
    String libContent =
        """
        def git_to_third_party(name):
            core.workflow(
                name = name,
                origin = testing.origin(),
                destination = testing.destination(),
                authoring = authoring.overwrite('Copybara <no-reply@google.com>'),
                mode = 'SQUASH',
            )
        """;
    String mainContent =
        """
        load('lib', 'git_to_third_party')

        git_to_third_party(name = 'default')
        """;
    Migration migration =
        skylark
            .loadConfig(
                new MapConfigFile(
                    ImmutableMap.of(
                        "lib.bara.sky",
                        libContent.getBytes(UTF_8),
                        "copy.bara.sky",
                        mainContent.getBytes(UTF_8)),
                    "copy.bara.sky"))
            .getMigration("default");
    assertThat(migration.getDefinitionStack().get(0).location.file()).matches("copy\\.bara\\.sky");
    assertThat(migration.getDefinitionStack().get(1).name).matches("git_to_third_party");
    assertThat(migration.getDefinitionStack().get(1).location.file()).matches("lib\\.bara\\.sky");
    assertThat(migration.getDefinitionStack().get(2).name).matches("workflow");
  }

  @Test
  public void toStringIncludesName() throws Exception {
    assertThat(skylarkWorkflow("toStringIncludesName", SQUASH).toString())
        .contains("toStringIncludesName");
  }

  @Test
  public void squashWorkflowTestRecordContextReference() throws Exception {
    origin.addSimpleChange(/* timestamp= */ 1);
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = workflow();
    workflow.run(workdir, ImmutableList.of("HEAD"));
    ProcessedChange change = Iterables.getOnlyElement(destination.processed);
    assertThat(change.getRequestedRevision().contextReference()).isEqualTo("HEAD");
  }

  @Test
  public void squashWorkflowPublishesEvents() throws Exception {
    origin.addSimpleChange(/* timestamp= */ 1);
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = workflow();
    workflow.run(workdir, ImmutableList.of("HEAD"));
    assertThat(eventMonitor.changeMigrationStartedEventCount()).isEqualTo(1);
    assertThat(eventMonitor.changeMigrationFinishedEventCount()).isEqualTo(1);
  }

  @Test
  public void expectedFixedRefDoesNotMatch() throws Exception {
    options.workflowOptions.expectedFixedRef = "capybara";
    origin.addSimpleChangeWithFixedReference(42, "beaver");
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> workflow.run(workdir, ImmutableList.of("HEAD")));
    assertThat(e)
        .hasMessageThat()
        .contains(
            "Not migrating ref HEAD, its fixed ref beaver did not match the expected fixed ref"
                + " capybara.");
  }

  @Test
  public void expectedFixedRefDoesMatch() throws Exception {
    options.workflowOptions.expectedFixedRef = "capybara";
    origin.addSimpleChangeWithFixedReference(42, "capybara");
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);

    workflow.run(workdir, ImmutableList.of("HEAD"));
    assertThat(destination.processed).isNotEmpty();
    assertThat(Iterables.getOnlyElement(destination.processed).getOriginRef())
        .isEqualTo(origin.resolve("HEAD"));
  }

  @Test
  public void expectedFixedRefHasNoEffect_changeHasNoFixedRefDefined() throws Exception {
    options.workflowOptions.expectedFixedRef = "capybara";
    origin.addSimpleChange(42); // no fixed ref defined, this should still migrate the change.
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);

    workflow.run(workdir, ImmutableList.of("HEAD"));
    assertThat(destination.processed).isNotEmpty();
    assertThat(Iterables.getOnlyElement(destination.processed).getOriginRef())
        .isEqualTo(origin.resolve("HEAD"));
  }

  @Test
  public void pinnedFixedRef() throws Exception {
    options.workflowOptions.pinnedFixedRef = "0";
    origin.addSimpleChangeWithFixedAndContextReference(
        /* timestamp= */ 1, /* contextRef= */ "ancestor", /* fixedReference= */ "0");
    origin.addSimpleChangeWithFixedAndContextReference(
        /* timestamp= */ 2, /* contextRef= */ "descendant", /* fixedReference= */ "1");
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);

    workflow.run(workdir, ImmutableList.of("HEAD"));
    assertThat(destination.processed).isNotEmpty();
    assertThat(Iterables.getOnlyElement(destination.processed).getOriginRef())
        .isEqualTo(origin.resolve("0"));
  }

  @Test
  public void pinnedFixedRef_ancestorIsSameAsDescendant() throws Exception {
    options.workflowOptions.pinnedFixedRef = "1";
    origin.addSimpleChangeWithFixedAndContextReference(
        /* timestamp= */ 1, /* contextRef= */ "ancestor", /* fixedReference= */ "0");
    origin.addSimpleChangeWithFixedAndContextReference(
        /* timestamp= */ 2, /* contextRef= */ "descendant", /* fixedReference= */ "1");
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);

    workflow.run(workdir, ImmutableList.of("HEAD"));
    assertThat(destination.processed).isNotEmpty();
    assertThat(Iterables.getOnlyElement(destination.processed).getOriginRef())
        .isEqualTo(origin.resolve("1"));
  }

  @Test
  public void pinnedFixedRef_notAncestor() throws Exception {
    options.workflowOptions.pinnedFixedRef = "1";
    origin.addSimpleChangeWithFixedAndContextReference(
        /* timestamp= */ 1, /* contextRef= */ "ancestor", /* fixedReference= */ "0");
    origin.addSimpleChangeWithFixedAndContextReference(
        /* timestamp= */ 2, /* contextRef= */ "descendant", /* fixedReference= */ "1");
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);

    ValidationException e =
        assertThrows(ValidationException.class, () -> workflow.run(workdir, ImmutableList.of("0")));
    assertThat(e).hasMessageThat().contains("Ref 1 is not an ancestor of ref 0");
  }

  @Test
  public void pinnedFixedRef_doesNotExist() throws Exception {
    options.workflowOptions.pinnedFixedRef = "99";
    origin.addSimpleChangeWithContextReference(0, "ref");
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);

    ValidationException e =
        assertThrows(ValidationException.class, () -> workflow.run(workdir, ImmutableList.of("0")));
    assertThat(e)
        .hasMessageThat()
        .contains("Could not enforce --pinned-fixed-ref. Cause: Cannot find any change for 99");
  }

  @Test
  public void contextReferenceAsLabel() throws Exception {
    origin.addSimpleChange(/* timestamp= */ 1);
    transformations = ImmutableList.of(
        "metadata.add_header('Import of ${" + COPYBARA_CONTEXT_REFERENCE_LABEL + "}\\n')",
        "metadata.expose_label('" + COPYBARA_CONTEXT_REFERENCE_LABEL + "')"
    );
    Workflow<?, ?> workflow = workflow();
    workflow.run(workdir, ImmutableList.of("HEAD"));
    ProcessedChange change = Iterables.getOnlyElement(destination.processed);
    assertThat(change.getChangesSummary()).isEqualTo(""
        + "Import of HEAD\n"
        + "\n"
        + "Project import generated by Copybara.\n"
        + "\n"
        + "COPYBARA_CONTEXT_REFERENCE=HEAD\n");
  }

  @Test
  public void userFlagAsLabel() throws Exception {
    origin.addSimpleChange(/* timestamp= */ 1);
    transformations = ImmutableList.of(
        "metadata.add_header('Import of ${FLAG_LABEL1}\\n')",
        "metadata.expose_label('FLAG_LABEL2')"
    );
    options.general.labels = ImmutableMap.of("label1", "foo", "label2", "bar");
    Workflow<?, ?> workflow = workflow();
    workflow.run(workdir, ImmutableList.of("HEAD"));
    ProcessedChange change = Iterables.getOnlyElement(destination.processed);
    assertThat(change.getChangesSummary()).isEqualTo(""
        + "Import of foo\n"
        + "\n"
        + "Project import generated by Copybara.\n"
        + "\n"
        + "FLAG_LABEL2=bar\n");
  }


  @Test
  public void configDetailsAsLabel() throws Exception {
    origin.addSimpleChange(/* timestamp= */ 1);
    transformations = ImmutableList.of(
        "metadata.add_header('Import of ${" + COPYBARA_CONFIG_PATH_LABEL + "}\\n')",
        "metadata.expose_label('" + COPYBARA_WORKFLOW_NAME_LABEL + "')"
    );
    Workflow<?, ?> workflow = workflow();
    workflow.run(workdir, ImmutableList.of("HEAD"));
    ProcessedChange change = Iterables.getOnlyElement(destination.processed);
    assertThat(change.getChangesSummary()).isEqualTo(""
        + "Import of copy.bara.sky\n"
        + "\n"
        + "Project import generated by Copybara.\n"
        + "\n"
        + "COPYBARA_WORKFLOW_NAME=default\n");
  }

  @Test
  public void squashReadsLatestAffectedChangeInRoot() throws Exception {
    origin.addSimpleChange(/* timestamp= */ 1);
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = workflow();
    workflow.run(workdir, ImmutableList.of("HEAD"));
    origin.addSimpleChange(/* timestamp= */ 2);
    DummyRevision expected = origin.resolve("HEAD");
    origin.addChange(
        /* timestamp= */ 3, Path.of("not important"), "message", /* matchesGlob= */ false);

    options.setForce(false);
    workflow = skylarkWorkflow("default", SQUASH);
    workflow.run(workdir, ImmutableList.of("HEAD"));
    ProcessedChange change = Iterables.getLast(destination.processed);
    assertThat(change.getOriginRef().asString()).isEqualTo(expected.asString());
  }

  @Test
  public void testDisableCheckout() throws Exception {
    transformations = ImmutableList.of();
    extraWorkflowFields = ImmutableList.of("checkout = False");
    Workflow<?, ?> workflow = workflow();
    DummyRevision head = origin.resolve("HEAD");
    workflow.run(workdir, ImmutableList.of("HEAD"));
    ProcessedChange change = Iterables.getLast(destination.processed);
    assertThat(change.getOriginRef()).isEqualTo(head);
    assertThatPath(workdir).containsNoMoreFiles();
  }

  @Test
  public void jjRepoNotCreatedWhenUnused() throws Exception {
    Workflow<?, ?> workflow = workflow();

    workflow.run(workdir, ImmutableList.of(HEAD));

    assertThat(Files.isDirectory(workdir.resolve("checkout"))).isTrue();
    assertThat(Files.exists(workdir.resolve("jj_repo"))).isFalse();
  }

  @Test
  public void jjRepoCreatedAndMemoizedWhenUsed() throws Exception {
    // Set jjBin to a non-existent path so JjOptions.createRepo() creates workdir/jj_repo and runs
    // JjRepository.init() without requiring the //devtools/jj/client:jj binary in workflow_test.
    options.jj.jjBin = "true";
    origin.singleFileChange(/* timestamp= */ 42, "one commit", "foo.txt", "1");
    SkylarkTestExecutor exec = skylark.withStaticModules(ImmutableSet.of(ThrowingCallable.class));
    Workflow<?, ?> workflow =
        (Workflow<?, ?>)
            exec.loadConfig(
                    """
                    def use_jj(ctx):
                      dynamic_test.use_jj_repo(ctx)

                    core.workflow(
                        name = 'default',
                        authoring = %s,
                        origin = testing.origin(),
                        destination = testing.destination(),
                        transformations = [use_jj, use_jj],
                    )
                    """
                        .formatted(authoring))
                .getMigration("default");

    workflow.run(workdir, ImmutableList.of(HEAD));

    assertThat(Files.isDirectory(workdir.resolve("jj_repo"))).isTrue();
    console()
        .assertThat()
        .onceInLog(MessageType.VERBOSE, "Initializing jj repository at .*/jj_repo");
  }

  @Test
  public void jjRepo_iterativeThreeRevisions_opensAndClosesThreeTimes() throws Exception {
    CountingJjOptions jjOptions = new CountingJjOptions(options.general);
    options.jj = jjOptions;
    options.workflowOptions.lastRevision = "0";
    origin
        .singleFileChange(0, "base", "foo.txt", "0")
        .singleFileChange(1, "one", "foo.txt", "1")
        .singleFileChange(2, "two", "foo.txt", "2")
        .singleFileChange(3, "three", "foo.txt", "3");
    SkylarkTestExecutor exec = skylark.withStaticModules(ImmutableSet.of(ThrowingCallable.class));
    Workflow<?, ?> workflow =
        (Workflow<?, ?>)
            exec.loadConfig(
                    """
                    def use_jj(ctx):
                      dynamic_test.use_jj_repo(ctx)

                    core.workflow(
                        name = 'default',
                        authoring = %s,
                        origin = testing.origin(),
                        destination = testing.destination(),
                        mode = 'ITERATIVE',
                        transformations = [use_jj, use_jj],
                    )
                    """
                        .formatted(authoring))
                .getMigration("default");

    workflow.run(workdir, ImmutableList.of("3"));

    assertThat(destination.processed).hasSize(3);
    assertThat(jjOptions.opens.get()).isEqualTo(3);
    assertThat(jjOptions.closes.get()).isEqualTo(3);
  }

  @Test
  public void jjRepo_nonJjConfig_opensZeroAndClosesZero() throws Exception {
    CountingJjOptions jjOptions = new CountingJjOptions(options.general);
    options.jj = jjOptions;
    options.workflowOptions.lastRevision = "0";
    origin
        .singleFileChange(0, "base", "foo.txt", "0")
        .singleFileChange(1, "one", "foo.txt", "1")
        .singleFileChange(2, "two", "foo.txt", "2");
    Workflow<?, ?> workflow =
        (Workflow<?, ?>)
            skylark
                .loadConfig(
                    """
                    core.workflow(
                        name = 'default',
                        authoring = %s,
                        origin = testing.origin(),
                        destination = testing.destination(),
                        mode = 'ITERATIVE',
                        transformations = [],
                    )
                    """
                        .formatted(authoring))
                .getMigration("default");

    workflow.run(workdir, ImmutableList.of("2"));

    assertThat(destination.processed).hasSize(2);
    assertThat(jjOptions.opens.get()).isEqualTo(0);
    assertThat(jjOptions.closes.get()).isEqualTo(0);
  }

  @Test
  public void jjRepo_closeFailure_failsBeforeDestinationWrite() throws Exception {
    CountingJjOptions jjOptions = new CountingJjOptions(options.general);
    jjOptions.closeException = new RepoException("close boom");
    options.jj = jjOptions;
    origin.singleFileChange(42, "one commit", "foo.txt", "1");
    SkylarkTestExecutor exec = skylark.withStaticModules(ImmutableSet.of(ThrowingCallable.class));
    Workflow<?, ?> workflow =
        (Workflow<?, ?>)
            exec.loadConfig(
                    """
                    def use_jj(ctx):
                      dynamic_test.use_jj_repo(ctx)

                    core.workflow(
                        name = 'default',
                        authoring = %s,
                        origin = testing.origin(),
                        destination = testing.destination(),
                        transformations = [use_jj],
                    )
                    """
                        .formatted(authoring))
                .getMigration("default");

    RepoException e =
        assertThrows(RepoException.class, () -> workflow.run(workdir, ImmutableList.of(HEAD)));
    assertThat(e).hasMessageThat().isEqualTo("close boom");
    assertThat(destination.processed).isEmpty();
    assertThat(jjOptions.opens.get()).isEqualTo(1);
    assertThat(jjOptions.closes.get()).isEqualTo(1);
  }

  @Test
  public void jjRepo_checkLastRevState_validationPassOpensItsOwnRepo() throws Exception {
    CountingJjOptions jjOptions = new CountingJjOptions(options.general);
    options.jj = jjOptions;
    options.workflowOptions.checkLastRevState = true;
    destination.failOnEmptyChange = true;
    origin
        .singleFileChange(0, "base", "foo.txt", "0")
        .singleFileChange(1, "one", "foo.txt", "1");
    String config =
        """
        def use_jj(ctx):
          dynamic_test.use_jj_repo(ctx)

        core.workflow(
            name = 'default',
            authoring = %s,
            origin = testing.origin(),
            destination = testing.destination(),
            mode = 'SQUASH',
            transformations = [use_jj],
        )
        """
            .formatted(authoring);
    SkylarkTestExecutor exec = skylark.withStaticModules(ImmutableSet.of(ThrowingCallable.class));
    // Forced, so the last-rev validation is skipped for the first migration.
    exec.loadConfig(config).getMigration("default").run(workdir, ImmutableList.of("1"));
    assertThat(jjOptions.opens.get()).isEqualTo(1);

    origin.singleFileChange(2, "two", "foo.txt", "2");
    options.setForce(false);
    options.setLastRevision("1");
    exec.loadConfig(config).getMigration("default").run(workdir, ImmutableList.of("2"));

    // The validation pass for revision 1 and the migration of revision 2 each open and close
    // their own repository.
    assertThat(destination.processed).hasSize(2);
    assertThat(jjOptions.opens.get()).isEqualTo(3);
    assertThat(jjOptions.closes.get()).isEqualTo(3);
  }

  @Test
  public void jjRepo_closeFailureAfterPrimaryException_suppressedAndPrimaryNotMasked()
      throws Exception {
    CountingJjOptions jjOptions = new CountingJjOptions(options.general);
    jjOptions.closeException = new RepoException("close boom");
    options.jj = jjOptions;
    origin.singleFileChange(42, "one commit", "foo.txt", "1");
    SkylarkTestExecutor exec = skylark.withStaticModules(ImmutableSet.of(ThrowingCallable.class));
    Workflow<?, ?> workflow =
        (Workflow<?, ?>)
            exec.loadConfig(
                    """
                    def use_jj_and_fail(ctx):
                      dynamic_test.use_jj_repo(ctx)
                      dynamic_test.throw_repo()

                    core.workflow(
                        name = 'default',
                        authoring = %s,
                        origin = testing.origin(),
                        destination = testing.destination(),
                        transformations = [use_jj_and_fail],
                    )
                    """
                        .formatted(authoring))
                .getMigration("default");

    RepoException e =
        assertThrows(RepoException.class, () -> workflow.run(workdir, ImmutableList.of(HEAD)));
    assertThat(e).hasMessageThat().contains("Oh noes");
    assertThat(e.getSuppressed()).hasLength(1);
    assertThat(e.getSuppressed()[0]).hasMessageThat().isEqualTo("close boom");
    assertThat(jjOptions.opens.get()).isEqualTo(1);
    assertThat(jjOptions.closes.get()).isEqualTo(1);
  }

  @Test
  public void jjRepo_passesWorkflowDestinationFilesAndType() throws Exception {
    CountingJjOptions jjOptions = new CountingJjOptions(options.general);
    options.jj = jjOptions;
    origin.singleFileChange(/* timestamp= */ 42, "one commit", "foo/bar.txt", "1");
    SkylarkTestExecutor exec = skylark.withStaticModules(ImmutableSet.of(ThrowingCallable.class));
    Workflow<?, ?> workflow =
        (Workflow<?, ?>)
            exec.loadConfig(
                    """
                    def use_jj(ctx):
                      dynamic_test.use_jj_repo(ctx)

                    core.workflow(
                        name = 'default',
                        authoring = %s,
                        origin = testing.origin(),
                        destination = testing.destination(),
                        destination_files = glob(['foo/**']),
                        transformations = [use_jj],
                    )
                    """
                        .formatted(authoring))
                .getMigration("default");

    workflow.run(workdir, ImmutableList.of(HEAD));

    assertThat(jjOptions.opens.get()).isEqualTo(1);
    assertThat(jjOptions.lastDestinationFiles)
        .isEqualTo(Glob.createGlob(ImmutableList.of("foo/**")));
    assertThat(jjOptions.lastDestinationType).isEqualTo(destination.getType());
  }

  @Test
  public void testEmptyDescriptionForFolderDestination() throws Exception {
    origin.singleFileChange(/*timestamp=*/44, "commit 1", "bar.txt", "1");
    options
        .setWorkdirToRealTempDir()
        .setHomeDir(StandardSystemProperty.USER_HOME.value());
    new SkylarkTestExecutor(options)
        .loadConfig(
            """
            core.workflow(
                name = 'foo',
                origin = testing.origin(),
                destination = folder.destination(),
                authoring = %s,
                transformations = [metadata.replace_message(''),],
            )
            """
                .formatted(authoring))
        .getMigration("foo")
        .run(workdir, ImmutableList.of());
  }

  @Test
  public void testTestWorkflowWithDiffInOrigin() throws Exception {
    GitRepository remote = GitRepository.newBareRepo(
        Files.createTempDirectory("gitdir"), getGitEnv(), /*verbose=*/true,
        DEFAULT_TIMEOUT, /*noVerify=*/ false).withWorkTree(workdir);
    remote.init();
    String primaryBranch = remote.getPrimaryBranch();

    Files.write(workdir.resolve("foo.txt"), new byte[]{});
    remote.add().files("foo.txt").run();
    remote.simpleCommand("commit", "foo.txt", "-m", "message_a");
    GitRevision lastRev = remote.resolveReference(primaryBranch);

    Files.writeString(workdir.resolve("bar.txt"), "change content");
    remote.add().files("bar.txt").run();
    remote.simpleCommand("commit", "bar.txt", "-m", "message_s");

    TestingConsole testingConsole = new TestingConsole().respondYes();
    options.workflowOptions.lastRevision = lastRev.getHash();
    options
        .setWorkdirToRealTempDir()
        .setConsole(testingConsole)
        .setHomeDir(StandardSystemProperty.USER_HOME.value());

    Workflow<?, ?> workflow =
        (Workflow<?, ?>)
            new SkylarkTestExecutor(options)
                .loadConfig(
                    """
                    core.workflow(
                        name = 'foo',
                        origin = git.origin(url='%s',
                                            ref = '%s'
                        ),
                        destination = folder.destination(),
                        mode = 'ITERATIVE',
                        authoring = %s,
                        transformations = [metadata.replace_message(''),],
                    )
                    """
                        .formatted(remote.getGitDir(), primaryBranch, authoring))
                .getMigration("foo");
    workflow.getWorkflowOptions().diffInOrigin = true;
    workflow.run(workdir, ImmutableList.of(primaryBranch));
    testingConsole.assertThat()
        .onceInLog(MessageType.WARNING, "Change 1 of 1 \\(.*\\)\\: Continue to migrate with '"
            + workflow.getMode() + "'" + " to " + workflow.getDestination().getType() + "\\?");
  }

  @Test
  public void testTestWorkflowWithDiffInOriginAndRespondNo() throws Exception {
    GitRepository remote = GitRepository.newBareRepo(
        Files.createTempDirectory("gitdir"), getGitEnv(), /*verbose=*/true,
        DEFAULT_TIMEOUT, /*noVerify=*/ false).withWorkTree(workdir);
    remote.init();
    String primaryBranch = remote.getPrimaryBranch();

    Files.write(workdir.resolve("foo.txt"), new byte[]{});
    remote.add().files("foo.txt").run();
    remote.simpleCommand("commit", "foo.txt", "-m", "message_a");
    GitRevision lastRev = remote.resolveReference(primaryBranch);

    Files.writeString(workdir.resolve("bar.txt"), "change content");
    remote.add().files("bar.txt").run();
    remote.simpleCommand("commit", "bar.txt", "-m", "message_s");

    TestingConsole testingConsole = new TestingConsole().respondNo();
    options.workflowOptions.lastRevision = lastRev.getHash();
    options
        .setWorkdirToRealTempDir()
        .setConsole(testingConsole)
        .setHomeDir(StandardSystemProperty.USER_HOME.value());

    Workflow<?, ?> workflow =
        (Workflow<?, ?>)
            new SkylarkTestExecutor(options)
                .loadConfig(
                    """
                    core.workflow(
                        name = 'foo',
                        origin = git.origin(url='%s'),
                        destination = folder.destination(),
                        mode = 'ITERATIVE',
                        authoring = %s,
                        transformations = [metadata.replace_message(''),],
                    )
                    """
                        .formatted(remote.getGitDir(), authoring))
                .getMigration("foo");
    workflow.getWorkflowOptions().diffInOrigin = true;
    ChangeRejectedException e =
        assertThrows(ChangeRejectedException.class,
            () -> workflow.run(workdir, ImmutableList.of(primaryBranch)));
    assertThat(e)
        .hasMessageThat()
        .contains("User aborted execution: did not confirm diff in origin changes.");
  }

  @Test
  public void iterativeWorkflowTestRecordContextReference() throws Exception {
    for (int timestamp = 0; timestamp < 10; timestamp++) {
      origin.addSimpleChange(timestamp);
    }
    Workflow<?, ?> workflow = iterativeWorkflow("0");

    // First change is migrated without context reference. Then we run again with
    // context ("HEAD").
    workflow.run(workdir, ImmutableList.of("1"));
    workflow = iterativeWorkflow(/*previousRef=*/ null);
    workflow.run(workdir, ImmutableList.of("HEAD"));
    for (ProcessedChange change : destination.processed) {
      assertThat(change.getRequestedRevision().contextReference())
          .isEqualTo(change.getOriginRef().asString().equals("1") ? null : "HEAD");
    }
  }

  @Test
  public void iterativeWorkflowWithSameOriginContext() throws Exception {
    for (int timestamp = 0; timestamp < 10; timestamp++) {
      origin.addSimpleChangeWithContextReference(timestamp, "HEAD");
    }
    Workflow<?, ?> workflow = iterativeWorkflow("0");

    // First change is migrated without context reference. Then we run again with
    // context ("HEAD").
    workflow.run(workdir, ImmutableList.of("1"));
    workflow = iterativeWorkflow(/*previousRef=*/ null);
    workflow.run(workdir, ImmutableList.of("HEAD"));
    Set<String> identities = new HashSet<>();
    for (ProcessedChange change : destination.processed) {
      identities.add(change.getChangeIdentity());
    }
    // All change identities are different
    assertThat(identities).hasSize(destination.processed.size());
  }

  @Test
  public void iterativeWorkflowPublishesEvents() throws Exception {
    for (int timestamp = 0; timestamp < 10; timestamp++) {
      origin.addSimpleChange(timestamp);
    }

    Workflow<?, ?> workflow = iterativeWorkflow("0");
    workflow.run(workdir, ImmutableList.of("HEAD"));

    assertThat(eventMonitor.changeMigrationStartedEventCount()).isEqualTo(9);
    assertThat(eventMonitor.changeMigrationFinishedEventCount()).isEqualTo(9);
  }

  @Test
  public void iterativeWorkflowTestRecordMigrationKey() throws Exception {
    for (int timestamp = 0; timestamp < 10; timestamp++) {
      origin.addSimpleChange(timestamp);
    }
    String name = "notDefaultWorkflow";
    Workflow<?, ?> workflow = iterativeWorkflow(name, "0");
    workflow.run(workdir, ImmutableList.of("1"));
    workflow = iterativeWorkflow(name, null);
    workflow.run(workdir, ImmutableList.of("HEAD"));

    for (ProcessedChange change : destination.processed) {
      assertThat(change.getWorkflowName()).isEqualTo(name);
    }
  }

  @Test
  public void changeRequestWorkflowTestRecordContextReference() throws Exception {
    origin
        .addSimpleChange(0, "One Change\n" + destination.getLabelNameWhenOrigin() + "=42")
        .addSimpleChange(1, "Second Change");

    Workflow<?, ?> workflow = changeRequestWorkflow(null);
    workflow.run(workdir, ImmutableList.of("HEAD"));
    ProcessedChange change = destination.processed.get(0);

    assertThat(change.getBaseline()).isEqualTo("42");
    assertThat(change.getRequestedRevision().contextReference()).isEqualTo("HEAD");
  }

  @Test
  public void changeRequestWorkflowPublishesEvents() throws Exception {
    origin
        .addSimpleChange(0, "One Change\n" + destination.getLabelNameWhenOrigin() + "=42")
        .addSimpleChange(1, "Second Change");

    Workflow<?, ?> workflow = changeRequestWorkflow(null);
    workflow.run(workdir, ImmutableList.of("HEAD"));

    assertThat(eventMonitor.changeMigrationStartedEventCount()).isEqualTo(1);
    assertThat(eventMonitor.changeMigrationFinishedEventCount()).isEqualTo(1);
  }

  @Test
  public void iterativeWorkflowTest_defaultAuthoring() throws Exception {
    for (int timestamp = 0; timestamp < 61; timestamp++) {
      origin.addSimpleChange(timestamp);
    }
    Workflow<?, ?> workflow = iterativeWorkflow(/*previousRef=*/ "42");

    workflow.run(workdir, ImmutableList.of("50"));
    assertThat(destination.processed).hasSize(8);
    int nextChange = 43;
    for (ProcessedChange change : destination.processed) {
      assertThat(change.getChangesSummary()).isEqualTo(nextChange + " change");
      String asString = Integer.toString(nextChange);
      assertThat(change.getOriginRef().asString()).isEqualTo(asString);
      assertThat(change.numFiles()).isEqualTo(1);
      assertThat(change.getContent("file.txt")).isEqualTo(PREFIX + asString);
      assertThat(change.getAuthor()).isEqualTo(DEFAULT_AUTHOR);
      nextChange++;
    }

    workflow = iterativeWorkflow(null);
    workflow.run(workdir, ImmutableList.of("60"));
    assertThat(destination.processed).hasSize(18);
  }

  @Test
  @SuppressWarnings("AssertThrowsMinimizer")
  public void testIterativeModeWithLimit() throws Exception {
    for (int timestamp = 0; timestamp < 51; timestamp++) {
      origin.addSimpleChange(timestamp);
    }
    // First change so that iterative can find last imported revisions
    iterativeWorkflow(/*previousRef=*/"40").run(workdir, ImmutableList.of("41"));
    options.workflowOptions.iterativeLimitChanges = 1;
    int numClsBefore = destination.processed.size();
    for (int i = 42; i <= 50; i++) {
      iterativeWorkflow(/*previousRef=*/null).run(workdir, ImmutableList.of("50"));
      assertThat(destination.processed).hasSize(numClsBefore + 1);
      numClsBefore++;
      assertThat(Iterables.getLast(destination.processed).getChangesSummary())
          .isEqualTo(i + " change");
    }

    // Check that we don't import anything else after we have migrated all pending changes.
    assertThrows(
        EmptyChangeException.class,
        () -> iterativeWorkflow(/*previousRef=*/ null).run(workdir, ImmutableList.of()));
  }

  @Test
  public void testIterativeModeProducesNoop() throws Exception {
    assertThat(checkIterativeModeWithError(new EmptyChangeException("This was an empty change!")))
        .hasMessageThat()
        .isEqualTo("Iterative workflow produced no changes in the destination for resolved ref: 3");
    console()
        .assertThat()
        .onceInLog(
            MessageType.WARNING, "Migration of origin revision '2' resulted in an empty change.*")
        .onceInLog(
            MessageType.WARNING, "Migration of origin revision '3' resulted in an empty change.*");
  }

  @Test
  public void testIterativeValidationException() throws Exception {
    assertThat(checkIterativeModeWithError(new ValidationException("Your change is wrong!")))
        .hasMessageThat()
        .isEqualTo("Your change is wrong!");
    console()
        .assertThat()
        .onceInLog(
            MessageType.ERROR,
            "Migration of origin revision '2' failed with error: Your change is wrong.*");
  }

  @Test
  public void testIterativeRepoException() throws Exception {
    assertThat(checkIterativeModeWithError(new RepoException("Your change is wrong!")))
        .hasMessageThat()
        .isEqualTo("Your change is wrong!");
    console()
        .assertThat()
        .onceInLog(
            MessageType.ERROR,
            "Migration of origin revision '2' failed with error: Your change is wrong.*");
  }

  // Safe cast of unchecked exception types for parameterized exception helper.
  @SuppressWarnings("unchecked")
  private <T extends Exception> T checkIterativeModeWithError(T exception)
      throws IOException, ValidationException {
    for (int timestamp = 0; timestamp < 10; timestamp++) {
      origin.addSimpleChange(timestamp);
    }
    // Override destination with one that always throws EmptyChangeException.
    options.testingOptions.destination =
        new RecordsProcessCallDestination() {
          @Override
          public Writer<Revision> newWriter(WriterContext writerContext) {
            return new WriterImpl(writerContext.isDryRun()) {
              @Override
              public ImmutableList<DestinationEffect> write(
                  TransformResult transformResult, Glob destinationFiles, Console console)
                  throws ValidationException, RepoException {
                assertThat(exception).isNotNull();
                throwIfInstanceOf(exception, ValidationException.class);
                throwIfInstanceOf(exception, RepoException.class);
                throwIfUnchecked(exception);
                throw new RuntimeException(exception);
              }
            };
          }
        };
    Workflow<?, ?> workflow = iterativeWorkflow(/*previousRef=*/"1");

    try {
      workflow.run(workdir, ImmutableList.of("3"));
      fail();
    } catch (Exception expected) {
      assertThat(expected).isInstanceOf(expected.getClass());
      return (T) expected;
    }
    return exception;
  }

  @Test
  public void iterativeWorkflowTest_allowlistAuthoring() throws Exception {
    origin
        .addSimpleChange(0)
        .setAuthor(ORIGINAL_AUTHOR)
        .addSimpleChange(1)
        .setAuthor(NOT_ALLOWED_ORIGINAL_AUTHOR)
        .addSimpleChange(2);

    allowAuthoring();

    Workflow<?, ?> workflow = iterativeWorkflow("0");

    workflow.run(workdir, ImmutableList.of(HEAD));
    assertThat(destination.processed).hasSize(2);

    assertThat(destination.processed.get(0).getAuthor()).isEqualTo(ORIGINAL_AUTHOR);
    assertThat(destination.processed.get(1).getAuthor()).isEqualTo(DEFAULT_AUTHOR);
  }

  @Test
  public void testDefaultAuthorFlag() throws Exception {
    origin
        .addSimpleChange(0)
        .setAuthor(ORIGINAL_AUTHOR)
        .addSimpleChange(1)
        .setAuthor(NOT_ALLOWED_ORIGINAL_AUTHOR)
        .addSimpleChange(2);

    options.workflowOptions.defaultAuthor = "From Flag <fromflag@google.com>";
    allowAuthoring();

    Workflow<?, ?> workflow = iterativeWorkflow("0");

    workflow.run(workdir, ImmutableList.of(HEAD));
    assertThat(destination.processed).hasSize(2);

    assertThat(destination.processed.get(0).getAuthor()).isEqualTo(ORIGINAL_AUTHOR);
    assertThat(destination.processed.get(1).getAuthor()).isEqualTo(
        AuthorParser.parse("From Flag <fromflag@google.com>"));
  }

  @Test
  public void testDescription() throws Exception {
    extraWorkflowFields = ImmutableList.of("description = \"Do foo with bar\"");
    assertThat(workflow().getDescription()).isEqualTo("Do foo with bar");
  }

  @Test
  public void testForcedChangeMessageAndAuthorFlags_squash() throws Exception {
    options.workflowOptions.forcedChangeMessage = FORCED_MESSAGE;
    options.workflowOptions.forcedAuthor = FORCED_AUTHOR;
    origin.addSimpleChange(/* timestamp= */ 1);
    options.workflowOptions.lastRevision = resolveHead();
    origin.addSimpleChange(/* timestamp= */ 2);
    origin.addSimpleChange(/* timestamp= */ 3);

    Workflow<?, ?> workflow = workflow();

    workflow.run(workdir, ImmutableList.of(HEAD));
    assertThat(destination.processed).hasSize(1);
    ProcessedChange change = Iterables.getOnlyElement(destination.processed);
    assertThat(change.getChangesSummary()).isEqualTo(FORCED_MESSAGE);
    assertThat(change.getAuthor()).isEqualTo(FORCED_AUTHOR);
  }

  @Test
  public void testSquashCustomLabel() throws Exception {
    origin.addSimpleChange(/* timestamp= */ 0);
    origin.addSimpleChange(/* timestamp= */ 1);
    options.workflowOptions.lastRevision = resolveHead();
    origin.addSimpleChange(/* timestamp= */ 2);
    origin.addSimpleChange(/* timestamp= */ 3);

    extraWorkflowFields = ImmutableList.of("custom_rev_id = \"CUSTOM_REV_ID\"");

    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);

    workflow.run(workdir, ImmutableList.of(HEAD));
    assertThat(destination.processed).hasSize(1);
    ProcessedChange change = Iterables.getOnlyElement(destination.processed);
    assertThat(change.getRevIdLabel()).isEqualTo("CUSTOM_REV_ID");
    assertThat(change.getOriginRef().asString()).isEqualTo("3");

    options.workflowOptions.lastRevision = null;

    workflow = skylarkWorkflow("default", SQUASH);

    assertThat(
        Iterables.getOnlyElement(
            workflow.getInfo().migrationReferences()).getLastMigrated().asString())
        .isEqualTo("3");
    assertThat(
        Iterables.getOnlyElement(
                workflow.getInfo().migrationReferences()).getLastMigratedChange().
            getRevision().asString())
        .isEqualTo("3");
    origin.addSimpleChange(/* timestamp= */ 4);
    origin.addSimpleChange(/* timestamp= */ 5);

    workflow.run(workdir, ImmutableList.of(HEAD));
    ProcessedChange last = Iterables.getLast(destination.processed);
    assertThat(last.getOriginChanges()).hasSize(2);
    assertThat(last.getOriginChanges().get(0).getRevision().asString()).isEqualTo("5");
    assertThat(last.getOriginChanges().get(1).getRevision().asString()).isEqualTo("4");
  }

  @Test
  public void testForcedChangeMessageAndAuthorFlags_iterative() throws Exception {
    origin
        .addSimpleChange(0)
        .addSimpleChange(1)
        .addSimpleChange(2);

    options.workflowOptions.forcedChangeMessage = FORCED_MESSAGE;
    options.workflowOptions.forcedAuthor = FORCED_AUTHOR;
    allowAuthoring();

    Workflow<?, ?> workflow = iterativeWorkflow("0");

    workflow.run(workdir, ImmutableList.of(HEAD));
    assertThat(destination.processed).hasSize(2);

    assertThat(destination.processed.get(0).getChangesSummary()).isEqualTo(FORCED_MESSAGE);
    assertThat(destination.processed.get(0).getAuthor()).isEqualTo(FORCED_AUTHOR);
    assertThat(destination.processed.get(1).getChangesSummary()).isEqualTo(FORCED_MESSAGE);
    assertThat(destination.processed.get(1).getAuthor()).isEqualTo(FORCED_AUTHOR);
  }

  @Test
  public void testForcedChangeMessageAndAuthorFlags_changeRequest() throws Exception {
    origin
        .addSimpleChange(0, "One Change\n" + destination.getLabelNameWhenOrigin() + "=42")
        .addSimpleChange(1, "Second Change");

    options.workflowOptions.forcedChangeMessage = FORCED_MESSAGE;
    options.workflowOptions.forcedAuthor = FORCED_AUTHOR;

    Workflow<?, ?> workflow = changeRequestWorkflow("0");
    workflow.run(workdir, ImmutableList.of("1"));
    assertThat(destination.processed).hasSize(1);

    assertThat(destination.processed.get(0).getChangesSummary()).isEqualTo(FORCED_MESSAGE);
    assertThat(destination.processed.get(0).getAuthor()).isEqualTo(FORCED_AUTHOR);
  }

  private void allowAuthoring() {
    authoring = ""
        + "authoring.allowed(\n"
        + "   default = '" + DEFAULT_AUTHOR + "',\n"
        + "   allowlist = ['" + ORIGINAL_AUTHOR.getEmail() + "'],\n"
        + ")";
  }

  @Test
  public void iterativeWorkflowTest_passThruAuthoring() throws Exception {
    origin
        .addSimpleChange(0)
        .setAuthor(ORIGINAL_AUTHOR)
        .addSimpleChange(1)
        .setAuthor(NOT_ALLOWED_ORIGINAL_AUTHOR)
        .addSimpleChange(2);

    passThruAuthoring();

    iterativeWorkflow("0").run(workdir, ImmutableList.of(HEAD));

    assertThat(destination.processed).hasSize(2);

    assertThat(destination.processed.get(0).getAuthor()).isEqualTo(ORIGINAL_AUTHOR);
    assertThat(destination.processed.get(1).getAuthor()).isEqualTo(NOT_ALLOWED_ORIGINAL_AUTHOR);
  }

  private void passThruAuthoring() {
    authoring = "authoring.pass_thru('" + DEFAULT_AUTHOR + "')";
  }

  @Test
  public void iterativeWorkflowConfirmationHandlingTest() throws Exception {
    for (int timestamp = 0; timestamp < 10; timestamp++) {
      origin.addSimpleChange(timestamp);
    }

    console()
        .respondYes()
        .respondNo();
    RecordsProcessCallDestination programmableDestination = new RecordsProcessCallDestination(
        ImmutableList.of(
            ImmutableList.of(), ImmutableList.of("some error"), ImmutableList.of("Another error")
        )
    );

    options.testingOptions.destination = programmableDestination;

    Workflow<?, ?> workflow = iterativeWorkflow(/*previousRef=*/"2");

    ChangeRejectedException expected =
        assertThrows(
            ChangeRejectedException.class, () -> workflow.run(workdir, ImmutableList.of("9")));
    assertThat(expected)
        .hasMessageThat()
        .contains("Iterative workflow aborted by user after: Change 3 of 7 (5)");
    assertThat(programmableDestination.processed).hasSize(3);
  }

  @Test
  public void iterativeWorkflowNoPreviousRef() throws Exception {
    origin.addSimpleChange(/* timestamp= */ 1);
    Workflow<?, ?> workflow = iterativeWorkflow(/*previousRef=*/null);
    CannotResolveRevisionException thrown =
        assertThrows(
            CannotResolveRevisionException.class,
            () -> workflow.run(workdir, ImmutableList.of("0")));
    assertThat(thrown)
        .hasMessageThat()
        .contains("Previous revision label DummyOrigin-RevId could not be found");
  }

  @Test
  public void iterativeWorkflowEmptyChanges() throws Exception {
    origin.addSimpleChange(/* timestamp= */ 1);
    Workflow<?, ?> workflow = iterativeWorkflow(/*previousRef=*/"0");
    EmptyChangeException thrown =
        assertThrows(
            EmptyChangeException.class, () -> workflow.run(workdir, ImmutableList.of("0")));
    assertThat(thrown).hasMessageThat().contains("No new changes to import for resolved ref: 0");
  }

  @Test
  public void iterativeSkipCommits() throws Exception {
    origin.singleFileChange(0, "one", "file.txt", "a");
    origin.singleFileChange(1, "two", "file.txt", "b");
    origin.singleFileChange(2, "three", "file.txt", "b");
    origin.singleFileChange(3, "four", "file.txt", "c");
    transformations = ImmutableList.of();
    destination.failOnEmptyChange = true;
    Workflow<?, ?> workflow = iterativeWorkflow(/*previousRef=*/"0");
    workflow.run(workdir, ImmutableList.of("3"));
    assertThat(destination.processed.get(1).getContent("file.txt")).isEqualTo("c");
  }

  @Test
  public void iterativeOnlyRunForMatchingOriginFiles() throws Exception {
    checkItereativeOnlyRUnForMatchingOriginFiles("one", "three");
  }

  @Test
  public void iterativeOnlyRunForMatchingOriginFiles_importNoopFlag() throws Exception {
    options.workflowOptions.migrateNoopChanges = true;
    checkItereativeOnlyRUnForMatchingOriginFiles("one", "two", "three", "four");
  }

  @Test
  public void iterativeOnlyRunForMatchingOriginFiles_importNoopField() throws Exception {
    migrateNoopChangesField = true;
    checkItereativeOnlyRUnForMatchingOriginFiles("one", "two", "three", "four");
  }

  private void checkItereativeOnlyRUnForMatchingOriginFiles(String... changes)
      throws IOException, ValidationException, RepoException {
    origin.singleFileChange(0, "base", "file.txt", "a");
    origin.singleFileChange(1, "one", "file.txt", "b");
    origin.singleFileChange(2, "two", "excluded/two", "b");
    origin.singleFileChange(3, "three", "copy.bara.sky", "");
    origin.singleFileChange(4, "four", "copy.bara.sky", "");
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = iterativeWorkflow(/*previousRef=*/"0");
    workflow.run(workdir, ImmutableList.of(HEAD));

    assertThat(destination.processed).hasSize(changes.length);
    for (int i = 0; i < changes.length; i++) {
      assertThat(destination.processed.get(i).getChangesSummary()).contains(changes[i]);
    }
  }

  @Test
  public void iterativeWithGroup() throws Exception {
    transformations = ImmutableList.of();
    origin.singleFileChange(0, "base1", "file.txt", "a");
    origin.singleFileChange(1, "base2", "file.txt", "b");
    iterativeWorkflow(/*previousRef=*/"0").run(workdir, ImmutableList.of("1"));
    origin.singleFileChange(2, "pending1", "file.txt", "c");
    origin.addRevisionToGroup(origin.resolve("HEAD"), "pending1");
    origin.singleFileChange(3, "pending2", "file.txt", "d");
    origin.addRevisionToGroup(origin.resolve("HEAD"), "pending1");
    origin.singleFileChange(4, "other_pending", "file.txt", "f");
    origin.addRevisionToGroup(origin.resolve("HEAD"), "pending2");
    origin.singleFileChange(5, "pending3", "file.txt", "e");
    origin.addRevisionToGroup(origin.resolve("HEAD"), "pending1");
    iterativeWorkflow(/*previousRef=*/null).run(workdir, ImmutableList.of("3"));

    assertThat(Lists.transform(destination.processed, input -> input.getOriginRef().asString()))
        .containsExactly("1", "2", "3")
        .inOrder();

    // Mark last two changes as pending.
    destination.processed.get(1).pending = true;
    destination.processed.get(2).pending = true;

    iterativeWorkflow(/*previousRef=*/null).run(workdir, ImmutableList.of("5"));

    // We migrate everything from pending1
    assertThat(Lists.transform(destination.processed, input -> input.getOriginRef().asString()))
        .containsExactly("1", "2", "3", "2", "3", "5")
        .inOrder();
  }

  @Test
  public void testSquashFlagOverridesIterative() throws Exception {
    origin.singleFileChange(0, "base", "file.txt", "a");
    origin.singleFileChange(1, "one", "file.txt", "b");
    origin.singleFileChange(2, "two", "excluded/two", "b");
    origin.singleFileChange(3, "three", "copy.bara.sky", "");
    origin.singleFileChange(4, "four", "copy.bara.sky", "");
    transformations = ImmutableList.of();

    // Run with --squash
    options.general.squash = true;
    Workflow<?, ?> workflow = iterativeWorkflow(/*previousRef=*/"0");
    workflow.run(workdir, ImmutableList.of("2"));
    assertThat(destination.processed).hasSize(1);
    ProcessedChange change = Iterables.getOnlyElement(destination.processed);
    assertThat(change.getChangesSummary()).contains("Project import generated by Copybara.\n");

    // Regular run afterwards
    workflow = iterativeWorkflow(/*previousRef=*/ null);
    options.general.squash = false;
    workflow.run(workdir, ImmutableList.of(HEAD));
    assertThat(destination.processed).hasSize(2);
  }

  @Test
  public void changeRequestWithGroup() throws Exception {
    transformations = ImmutableList.of("metadata.squash_notes()");
    origin.singleFileChange(0, "base1", "file.txt", "a");
    origin.singleFileChange(1, "base2\n\n" + destination.getLabelNameWhenOrigin() + ": 1\n",
        "file.txt", "b");
    origin.singleFileChange(2, "pending1", "file.txt", "c");
    origin.addRevisionToGroup(origin.resolve("HEAD"), "pending1");
    skylarkWorkflow("default", CHANGE_REQUEST).run(workdir, ImmutableList.of("2"));
    origin.singleFileChange(3, "base3\n\n" + destination.getLabelNameWhenOrigin() + ": 3\n",
        "file.txt", "d");

    assertThat(destination.processed).hasSize(1);
    assertThat(destination.processed.get(0).getBaseline()).isEqualTo("1");

    origin.singleFileChange(4, "pending2", "file.txt", "c");
    origin.addRevisionToGroup(origin.resolve("HEAD"), "pending1");
    skylarkWorkflow("default", CHANGE_REQUEST).run(workdir, ImmutableList.of("4"));

    assertThat(destination.processed).hasSize(2);
    assertThat(destination.processed.get(1).getBaseline()).isEqualTo("3");
  }

  @Test
  public void squashWithGroup() throws Exception {
    transformations = ImmutableList.of("metadata.squash_notes()");
    origin.singleFileChange(0, "base1", "file.txt", "a");
    origin.singleFileChange(1, "base2", "file.txt", "b");
    options.workflowOptions.lastRevision = "0";
    skylarkWorkflow("default", SQUASH).run(workdir, ImmutableList.of("1"));
    origin.singleFileChange(2, "pending1", "file.txt", "c");
    origin.addRevisionToGroup(origin.resolve("HEAD"), "pending1");
    origin.singleFileChange(3, "pending2", "file.txt", "d");
    origin.addRevisionToGroup(origin.resolve("HEAD"), "pending1");
    origin.singleFileChange(4, "other_pending", "file.txt", "f");
    origin.addRevisionToGroup(origin.resolve("HEAD"), "pending2");
    origin.singleFileChange(5, "pending3", "file.txt", "e");
    origin.addRevisionToGroup(origin.resolve("HEAD"), "pending1");
    options.workflowOptions.lastRevision = null;
    skylarkWorkflow("default", SQUASH).run(workdir, ImmutableList.of("3"));

    assertThat(Iterables.getLast(destination.processed).getChangesSummary())
        .isEqualTo(
            """
            Copybara import of the project:

              - 3 pending2 by Copybara <no-reply@google.com>
              - 2 pending1 by Copybara <no-reply@google.com>
            """);
    assertThat(Lists.transform(destination.processed, input -> input.getOriginRef().asString()))
        .containsExactly("1", "3")
        .inOrder();

    // Mark last change as pending.
    Iterables.getLast(destination.processed).pending = true;

    skylarkWorkflow("default", SQUASH).run(workdir, ImmutableList.of("5"));

    assertThat(Iterables.getLast(destination.processed).getChangesSummary())
        .isEqualTo(
            """
            Copybara import of the project:

              - 5 pending3 by Copybara <no-reply@google.com>
              - 3 pending2 by Copybara <no-reply@google.com>
              - 2 pending1 by Copybara <no-reply@google.com>
            """);
    // We migrate everything from pending1
    assertThat(Lists.transform(destination.processed, input -> input.getOriginRef().asString()))
        .containsExactly("1", "3", "5")
        .inOrder();
  }

  @Test
  public void emptyTransformList() throws Exception {
    origin.addSimpleChange(/* timestamp= */ 1);
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = workflow();
    workflow.run(workdir, ImmutableList.of("0"));
    ProcessedChange change = Iterables.getOnlyElement(destination.processed);
    assertThat(change.getContent("file.txt")).isEqualTo("0");
  }

  @Test
  public void processIsCalledWithCurrentTimeIfTimestampNotInOrigin() throws Exception {
    Workflow<?, ?> workflow = workflow();
    workflow.run(workdir, ImmutableList.of(HEAD));

    ZonedDateTime timestamp = destination.processed.get(0).getTimestamp();
    assertThat(timestamp.toInstant()).isEqualTo(Instant.ofEpochSecond(42));
  }

  @Test
  public void processIsCalledWithCorrectWorkdir() throws Exception {
    Workflow<?, ?> workflow = workflow();
    String head = resolveHead();
    workflow.run(workdir, ImmutableList.of(HEAD));
    assertThat(Files.readAllLines(workdir.resolve("checkout/file.txt"), UTF_8))
        .contains(PREFIX + head);
  }

  @Test
  public void sendsOriginTimestampToDest() throws Exception {
    Workflow<?, ?> workflow = workflow();
    origin.addSimpleChange(/* timestamp= */ 42918273);
    workflow.run(workdir, ImmutableList.of(HEAD));
    assertThat(destination.processed).hasSize(1);
    assertThat(destination.processed.get(0).getTimestamp().toInstant())
        .isEqualTo(Instant.ofEpochSecond(42918273));
  }

  @Test
  public void usesDefaultAuthorForSquash() throws Exception {
    // Squash always sets the default author for the commit but not in the release notes
    origin.addSimpleChange(/* timestamp= */ 1);
    options.workflowOptions.lastRevision = resolveHead();
    origin.addSimpleChange(/* timestamp= */ 2);
    origin.addSimpleChange(/* timestamp= */ 3);
    includeReleaseNotes = true;

    Workflow<?, ?> workflow = workflow();

    workflow.run(workdir, ImmutableList.of(HEAD));
    assertThat(destination.processed).hasSize(1);
    ProcessedChange change = Iterables.getOnlyElement(destination.processed);
    assertThat(change.getChangesSummary()).contains(DEFAULT_AUTHOR.toString());
    assertThat(change.getAuthor()).isEqualTo(DEFAULT_AUTHOR);
  }

  @Test
  public void migrationIdentityConstant() throws Exception {
    // Squash always sets the default author for the commit but not in the release notes
    origin.addSimpleChange(/* timestamp= */ 1);
    String before = workflow().getMigrationIdentity(origin.resolve(HEAD), transformWork);
    origin.addSimpleChange(/* timestamp= */ 2);
    origin.addSimpleChange(/* timestamp= */ 3);
    String after = workflow().getMigrationIdentity(origin.resolve(HEAD), transformWork);

    // If we use 'HEAD' as reference it is constant
    assertThat(before).isEqualTo(after);

    String nonConstant = workflow().getMigrationIdentity(origin.resolve("3"), transformWork);

    // But if we use direct reference (3 instead of 'HEAD') it changes since we cannot
    // find the context reference.
    assertThat(after).isNotEqualTo(nonConstant);
  }

  @Test
  public void migrationIdentityWithUser() throws Exception {
    // Squash always sets the default author for the commit but not in the release notes
    origin.addSimpleChange(/* timestamp= */ 1);
    String withUser = workflow().getMigrationIdentity(origin.resolve(HEAD), transformWork);

    options.workflowOptions.workflowIdentityUser = StandardSystemProperty.USER_NAME.value();

    assertThat(withUser).isEqualTo(workflow().getMigrationIdentity(origin.resolve(HEAD),
        transformWork));

    options.workflowOptions.workflowIdentityUser = "TEST";

    String withOtherUser = workflow().getMigrationIdentity(origin.resolve(HEAD), transformWork);

    assertThat(withOtherUser).isNotEqualTo(withUser);
  }

  @Test
  public void testSquashAlreadyMigrated() throws Exception {
    origin.addSimpleChange(/* timestamp= */ 1);
    String oldRef = resolveHead();
    origin.addSimpleChange(/* timestamp= */ 2);
    origin.addSimpleChange(/* timestamp= */ 3);
    includeReleaseNotes = true;

    options.setForce(true);
    skylarkWorkflow("default", SQUASH).run(workdir, ImmutableList.of(HEAD));
    options.setForce(false); // Disable force so that we get an error
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);
    EmptyChangeException thrown =
        assertThrows(
            EmptyChangeException.class, () -> workflow.run(workdir, ImmutableList.of(oldRef)));
    assertThat(thrown).hasMessageThat().contains("'0' has been already migrated");
  }

  @Test
  public void testSquashAlreadyMigratedSameChange() throws Exception {
    origin.addSimpleChange(/* timestamp= */ 1);
    skylarkWorkflow("default", SQUASH).run(workdir, ImmutableList.of(HEAD));
    options.setForce(false); // Disable force so that we get an error
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);
    EmptyChangeException thrown =
        assertThrows(
            EmptyChangeException.class, () -> workflow.run(workdir, ImmutableList.of(HEAD)));
    assertThat(thrown).hasMessageThat().contains("'0' has been already migrated");
  }

  @Test
  public void testSquashLastRevDoesntExist() throws Exception {
    options.setForce(false); // Disable force so that we get an error
    origin.addSimpleChange(/* timestamp= */ 1);
    options.workflowOptions.lastRevision = "42";

    Workflow<?, ?> workflow = workflow();

    ValidationException thrown =
        assertThrows(
            ValidationException.class, () -> workflow.run(workdir, ImmutableList.of(HEAD)));
    assertThat(thrown)
        .hasMessageThat()
        .contains(
            "Cannot find last imported revision."
                + " Use --force if you really want to proceed with the migration");
  }

  @Test
  public void testSquashAlreadyMigratedWithForce() throws Exception {
    origin.addSimpleChange(/* timestamp= */ 1);
    String oldRef = resolveHead();
    origin.addSimpleChange(/* timestamp= */ 2);
    origin.addSimpleChange(/* timestamp= */ 3);
    includeReleaseNotes = true;

    options.setForce(true);
    workflow().run(workdir, ImmutableList.of(HEAD));
    WriterContext writerContext = new WriterContext("piper_to_github", "TEST", false,
        new DummyRevision("test"), Glob.ALL_FILES.roots());
    assertThat(
        destination
            .newWriter(writerContext)
            .getDestinationStatus(Glob.ALL_FILES, origin.getLabelName())
            .getBaseline())
        .isEqualTo("3");
    workflow().run(workdir, ImmutableList.of(oldRef));
    assertThat(
        destination
            .newWriter(writerContext)
            .getDestinationStatus(Glob.ALL_FILES, origin.getLabelName())
            .getBaseline())
        .isEqualTo("0");
  }

  @Test
  public void testWorkflowWithEmptyDiffInOrigin() throws Exception {
    GitRepository remote = GitRepository.newBareRepo(
        Files.createTempDirectory("gitdir"), getGitEnv(), /*verbose=*/true,
        DEFAULT_TIMEOUT, /*noVerify=*/ false).withWorkTree(workdir);
    remote.init();
    String primaryBranch = remote.getPrimaryBranch();

    Files.write(workdir.resolve("foo.txt"), new byte[]{});
    remote.add().files("foo.txt").run();
    remote.simpleCommand("commit", "foo.txt", "-m", "message_a");
    GitRevision lastRev = remote.resolveReference(primaryBranch);

    Files.writeString(workdir.resolve("foo.txt"), "change content");
    remote.add().files("foo.txt").run();
    remote.simpleCommand("commit", "foo.txt", "-m", "message_a");

    Files.write(workdir.resolve("foo.txt"), new byte[]{});
    remote.add().files("foo.txt").run();
    remote.simpleCommand("commit", "foo.txt", "-m", "message_a");

    TestingConsole testingConsole = new TestingConsole().respondYes();
    options.workflowOptions.lastRevision = lastRev.getHash();
    options.general.force = false;
    options
        .setWorkdirToRealTempDir()
        .setConsole(testingConsole)
        .setHomeDir(StandardSystemProperty.USER_HOME.value());

    Workflow<?, ?> workflow =
        (Workflow<?, ?>)
            new SkylarkTestExecutor(options)
                .loadConfig(
                    """
                    core.workflow(
                        name = 'foo',
                        origin = git.origin(url='%s', ref='%s'),
                        destination = folder.destination(),
                        mode = 'ITERATIVE',
                        authoring = %s,
                        transformations = [metadata.replace_message(''),],
                    )
                    """
                        .formatted(remote.getGitDir(), primaryBranch, authoring))
                .getMigration("foo");
    workflow.getWorkflowOptions().diffInOrigin = true;
    workflow.run(workdir, ImmutableList.of(primaryBranch));

    testingConsole.assertThat()
        .onceInLog(MessageType.WARNING, ".*No difference at diff_in_origin.*");
  }

  @Test
  public void testWorkflowWithTagsInOrigin() throws Exception {
    GitRepository remote =
        GitRepository.newBareRepo(
                Files.createTempDirectory("gitdir"),
                getGitEnv(),
                /* verbose= */ true,
                DEFAULT_TIMEOUT,
                /* noVerify= */ false)
            .withWorkTree(workdir);
    remote.init();
    String primaryBranch = remote.getPrimaryBranch();

    Files.writeString(workdir.resolve("foo.txt"), "content");
    remote.add().files("foo.txt").run();
    remote.simpleCommand("commit", "foo.txt", "-m", "message_a");
    remote.tag("tag_a").run();

    Files.writeString(workdir.resolve("foo.txt"), "new content");
    remote.add().files("foo.txt").run();
    remote.simpleCommand("commit", "foo.txt", "-m", "message_b");
    remote.tag("tag_b").run();

    Files.writeString(workdir.resolve("bar.txt"), "new file");
    remote.add().files("bar.txt").run();
    remote.simpleCommand("commit", "bar.txt", "-m", "message_c");
    remote.tag("tag_c").run();
    GitRevision lastRev = remote.resolveReference(primaryBranch);

    options.workflowOptions.lastRevision = lastRev.getHash();
    options.general.force = false;
    options.setWorkdirToRealTempDir().setHomeDir(StandardSystemProperty.USER_HOME.value());

    Workflow<?, ?> workflow =
        (Workflow<?, ?>)
            new SkylarkTestExecutor(options)
                .loadConfig(
                    """
                    core.workflow(
                        name = 'foo',
                        origin = git.origin(url='%s', ref='%s'),
                        destination = folder.destination(),
                        mode = 'ITERATIVE',
                        authoring = %s,
                        transformations = [metadata.replace_message(''),],
                    )
                    """
                        .formatted(remote.getGitDir(), primaryBranch, authoring))
                .getMigration("foo");

    ImmutableList<String> tags =
        workflow.getInfo().versions().stream()
            .map(t -> t.getRevision().contextReference())
            .collect(toImmutableList());

    assertThat(tags).containsExactly("tag_a", "tag_b", "tag_c");
  }

  @Test
  public void testWorkflowWithFullReferenceBranch() throws Exception {
    GitRepository remote =
        GitRepository.newBareRepo(
                Files.createTempDirectory("gitdir"),
                getGitEnv(),
                /* verbose= */ true,
                DEFAULT_TIMEOUT,
                /* noVerify= */ false)
            .withWorkTree(workdir);
    remote.init();
    String primaryBranch = remote.getPrimaryBranch();

    Files.writeString(workdir.resolve("foo.txt"), "content");
    remote.add().files("foo.txt").run();
    remote.simpleCommand("commit", "foo.txt", "-m", "message_a");

    GitRevision lastRev = remote.resolveReference(primaryBranch);

    options.workflowOptions.lastRevision = lastRev.getHash();
    options.general.force = false;
    options.setWorkdirToRealTempDir().setHomeDir(StandardSystemProperty.USER_HOME.value());

    Workflow<?, ?> workflow =
        (Workflow<?, ?>)
            new SkylarkTestExecutor(options)
                .loadConfig(
                    "core.workflow(\n"
                        + "    name = 'foo',\n"
                        + String.format(
                            "    origin = git.origin(url='%s', ref='%s'),\n",
                            remote.getGitDir(), primaryBranch)
                        + "    destination = folder.destination(),\n"
                        + "    mode = 'ITERATIVE',\n"
                        + "    authoring = "
                        + authoring
                        + ",\n"
                        + "    transformations = [metadata.replace_message(''),],\n"
                        + ")\n")
                .getMigration("foo");

    String fullRef =
        Iterables.getOnlyElement(workflow.getInfo().migrationReferences())
            .getLastResolvedChange()
            .getRevision()
            .fullReference()
            .get();

    assertThat(fullRef).isEqualTo("refs/heads/" + primaryBranch);
  }

  @Test
  public void testWorkflowWithFullReferenceTag() throws Exception {
    GitRepository remote =
        GitRepository.newBareRepo(
                Files.createTempDirectory("gitdir"),
                getGitEnv(),
                /* verbose= */ true,
                DEFAULT_TIMEOUT,
                /* noVerify= */ false)
            .withWorkTree(workdir);
    remote.init();

    Files.writeString(workdir.resolve("foo.txt"), "content");
    remote.add().files("foo.txt").run();
    remote.simpleCommand("commit", "foo.txt", "-m", "message_a");
    remote.tag("tag_a").run();

    GitRevision lastRev = remote.resolveReference("tag_a");

    options.workflowOptions.lastRevision = lastRev.getHash();
    options.general.force = false;
    options.setWorkdirToRealTempDir().setHomeDir(StandardSystemProperty.USER_HOME.value());

    Workflow<?, ?> workflow =
        (Workflow<?, ?>)
            new SkylarkTestExecutor(options)
                .loadConfig(
                    "core.workflow(\n"
                        + "    name = 'foo',\n"
                        + String.format(
                            "    origin = git.origin(url='%s', ref='tag_a'),\n", remote.getGitDir())
                        + "    destination = folder.destination(),\n"
                        + "    mode = 'ITERATIVE',\n"
                        + "    authoring = "
                        + authoring
                        + ",\n"
                        + "    transformations = [metadata.replace_message(''),],\n"
                        + ")\n")
                .getMigration("foo");

    String fullRef =
        Iterables.getOnlyElement(workflow.getInfo().migrationReferences())
            .getLastResolvedChange()
            .getRevision()
            .fullReference()
            .get();

    assertThat(fullRef).isEqualTo("refs/tags/tag_a");
  }

  @Test
  public void testShowDiffInOriginFail() throws Exception {
    origin.addSimpleChange(/* timestamp= */ 1);
    origin.addSimpleChange(/* timestamp= */ 2);
    origin.addSimpleChange(/* timestamp= */ 3);
    options.workflowOptions.lastRevision = "1";
    options.workflowOptions.diffInOrigin = true;

    Workflow<?, ?> workflow =
        (Workflow<?, ?>)
            new SkylarkTestExecutor(options)
                .loadConfig(
                    """
                    core.workflow(
                        name = 'foo',
                        origin = testing.origin(),
                        destination = testing.destination(),
                        mode = 'ITERATIVE',
                        authoring = %s,
                        transformations = [metadata.replace_message(''),],
                    )
                    """
                        .formatted(authoring))
                .getMigration("foo");
    ValidationException e = assertThrows(ValidationException.class,
        () -> workflow.run(workdir, ImmutableList.of("HEAD")));

    assertThat(e).hasMessageThat().contains(
        "diff_in_origin is not supported by origin " + origin.getType());
  }

  @Test
  public void runsTransformations() throws Exception {
    workflow().run(workdir, ImmutableList.of(HEAD));
    assertThat(destination.processed).hasSize(1);
    assertThat(destination.processed.get(0).numFiles()).isEqualTo(1);
    assertThat(destination.processed.get(0).getContent("file.txt")).isEqualTo(PREFIX + "0");
  }

  @Test
  public void runsTransformations_sequenceGlob() throws Exception {
    originFiles = "['file.txt']";
    workflow().run(workdir, ImmutableList.of(HEAD));
    assertThat(destination.processed).hasSize(1);
    assertThat(destination.processed.get(0).numFiles()).isEqualTo(1);
    assertThat(destination.processed.get(0).getContent("file.txt")).isEqualTo(PREFIX + "0");
  }

  @Test
  @SuppressWarnings("AssertThrowsMinimizer")
  public void invalidExcludedOriginPath() throws Exception {
    prepareOriginExcludes("a");
    String outsideFolder = "../../file";
    Path file = workdir.resolve(outsideFolder);
    Files.createDirectories(file.getParent());
    Files.write(file, new byte[]{});

    originFiles = "glob(['" + outsideFolder + "'])";

    assertThrows(ValidationException.class, () -> workflow().run(workdir, ImmutableList.of(HEAD)));
    console()
        .assertThat()
        .onceInLog(MessageType.ERROR, "(\n|.)*path has unexpected [.] or [.][.] components(\n|.)*");
    assertThatPath(workdir).containsFiles(outsideFolder);
  }

  @Test
  @SuppressWarnings("AssertThrowsMinimizer")
  public void invalidExcludedOriginGlob() throws Exception {
    prepareOriginExcludes("a");
    originFiles = "glob(['{'])";

    assertThrows(ValidationException.class, () -> workflow().run(workdir, ImmutableList.of(HEAD)));
    console()
        .assertThat()
        .onceInLog(
            MessageType.ERROR, "(\n|.)*Cannot create a glob from: include='\\[\\{\\]' (\n|.)*");
  }

  @Test
  public void excludedOriginPathDoesntExcludeDirectories() throws Exception {
    // Ignore transforms that have no effect
    options.workflowOptions.ignoreNoop = true;

    originFiles = "glob(['**'], exclude = ['folder'])";
    Workflow<?, ?> workflow = workflow();
    prepareOriginExcludes("a");
    workflow.run(workdir, ImmutableList.of(HEAD));
    assertThatPath(workdir.resolve("checkout"))
        .containsFiles("folder/file.txt", "folder2/file.txt");
  }

  @Test
  public void excludedOriginPathRecursive() throws Exception {
    originFiles = "glob(['**'], exclude = ['folder/**'])";
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = workflow();
    prepareOriginExcludes("a");
    workflow.run(workdir, ImmutableList.of(HEAD));

    assertThatPath(workdir.resolve("checkout"))
        .containsFiles("folder", "folder2")
        .containsNoFiles(
            "folder/file.txt", "folder/subfolder/file.txt", "folder/subfolder/file.java");
  }

  @Test
  public void testNoopGroup() throws Exception {
    options.workflowOptions.ignoreNoop = false;
    transformations =
        ImmutableList.of(
            """
            core.transform(
                transformations = [
                    core.replace(
                        before = 'foo',
                        after = 'bar',
                    )
                ],
                ignore_noop = True,
            )
            """);
    workflow().run(workdir, ImmutableList.of(HEAD));
    console().assertThat().onceInLog(MessageType.WARNING,
        ".*NOOP: Transformation.*");
  }

  @Test
  public void testNoopGroupDefault() throws Exception {
    options.workflowOptions.ignoreNoop = false;
    transformations =
        ImmutableList.of(
            """
            core.transform(
                transformations = [
                    core.replace(
                        before = 'foo',
                        after = 'bar',
                    )
                ],
            )
            """);
    Workflow<?, ?> workflow = workflow();
    VoidOperationException e =
        assertThrows(
            VoidOperationException.class, () -> workflow.run(workdir, ImmutableList.of(HEAD)));
    assertThat(e).hasMessageThat().contains("Use --ignore-noop if you want to ignore this error");
  }

  @Test
  public void excludedOriginRecursiveByType() throws Exception {
    originFiles = "glob(['**'], exclude = ['folder/**/*.java'])";
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = workflow();
    prepareOriginExcludes("a");
    workflow.run(workdir, ImmutableList.of(HEAD));

    assertThatPath(workdir.resolve("checkout"))
        .containsFiles("folder", "folder2", "folder/subfolder", "folder/subfolder/file.txt")
        .containsNoFiles("folder/subfolder/file.java");
  }

  @Test
  public void skipNotesForExcludedFiles() throws Exception {
    originFiles = "glob(['**'], exclude = ['foo'])";
    transformations = ImmutableList.of("metadata.squash_notes()");
    FileSystem fileSystem = Jimfs.newFileSystem();
    Path one = Files.createDirectories(fileSystem.getPath("one"));
    Path two = Files.createDirectories(fileSystem.getPath("two"));
    Path three = Files.createDirectories(fileSystem.getPath("three"));
    Path four = Files.createDirectories(fileSystem.getPath("four"));

    touchFile(one, "foo", "");
    touchFile(one, "bar", "");
    origin.addChange(1, one, "foo and bar", /*matchesGlob=*/true);

    touchFile(two, "foo", "a");
    touchFile(two, "bar", "");
    origin.addChange(2, two, "only foo", /*matchesGlob=*/true);

    touchFile(three, "foo", "a");
    touchFile(three, "bar", "a");
    origin.addChange(3, three, "only bar", /*matchesGlob=*/true);

    DummyRevision bar = origin.resolve(HEAD);

    touchFile(four, "foo", "b");
    touchFile(four, "bar", "a");
    origin.addChange(4, four, "foo again", /*matchesGlob=*/true);

    skylarkWorkflow("default", SQUASH).run(workdir, ImmutableList.of(HEAD));

    // We skip changes that only touch foo.
    assertThat(Iterables.getLast(destination.processed).getChangesSummary())
        .isEqualTo(
            """
            Copybara import of the project:

              - 2 only bar by Copybara <no-reply@google.com>
              - 0 foo and bar by Copybara <no-reply@google.com>
            """);
    // We use as reference for the destination label the last change that affects
    // origin_files.
    assertThat(Iterables.getLast(destination.processed).getOriginRef().asString())
        .isEqualTo(bar.asString());
  }

  @Test
  public void squashNoopIfExcluded_exitsWithNoopWhenExcluded() throws Exception {
    setupLaggingExcludedSquashOrigin();
    options.setForce(false);
    options.setLastRevision("0");
    options.workflowOptions.squashNoopIfExcluded = true;
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);

    EmptyChangeException e =
        assertThrows(
            EmptyChangeException.class, () -> workflow.run(workdir, ImmutableList.of(HEAD)));
    ChangeMigrationFinishedEvent event =
        Iterables.getOnlyElement(eventMonitor.changeMigrationFinishedEvents);
    DestinationEffect effect = Iterables.getOnlyElement(event.getDestinationEffects());

    assertThat(e)
        .hasMessageThat()
        .contains("Requested revision '2' does not match any origin_files");
    assertThat(destination.processed).isEmpty();
    assertThat(effect.getType()).isEqualTo(DestinationEffect.Type.NOOP);
    assertThat(effect.getDestinationRef()).isNull();
    assertThat(effect.getOriginRefs().stream().map(r -> r.getRef()).collect(toImmutableList()))
        .containsExactly("1", "2");
  }

  @Test
  public void squashNoopIfExcluded_forceOverrides() throws Exception {
    setupLaggingExcludedSquashOrigin();
    options.setForce(true);
    options.setLastRevision("0");
    options.workflowOptions.squashNoopIfExcluded = true;
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);

    workflow.run(workdir, ImmutableList.of(HEAD));

    assertThat(destination.processed).hasSize(1);
    assertThat(Iterables.getOnlyElement(destination.processed).getOriginRef().asString())
        .isEqualTo("1");
    console()
        .assertThat()
        .onceInLog(
            MessageType.WARNING,
            "Requested revision '2' does not match any origin_files\\. Migrating anyway because of"
                + " --force");
  }

  @Test
  public void squashNoopIfExcluded_migrateNoopChangesOverrides() throws Exception {
    setupLaggingExcludedSquashOrigin();
    options.setForce(false);
    options.setLastRevision("0");
    options.workflowOptions.squashNoopIfExcluded = true;
    options.workflowOptions.migrateNoopChanges = true;
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);

    workflow.run(workdir, ImmutableList.of(HEAD));

    assertThat(destination.processed).hasSize(1);
    assertThat(Iterables.getOnlyElement(destination.processed).getOriginRef().asString())
        .isEqualTo("2");
  }

  @Test
  public void squashNoopIfExcluded_migratesWhenIncluded() throws Exception {
    originFiles = "glob(['**'], exclude = ['foo', 'copy.bara.sky'])";
    transformations = ImmutableList.of();
    origin.singleFileChange(1, "base", "bar", "0");
    origin.singleFileChange(2, "lagging bar", "bar", "1");
    origin.singleFileChange(3, "requested bar", "bar", "2");
    options.setForce(false);
    options.setLastRevision("0");
    options.workflowOptions.squashNoopIfExcluded = true;
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);

    workflow.run(workdir, ImmutableList.of(HEAD));

    assertThat(destination.processed).hasSize(1);
    assertThat(Iterables.getOnlyElement(destination.processed).getOriginRef().asString())
        .isEqualTo("2");
  }

  @Test
  public void squashNoopIfExcluded_withSquashSkipHistory() throws Exception {
    setupLaggingExcludedSquashOrigin();
    options.setForce(false);
    options.setLastRevision("0");
    options.workflowOptions.squashNoopIfExcluded = true;
    options.workflowOptions.squashSkipHistory = true;
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);

    EmptyChangeException e =
        assertThrows(
            EmptyChangeException.class, () -> workflow.run(workdir, ImmutableList.of(HEAD)));
    DestinationEffect effect =
        Iterables.getOnlyElement(
            Iterables.getOnlyElement(eventMonitor.changeMigrationFinishedEvents)
                .getDestinationEffects());

    assertThat(e)
        .hasMessageThat()
        .contains("Requested revision '2' does not match any origin_files");
    assertThat(destination.processed).isEmpty();
    assertThat(effect.getType()).isEqualTo(DestinationEffect.Type.NOOP);
  }

  @Test
  public void squashNoopIfExcluded_migratesWhenConfigFileChanged() throws Exception {
    originFiles = "glob(['**'], exclude = ['foo', 'copy.bara.sky'])";
    transformations = ImmutableList.of();
    origin.singleFileChange(1, "base", "bar", "0");
    origin.singleFileChange(2, "lagging bar", "bar", "1");
    origin.singleFileChange(3, "config edit", "copy.bara.sky", "edited");
    options.setForce(false);
    options.setLastRevision("0");
    options.workflowOptions.squashNoopIfExcluded = true;
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);

    workflow.run(workdir, ImmutableList.of(HEAD));

    assertThat(destination.processed).hasSize(1);
    assertThat(Iterables.getOnlyElement(destination.processed).getOriginRef().asString())
        .isEqualTo("2");
  }

  @Test
  public void changeRequestFromSotSquashNoopIfExcluded_exitsWithNoopWhenExcluded()
      throws Exception {
    setupChangeRequestFromSotExcludedOrigin();
    options.setForce(false);
    options.workflowOptions.squashNoopIfExcluded = true;
    Workflow<?, ?> workflow = skylarkWorkflow("default", WorkflowMode.CHANGE_REQUEST_FROM_SOT);

    EmptyChangeException e =
        assertThrows(
            EmptyChangeException.class, () -> workflow.run(workdir, ImmutableList.of("2")));
    DestinationEffect effect =
        Iterables.getOnlyElement(
            Iterables.getOnlyElement(eventMonitor.changeMigrationFinishedEvents)
                .getDestinationEffects());

    assertThat(e)
        .hasMessageThat()
        .contains("Requested revision '2' does not match any origin_files");
    assertThat(destination.processed).hasSize(1);
    assertThat(effect.getType()).isEqualTo(DestinationEffect.Type.NOOP);
    assertThat(effect.getDestinationRef()).isNull();
  }

  @Test
  public void changeRequestFromSotSquashNoopIfExcluded_migratesWhenIncluded() throws Exception {
    setupChangeRequestFromSotExcludedOrigin();
    origin.singleFileChange(4, "included bar", "bar", "2");
    options.setForce(false);
    options.workflowOptions.squashNoopIfExcluded = true;
    Workflow<?, ?> workflow = skylarkWorkflow("default", WorkflowMode.CHANGE_REQUEST_FROM_SOT);

    workflow.run(workdir, ImmutableList.of("3"));

    assertThat(destination.processed).hasSize(2);
    assertThat(Iterables.getLast(destination.processed).getOriginRef().asString()).isEqualTo("3");
  }

  @Test
  public void changeRequestSquashNoopIfExcluded_exitsWithNoopWhenExcluded() throws Exception {
    setupChangeRequestExcludedOrigin();
    options.setForce(false);
    options.workflowOptions.squashNoopIfExcluded = true;
    Workflow<?, ?> workflow = skylarkWorkflow("default", CHANGE_REQUEST);

    EmptyChangeException e =
        assertThrows(
            EmptyChangeException.class, () -> workflow.run(workdir, ImmutableList.of("2")));
    DestinationEffect effect =
        Iterables.getOnlyElement(
            Iterables.getOnlyElement(eventMonitor.changeMigrationFinishedEvents)
                .getDestinationEffects());

    assertThat(e)
        .hasMessageThat()
        .contains("Requested revision '2' does not match any origin_files");
    assertThat(destination.processed).isEmpty();
    assertThat(effect.getType()).isEqualTo(DestinationEffect.Type.NOOP);
    assertThat(effect.getDestinationRef()).isNull();
  }

  @Test
  public void changeRequestSquashNoopIfExcluded_withChangeRequestParent_exitsWithNoopWhenExcluded()
      throws Exception {
    setupChangeRequestExcludedOrigin();
    options.setForce(false);
    options.workflowOptions.squashNoopIfExcluded = true;
    options.workflowOptions.changeBaseline = "42";
    Workflow<?, ?> workflow = skylarkWorkflow("default", CHANGE_REQUEST);

    EmptyChangeException e =
        assertThrows(
            EmptyChangeException.class, () -> workflow.run(workdir, ImmutableList.of("2")));
    DestinationEffect effect =
        Iterables.getOnlyElement(
            Iterables.getOnlyElement(eventMonitor.changeMigrationFinishedEvents)
                .getDestinationEffects());

    assertThat(e)
        .hasMessageThat()
        .contains("Requested revision '2' does not match any origin_files");
    assertThat(destination.processed).isEmpty();
    assertThat(effect.getType()).isEqualTo(DestinationEffect.Type.NOOP);
    assertThat(effect.getDestinationRef()).isNull();
  }

  @Test
  public void changeRequestSquashNoopIfExcluded_migratesWhenIncluded() throws Exception {
    setupChangeRequestExcludedOrigin();
    origin.singleFileChange(4, "included bar", "bar", "2");
    options.setForce(false);
    options.workflowOptions.squashNoopIfExcluded = true;
    Workflow<?, ?> workflow = skylarkWorkflow("default", CHANGE_REQUEST);

    workflow.run(workdir, ImmutableList.of("3"));

    assertThat(destination.processed).hasSize(1);
    assertThat(Iterables.getOnlyElement(destination.processed).getOriginRef().asString())
        .isEqualTo("3");
  }

  private void setupChangeRequestFromSotExcludedOrigin() throws Exception {
    originFiles = "glob(['**'], exclude = ['foo'])";
    transformations = ImmutableList.of();
    origin.singleFileChange(1, "base", "bar", "0");
    skylarkWorkflow("default", SQUASH).run(workdir, ImmutableList.of("0"));
    eventMonitor.changeMigrationFinishedEvents.clear();
    origin.singleFileChange(2, "lagging bar", "bar", "1");
    origin.singleFileChange(3, "excluded foo", "foo", "a");
  }

  private void setupChangeRequestExcludedOrigin() throws IOException {
    originFiles = "glob(['**'], exclude = ['foo'])";
    transformations = ImmutableList.of();
    origin.singleFileChange(
        1,
        String.format("base\n\n%s=42", destination.getLabelNameWhenOrigin()),
        "bar",
        "0");
    origin.singleFileChange(2, "lagging bar", "bar", "1");
    origin.singleFileChange(3, "excluded foo", "foo", "a");
  }

  private void setupLaggingExcludedSquashOrigin() throws Exception {
    originFiles = "glob(['**'], exclude = ['foo', 'copy.bara.sky'])";
    transformations = ImmutableList.of();
    FileSystem fileSystem = Jimfs.newFileSystem();
    Path one = Files.createDirectories(fileSystem.getPath("one"));
    Path two = Files.createDirectories(fileSystem.getPath("two"));
    Path three = Files.createDirectories(fileSystem.getPath("three"));

    touchFile(one, "foo", "");
    touchFile(one, "bar", "");
    origin.addChange(1, one, "base", /* matchesGlob= */ true);

    touchFile(two, "foo", "");
    touchFile(two, "bar", "a");
    origin.addChange(2, two, "lagging bar", /* matchesGlob= */ true);

    touchFile(three, "foo", "b");
    touchFile(three, "bar", "a");
    origin.addChange(3, three, "excluded foo", /* matchesGlob= */ true);
  }

  @Test
  public void originFilesNothingRemovedNoopNothingInLog() throws Exception {
    originFiles = "glob(['**'], exclude = ['I_dont_exist'])";
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = workflow();
    prepareOriginExcludes("a");
    workflow.run(workdir, ImmutableList.of(HEAD));
    console().assertThat()
        .timesInLog(0, MessageType.INFO, "Removed .* files from workdir");
  }

  @Test
  public void excludeOriginPathIterative() throws Exception {
    originFiles = "glob(['**'], exclude = ['folder/**/*.java'])";
    transformations = ImmutableList.of();
    prepareOriginExcludes("a");
    Workflow<?, ?> workflow = iterativeWorkflow(resolveHead());
    prepareOriginExcludes("b");
    prepareOriginExcludes("c");
    prepareOriginExcludes("d");
    workflow.run(workdir, ImmutableList.of(HEAD));
    for (ProcessedChange processedChange : destination.processed) {
      for (String path : ImmutableList.of("folder/file.txt",
          "folder2/file.txt",
          "folder2/subfolder/file.java",
          "folder/subfolder/file.txt")) {
        assertThat(processedChange.filePresent(path)).isTrue();
      }
      assertThat(processedChange.filePresent("folder/subfolder/file.java")).isFalse();
    }
  }

  @Test
  public void testOriginExcludesToString() throws Exception {
    originFiles = "glob(['**'], exclude = ['foo/**/bar.htm'])";
    String string = workflow().toString();
    assertThat(string).contains("foo/**/bar.htm");
  }

  @Test
  public void testDestinationExcludesToString() throws Exception {
    destinationFiles = "glob(['**'], exclude = ['foo/**/bar.htm'])";
    String string = workflow().toString();
    assertThat(string).contains("foo/**/bar.htm");
  }

  @Test
  public void testDestinationFilesPassedToDestination_iterative() throws Exception {
    destinationFiles = "glob(['**'], exclude = ['foo', 'bar/**'])";
    origin.addSimpleChange(/* timestamp= */ 42);
    Workflow<?, ?> workflow = iterativeWorkflow(resolveHead());
    origin.addSimpleChange(/* timestamp= */ 4242);
    workflow.run(workdir, ImmutableList.of(HEAD));

    assertThat(destination.processed).hasSize(1);

    PathMatcher matcher = destination.processed.get(0).getDestinationFiles()
        .relativeTo(workdir);
    assertThat(matcher.matches(workdir.resolve("foo"))).isFalse();
    assertThat(matcher.matches(workdir.resolve("foo/indir"))).isTrue();
    assertThat(matcher.matches(workdir.resolve("bar/indir"))).isFalse();
  }

  private String resolveHead() throws RepoException, ValidationException {
    return origin.resolve(HEAD).asString();
  }

  @Test
  public void testDestinationFilesPassedToDestination_squash() throws Exception {
    destinationFiles = "glob(['**'], exclude = ['foo', 'bar/**'])";
    workflow().run(workdir, ImmutableList.of(HEAD));

    assertThat(destination.processed).hasSize(1);

    PathMatcher matcher = destination.processed.get(0).getDestinationFiles()
        .relativeTo(workdir);
    assertThat(matcher.matches(workdir.resolve("foo"))).isFalse();
    assertThat(matcher.matches(workdir.resolve("foo/indir"))).isTrue();
    assertThat(matcher.matches(workdir.resolve("bar/indir"))).isFalse();
  }

  @Test
  public void invalidLastRevFlagGivesClearError() throws Exception {
    origin.addSimpleChange(/* timestamp= */ 42);

    Workflow<?, ?> workflow = iterativeWorkflow("deadbeef");
    CannotResolveRevisionException thrown =
        assertThrows(
            CannotResolveRevisionException.class,
            () -> workflow.run(workdir, ImmutableList.of(HEAD)));
    assertThat(thrown)
        .hasMessageThat()
        .contains(
            "Could not resolve --last-rev flag. Please make sure it exists in the origin:"
                + " deadbeef");
  }

  @Test
  public void changeRequest_defaultAuthoring() throws Exception {
    origin
        .addSimpleChange(0, "One Change\n" + destination.getLabelNameWhenOrigin() + "=42")
        .addSimpleChange(1, "Second Change");

    Workflow<?, ?> workflow = changeRequestWorkflow(null);
    workflow.run(workdir, ImmutableList.of("1"));
    ProcessedChange change = destination.processed.get(0);

    assertThat(change.getBaseline()).isEqualTo("42");
    assertThat(change.getAuthor()).isEqualTo(DEFAULT_AUTHOR);
    console().assertThat()
        .onceInLog(MessageType.PROGRESS, ".*Checking that the transformations can be reverted");
  }

  @Test
  public void changeRequest_customRevIdLabel() throws Exception {
    origin
        .addSimpleChange(0, "One Change\n\nCUSTOM_REV_ID=42")
        .addSimpleChange(1, "Second Change");

    extraWorkflowFields = ImmutableList.of("custom_rev_id = \"CUSTOM_REV_ID\"");
    setRevId = false;
    Workflow<?, ?> workflow = changeRequestWorkflow(null);
    workflow.run(workdir, ImmutableList.of("1"));
    ProcessedChange change = destination.processed.get(0);

    assertThat(change.getBaseline()).isEqualTo("42");
    assertThat(change.getAuthor()).isEqualTo(DEFAULT_AUTHOR);
    console().assertThat()
        .onceInLog(MessageType.PROGRESS, ".*Checking that the transformations can be reverted");

  }

  @Test
  public void changeRequest_customRevIdLabelWithSetRevId() throws Exception {
    origin
        .addSimpleChange(
            0, "One Change\n\n" + destination.getLabelNameWhenOrigin() + "=41\nCUSTOM_REV_ID=42")
        .addSimpleChange(1, "Second Change");

    extraWorkflowFields = ImmutableList.of("custom_rev_id = \"CUSTOM_REV_ID\"");
    setRevId = true;
    Workflow<?, ?> workflow = changeRequestWorkflow(null);
    workflow.run(workdir, ImmutableList.of("1"));
    ProcessedChange change = destination.processed.get(0);

    // custom_rev_id is used to find the baseline in the origin...
    assertThat(change.getBaseline()).isEqualTo("42");
    // ...but the destination records the revision with the origin's own label.
    assertThat(change.isSetRevId()).isTrue();
    assertThat(change.getRevIdLabel()).isEqualTo(DummyOrigin.LABEL_NAME);
  }

  @Test
  public void changeRequest_sot() throws Exception {
    origin
        .addSimpleChange(0, "Base Change")
        .addSimpleChange(1, "First Change")
        .addSimpleChange(2, "Second Change")
        .addSimpleChange(3, "Third Change");

    Workflow<?, ?> workflow = iterativeWorkflow("0");
    workflow.run(workdir, ImmutableList.of("HEAD"));
    ProcessedChange change = destination.processed.get(2);

    assertThat(change.getBaseline()).isNull();
    assertThat(change.getChangesSummary()).isEqualTo("Third Change");

    Workflow<?, ?> w = skylarkWorkflow("default", WorkflowMode.CHANGE_REQUEST_FROM_SOT);

    w.run(workdir, ImmutableList.of("2"));

    change = Iterables.getLast(destination.processed);
    assertThat(change.getChangesSummary()).isEqualTo("Second Change");
    assertThat(change.getBaseline()).isEqualTo("1");
  }

  @Test
  public void changeRequest_sot_ahead_sot() throws Exception {
    checkChangeRequestSotAheadSot();
  }

  @Test
  public void changeRequest_sot_ahead_sot_retries() throws Exception {
    options.workflowOptions.changeRequestFromSotRetry = Lists.newArrayList(1, 1, 1, 1, 1);
    checkChangeRequestSotAheadSot();
    console().assertThat().timesInLog(5, MessageType.WARNING,
        ".*Couldn't find a change in the destination.*Retrying in.*");
  }

  @Test
  public void changeRequest_sot_no_origin_files_match() throws Exception {
    options.workflowOptions.changeRequestFromSotLimit = 1;
    origin
        .addSimpleChange(0, "Base Change")
        .addSimpleChange(1, "First Change")
        .addSimpleChange(2, "Second Change");

    Workflow<?, ?> workflow = iterativeWorkflow("0");
    workflow.run(workdir, ImmutableList.of("1"));
    ProcessedChange change = destination.processed.get(0);

    assertThat(change.getBaseline()).isNull();
    assertThat(change.getChangesSummary()).isEqualTo("First Change");

    origin.singleFileChange(3, "pending", "I_dont_exist/file.txt", "content");
    originFiles = "glob(['I_dont_exist/**'])";
    Workflow<?, ?> w = skylarkWorkflow("default", WorkflowMode.CHANGE_REQUEST_FROM_SOT);

    ValidationException e =
        assertThrows(ValidationException.class, () -> w.run(workdir, ImmutableList.of("3")));
    assertThat(e)
        .hasMessageThat()
        .contains(
            "Couldn't find any parent change for 3"
                + " and origin_files = glob(include = [\"I_dont_exist/**\"])");
  }

  /**
   * Regression test that checks that we reuse the same writer in dry-run mode for multiple
   * invocations inside the same migration so that state is kept.
   */
  @Test
  public void testDryRunWithLocalGitPath() throws Exception {
    Path originPath = Files.createTempDirectory("origin");
    Path destinationPath = Files.createTempDirectory("destination");
    GitRepository origin =
        GitRepository.newRepo(/* verbose= */ true, originPath, getGitEnv()).init();
    GitRepository destination = GitRepository.newBareRepo(destinationPath, getGitEnv(),
        /*verbose=*/true, DEFAULT_TIMEOUT, /*noVerify=*/ false).init();
    String primaryBranch = origin.getPrimaryBranch();

    String config = "core.workflow("
        + "    name = 'default',\n"
        + "    origin = git.origin(\n"
        + "        url = 'file://" + origin.getWorkTree() + "',\n"
        + "        ref = '" + primaryBranch + "'\n"
        + "    ),\n"
        + "    destination = git.destination("
        + "        url = 'file://" + destination.getGitDir() + "',\n"
        + "        push = '" + primaryBranch + "',\n"
        + "        fetch = '" + primaryBranch + "'\n"
        + "    ),\n"
        + "    authoring = " + authoring + ",\n"
        + "    mode = 'SQUASH',\n"
        + ")\n";

    addGitFile(originPath, origin, "foo.txt", "not important");
    commit(origin, "baseline\n\nOrigin-Label: 1234567");

    options.setWorkdirToRealTempDir();
    // Pass custom HOME directory so that we run an hermetic test and we
    // can add custom configuration to $HOME/.gitconfig.
    options.setEnvironment(getGitEnv().getEnvironment());
    options.setHomeDir(Files.createTempDirectory("home").toString());
    options.gitDestination.committerName = "Foo";
    options.gitDestination.committerEmail = "foo@foo.com";
    options.workflowOptions.initHistory = true;

    loadConfig(config).getMigration("default")
        .run(Files.createTempDirectory("workdir"), ImmutableList.of());

    // Now run again with force and no changes so that it uses the default migrator (The affected
    // path

    options.gitDestination.localRepoPath = Files.createTempDirectory("temp").toString();
    options.workflowOptions.initHistory = false;
    options.general.dryRunMode = true;
    options.setForce(true);

    Migration migration = loadConfig(config).getMigration("default");
    EmptyChangeException e =
        assertThrows(
            EmptyChangeException.class,
            () -> migration.run(Files.createTempDirectory("workdir"), ImmutableList.of()));
    assertThat(e)
        .hasMessageThat()
        .contains("Migration of the revision resulted in an empty change");
    assertThat(e)
        .hasMessageThat()
        .contains(destination.parseRef("HEAD"));
  }

  private void checkChangeRequestSotAheadSot()
      throws IOException, ValidationException, RepoException {
    options.workflowOptions.changeRequestFromSotLimit = 1;
    origin
        .addSimpleChange(0, "Base Change")
        .addSimpleChange(1, "First Change")
        .addSimpleChange(2, "Second Change")
        .addSimpleChange(3, "Third Change");

    Workflow<?, ?> workflow = iterativeWorkflow("0");
    workflow.run(workdir, ImmutableList.of("1"));
    ProcessedChange change = destination.processed.get(0);

    assertThat(change.getBaseline()).isNull();
    assertThat(change.getChangesSummary()).isEqualTo("First Change");

    Workflow<?, ?> w = skylarkWorkflow("default", WorkflowMode.CHANGE_REQUEST_FROM_SOT);

    try {
      w.run(workdir, ImmutableList.of("3"));
      fail();
    } catch (ValidationException e) {
      assertThat(e).hasMessageThat().contains("Make sure to sync the submitted changes");
    }
  }

  @Test
  public void changeRequest_sot_old_baseline() throws Exception {
    options.workflowOptions.changeRequestFromSotLimit = 2;
    origin
        .addSimpleChange(0, "Base Change")
        .addSimpleChange(1, "First Change")
        .addSimpleChange(2, "Second Change")
        .addSimpleChange(3, "Third Change");

    Workflow<?, ?> workflow = iterativeWorkflow("0");
    workflow.run(workdir, ImmutableList.of("1"));
    ProcessedChange change = destination.processed.get(0);

    assertThat(change.getBaseline()).isNull();
    assertThat(change.getChangesSummary()).isEqualTo("First Change");

    Workflow<?, ?> w = skylarkWorkflow("default", WorkflowMode.CHANGE_REQUEST_FROM_SOT);

    w.run(workdir, ImmutableList.of("3"));
    change = Iterables.getLast(destination.processed);
    assertThat(change.getChangesSummary()).isEqualTo("Third Change");
    assertThat(change.getBaseline()).isEqualTo("1");
  }

  @Test
  public void changeRequest_passThruAuthoring() throws Exception {
    origin
        .addSimpleChange(0, "One Change\n" + destination.getLabelNameWhenOrigin() + "=42")
        .addSimpleChange(1, "Second Change");

    passThruAuthoring();
    Workflow<?, ?> workflow = changeRequestWorkflow(null);
    workflow.run(workdir, ImmutableList.of("1"));

    assertThat(destination.processed.get(0).getAuthor()).isEqualTo(ORIGINAL_AUTHOR);
  }

  @Test
  public void changeRequest_allowlistAuthoring() throws Exception {
    origin
        .setAuthor(NOT_ALLOWED_ORIGINAL_AUTHOR)
        .addSimpleChange(0, "One Change\n" + destination.getLabelNameWhenOrigin() + "=42")
        .addSimpleChange(1, "Second Change");

    allowAuthoring();

    changeRequestWorkflow(null).run(workdir, ImmutableList.of("1"));

    assertThat(destination.processed.get(0).getAuthor()).isEqualTo(DEFAULT_AUTHOR);
  }

  @Test
  public void changeRequestManualBaseline() throws Exception {
    origin
        .addSimpleChange(0, "One Change\n" + destination.getLabelNameWhenOrigin() + "=42")
        .addSimpleChange(1, "Second Change");
    Workflow<?, ?> workflow = changeRequestWorkflow("24");
    workflow.run(workdir, ImmutableList.of("1"));
    assertThat(destination.processed.get(0).getBaseline()).isEqualTo("24");
    console().assertThat()
        .onceInLog(MessageType.PROGRESS, ".*Checking that the transformations can be reverted");
  }

  @Test
  public void changeRequestChanges() throws Exception {
    origin
        .addSimpleChange(0, "One Change\n" + destination.getLabelNameWhenOrigin() + "=42")
        .addSimpleChange(1, "Second Change")
        .addSimpleChange(2, "Third Change");
    includeReleaseNotes = true;
    Workflow<?, ?> workflow = skylarkWorkflow("default", WorkflowMode.CHANGE_REQUEST);
    workflow.run(workdir, ImmutableList.of("HEAD"));
    assertThat(destination.processed).hasSize(1);
    assertThat(destination.processed.get(0).getBaseline()).isEqualTo("42");
    assertThat(destination.processed.get(0).getChangesSummary()).isEqualTo(""
        + "Copybara import of the project:\n"
        + "\n"
        + "  - 2 Third Change by Copybara <no-reply@google.com>\n"
        + "  - 1 Second Change by Copybara <no-reply@google.com>\n");
    console().assertThat()
        .onceInLog(MessageType.PROGRESS, ".*Checking that the transformations can be reverted");
  }

  @Test
  public void changeRequestSetRevIdDisabled() throws Exception {
    origin
        .addSimpleChange(0, "One Change\n" + destination.getLabelNameWhenOrigin() + "=42")
        .addSimpleChange(1, "Second Change")
        .addSimpleChange(2, "Third Change");
    setRevId = false;
    Workflow<?, ?> workflow = skylarkWorkflow("default", WorkflowMode.CHANGE_REQUEST);
    workflow.run(workdir, ImmutableList.of("HEAD"));
    assertThat(destination.processed).hasSize(1);
    assertThat(destination.processed.get(0).getBaseline()).isEqualTo("42");
    assertThat(destination.processed.get(0).isSetRevId()).isFalse();
    console().assertThat()
        .onceInLog(MessageType.PROGRESS, ".*Checking that the transformations can be reverted");
  }

  @Test
  public void changeRequestChanges_lastChange() throws Exception {
    origin
        .addSimpleChange(0, "One Change\n" + destination.getLabelNameWhenOrigin() + "=42")
        .addSimpleChange(1, "Second Change")
        .addSimpleChange(2, "Third Change");
    transformations = ImmutableList.of("metadata.use_last_change()");
    Workflow<?, ?> workflow = skylarkWorkflow("default", WorkflowMode.CHANGE_REQUEST);
    workflow.run(workdir, ImmutableList.of("HEAD"));
    assertThat(destination.processed).hasSize(1);
    assertThat(destination.processed.get(0).getBaseline()).isEqualTo("42");
    assertThat(destination.processed.get(0).getChangesSummary()).isEqualTo("Third Change");
  }

  @Test
  public void changeRequestSmartPrune() throws Exception {
    smartPrune = true;
    ImmutableList<DiffFile> diffFiles = checkChangeRequestSmartPrune();
    ImmutableMap<String, DiffFile> byName = Maps.uniqueIndex(diffFiles, DiffFile::getName);
    assertThat(byName).hasSize(3);
    assertThat(byName.get("folder/deleted.txt").getOperation()).isEqualTo(DELETE);
    assertThat(byName.get("folder/modified.txt").getOperation()).isEqualTo(MODIFIED);
    assertThat(byName.get("folder/added.txt").getOperation()).isEqualTo(ADD);
    assertThat(byName.get("folder/unmodified.txt")).isNull();
  }

  @Test
  public void changeRequestSmartPrune_disabledFlag() throws Exception {
    smartPrune = true;
    // This flag wins
    options.workflowOptions.noSmartPrune = true;
    ImmutableList<DiffFile> diffFiles = checkChangeRequestSmartPrune();
    assertThat(diffFiles).isNull();
  }

  @Test
  public void changeRequestSmartPrune_disabled() throws Exception {
    ImmutableList<DiffFile> diffFiles = checkChangeRequestSmartPrune();
    assertThat(diffFiles).isNull();
  }

  @Test
  public void smartPruneForDifferentWorkflowMode() throws Exception {
    smartPrune = true;
    assertThrows(ValidationException.class, () -> skylarkWorkflow("default", WorkflowMode.SQUASH));
    console()
        .assertThat()
        .onceInLog(
            MessageType.ERROR,
            ".*'smart_prune = True' is only supported for CHANGE_REQUEST mode.*");
  }

  @Test
  public void changeRequestSmartPrune_manualBaseline() throws Exception {
    smartPrune = true;
    // For now we don't support smart_prune with the flag since the flag refers to the destination
    // baseline and for smart_prune we need the origin revision. We might revisit this if it
    // if requested by users
    options.workflowOptions.changeBaseline = "42";
    ValidationException e =
        assertThrows(ValidationException.class, () -> checkChangeRequestSmartPrune());
    assertThat(e)
        .hasMessageThat()
        .contains("smart_prune is not compatible with --change-request-parent");
  }

  private ImmutableList<DiffFile> checkChangeRequestSmartPrune()
      throws IOException, ValidationException, RepoException {
    FileSystem fileSystem = Jimfs.newFileSystem();
    Path base1 = Files.createTempDirectory(fileSystem.getPath("/"), "base");

    writeFile(base1, "excluded/file.txt", "EXCLUDED FOO: Shouldn't be seen");
    writeFile(base1, "folder/deleted.txt", "");
    writeFile(base1, "folder/unmodified.txt", "");
    writeFile(base1, "folder/modified.txt", "foo");
    origin.addChange(0, base1,
        String.format("One Change\n\n%s=42", destination.getLabelNameWhenOrigin()),
        /*matchesGlob=*/ true);
    Path base2 = Files.createTempDirectory(fileSystem.getPath("/"), "base");
    FileUtil.copyFilesRecursively(base1, base2, CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS);

    Files.delete(base2.resolve("folder/deleted.txt"));
    origin.addChange(1, base2, "change 1", /*matchesGlob=*/ true);
    Path base3 = Files.createTempDirectory(fileSystem.getPath("/"), "base");
    FileUtil.copyFilesRecursively(base2, base3, CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS);

    writeFile(base3, "excluded/file.txt", "EXCLUDED bAR: Shouldn't be seen");
    writeFile(base3, "folder/modified.txt", "bar");
    writeFile(base3, "folder/added.txt", "only_in_change");
    origin.addChange(2, base3, "change 2", /*matchesGlob=*/ true);

    options.workflowOptions.ignoreNoop = false;
    transformations = ImmutableList.of(""
            + "        core.replace(\n"
            + "             before = 'only_in_change',\n"
            + "             after = 'foo',\n"
            + "        )",
        "          core.verify_match('EXCLUDED', verify_no_match=True)");
    Workflow<?, ?> workflow = skylarkWorkflow("default", WorkflowMode.CHANGE_REQUEST);
    workflow.run(workdir, ImmutableList.of("HEAD"));
    assertThat(destination.processed).hasSize(1);
    assertThat(destination.processed.get(0).getBaseline()).isEqualTo("42");
    return destination.processed.get(0).getAffectedFilesForSmartPrune();
  }

  @Test
  public void consistencyFile_isGenerated() throws IOException, ValidationException, RepoException {
    consistencyFilePath = "\"foo.bara.consistency\"";
    skylark = new SkylarkTestExecutor(options);
    Path testDir = Files.createTempDirectory("testDir");

    Path base1 = Files.createDirectories(testDir.resolve("base1"));

    // populate the baseline
    writeFile(base1, "dir/foo.txt", "a\nb\nc\n");

    origin.addChange(0, base1, "One Change\n", /* matchesGlob= */ true);

    // run the workflow
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    String consistencyPath = workflow.getConsistencyFilePath();

    workflow.run(workdir, ImmutableList.of("HEAD"));

    assertThat(Iterables.getLast(destination.processed).getWorkdir())
        .containsEntry("dir/foo.txt", "a\nb\nc\n");

    assertThat(Iterables.getLast(destination.processed).getWorkdir().get(consistencyPath))
        .isNotEmpty();
  }

  @Test
  public void mergeImport_consistencyFile_generatesConsistencyFile()
      throws IOException, ValidationException, RepoException {
    skylark = new SkylarkTestExecutor(options);
    Path testDir = Files.createTempDirectory("testDir");

    Path base1 = Files.createDirectories(testDir.resolve("base1"));

    // populate the baseline
    writeFile(base1, "dir/foo.txt", "a\nb\nc\n");

    origin.addChange(
        0,
        base1,
        "One Change\n",
        /* matchesGlob= */ true);

    // run the workflow
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");

    workflow.run(workdir, ImmutableList.of("HEAD"));

    mergeImport =
        """
        core.merge_import_config(
          package_path = "",
          use_consistency_file = True,
        )\
        """;
    consistencyFilePath = "\"foo.bara.consistency\"";

    // merge import will not run if there is no lastRev, so create and import
    // a second change that isn't baseline
    Path base2 = Files.createDirectories(testDir.resolve("base2"));
    FileUtil.copyFilesRecursively(base1, base2, CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS);
    writeFile(base2, "dir/bar.txt", "Another file");
    origin.addChange(1, base2, "change 1", /* matchesGlob= */ true);

    workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    workflow.run(workdir, ImmutableList.of("HEAD"));
    console().assertThat().onceInLog(MessageType.INFO, "Generating new consistency file");

    String consistencyFilePath = workflow.getConsistencyFilePath();
    assertThat(Iterables.getLast(destination.processed).getWorkdir())
        .containsEntry("dir/foo.txt", "a\nb\nc\n");

    assertThat(Iterables.getLast(destination.processed).getWorkdir().get(consistencyFilePath))
        .isNotEmpty();
  }

  @Test
  public void mergeImport_consistencyFile_validateUsesConsistencyFileSet() throws Exception {
    // use_consistency_file is set to False by default, but setting it here for readability
    mergeImport =
        """
        core.merge_import_config(
          package_path = "",
          use_consistency_file = False,
        )\
        """;
    consistencyFilePath = "\"foo.bara.consistency\"";

    ValidationException ve =
        assertThrows(
            ValidationException.class, () -> skylarkWorkflowInDirectory("default", SQUASH, "dir/"));
    assertThat(ve)
        .hasMessageThat()
        .contains(
            "error: consistency_file.path set and merge import is enabled, but use_consistency_file"
                + " in merge_import is false");
  }

  @Test
  public void testAbsoluteConfigPathTruncation() throws Exception {
    Path root = workdir.resolve("root"); // /workdir/root
    Files.createDirectories(root);
    Path configPath = root.resolve("subdir/copy.bara.sky"); // /workdir/root/subdir/copy.bara.sky
    assertThat(configPath.isAbsolute()).isTrue();
    Files.createDirectories(configPath.getParent());
    // Enable consistency file and labels
    consistencyFilePath = "\"copy.bara.consistency\"";
    transformations = ImmutableList.of("metadata.add_header('PATH=${COPYBARA_CONFIG_PATH}')");

    Files.writeString(configPath, getConfigString("default", SQUASH));

    ConfigFile configFile = new PathBasedConfigFile(configPath, root, /* identifierPrefix= */ null);

    skylark = new SkylarkTestExecutor(options);
    Config config = skylark.loadConfig(configFile);
    Workflow<?, ?> workflow = (Workflow<?, ?>) config.getMigration("default");

    origin.addSimpleChange(/* timestamp= */ 1);

    workflow.run(workdir, ImmutableList.of("HEAD"));

    ProcessedChange change = Iterables.getOnlyElement(destination.processed);

    // Verify consistency file content
    String consistencyFile = change.getContent("copy.bara.consistency");
    assertThat(consistencyFile).contains("# Workflow: subdir/copy.bara.sky:default");

    // Also verify the label in TransformResult for completeness
    assertThat(change.getChangesSummary()).contains("PATH=subdir/copy.bara.sky");
  }

  @Test
  public void mergeImport_useConsistencyFileSet_validateConsistencyFilePathSet() throws Exception {
    mergeImport =
        """
        core.merge_import_config(
          package_path = "",
          use_consistency_file = True,
        )\
        """;

    ValidationException ve =
        assertThrows(
            ValidationException.class, () -> skylarkWorkflowInDirectory("default", SQUASH, "dir/"));
    assertThat(ve)
        .hasMessageThat()
        .contains("error: use_consistency_file set but consistency_file.path is null");
  }

  @Test
  public void mergeImportBoolean_useConsistencyFileSet_configParses() throws Exception {
    mergeImport = "True";
    Workflow<?, ?> unused = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
  }

  @Test
  public void mergeImport_consistencyFile_recreatesPostTransformationState() throws Exception {
    // Check that reverse applying the ConsistencyFile results in the expected state
    // This is to verify that workflow is diffing the correct things, not to
    // test ConsistencyFile internals.

    skylark = new SkylarkTestExecutor(options);
    mergeImport =
        """
        core.merge_import_config(
          package_path = "",
          use_consistency_file = True,
        )\
        """;
    consistencyFilePath = "\"foo.bara.consistency\"";
    Path testDir = Files.createTempDirectory("testDir");

    Path base1 = Files.createDirectories(testDir.resolve("base1"));

    // populate the baseline
    writeFile(base1, "dir/foo.txt", "a\nb\nc\n");

    origin.addChange(
        0,
        base1,
        String.format("One Change\n\n%s=42", destination.getLabelNameWhenOrigin()),
        /* matchesGlob= */ true);

    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    String consistencyFilePath = workflow.getConsistencyFilePath();
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // add a new origin change to import and a destination-only change to create a ConsistencyFile
    // diff
    Path base2 = Files.createDirectories(testDir.resolve("base2"));
    FileUtil.copyFilesRecursively(base1, base2, CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS);
    writeFile(base2, "dir/bar.txt", "Another file");
    origin.addChange(1, base2, "change 1", /* matchesGlob= */ true);

    Path base3 = Files.createDirectories(testDir.resolve("base3"));
    FileUtil.copyFilesRecursively(base2, base3, CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS);
    writeFile(base3, "dir/foo.txt", "a\nb\nfoo\nc\n");

    WriterContext ctx = new WriterContext("", null, false, new DummyRevision("1"),
        ImmutableSet.of(destinationFiles));
    Writer<Revision> wr = destination.newWriter(ctx);
    wr.write(TransformResults.of(base3, new DummyRevision("1")),
        Glob.createGlob(ImmutableList.of(destinationFiles)), console());

    workflow.run(workdir, ImmutableList.of("HEAD"));

    ImmutableMap<String, String> latestWorkdir =
        Iterables.getLast(destination.processed).getWorkdir();

    // check that destination change is persisted
    Path destContents = Files.createDirectories(testDir.resolve("destContents"));
    for (Entry<String, String> file : latestWorkdir.entrySet()) {
      writeFile(destContents, file.getKey(), file.getValue());
    }
    assertThatPath(destContents).containsFile("dir/foo.txt", "a\nb\nfoo\nc\n");

    // write destination state to directory
    Path base4 = Files.createDirectories(testDir.resolve("base4"));
    for (Entry<String, String> e : latestWorkdir.entrySet()) {
      writeFile(base4, e.getKey(), e.getValue());
    }

    // reverse apply generated patches
    ConsistencyFile consistencyFile =
        ConsistencyFile.fromBytes(latestWorkdir.get(consistencyFilePath).getBytes(UTF_8));
    consistencyFile.reversePatches(base4, getGitEnv().getEnvironment());

    // verify that directory state now matches origin state (no transformations)
    assertThatPath(base4).containsFile("dir/foo.txt", "a\nb\nc\n");
    assertThatPath(base4).containsFile("dir/bar.txt", "Another file");
  }

  private void writeProcessedChange(ProcessedChange change, Path dir) throws IOException {
    for (Entry<String, String> entry : change.getWorkdir().entrySet()) {
      writeFile(dir, entry.getKey(), entry.getValue());
    }
  }

  private ProcessedChange latestProcessedChange() {
    return Iterables.getLast(destination.processed);
  }

  @Test
  public void mergeImport_consistencyFile_consistencyFileBaseline() throws Exception {
    // options setup
    skylark = new SkylarkTestExecutor(options);

    // config setup
    mergeImport =
        """
        core.merge_import_config(
          package_path = "",
          use_consistency_file = True,
        )\
        """;
    consistencyFilePath = "\"foo.bara.consistency\"";
    // Make sure that the entire flow works even if the origin doesn't support
    // history (e.g. folder origin). There should be no need to look at origin
    // history because the baseline is provided by the consistency file.
    origin.disableHistory();
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    Path testDir = Files.createTempDirectory("consistency");
    String consistencyFilePath = workflow.getConsistencyFilePath();

    // create writer for emulating manual destination changes
    WriterContext ctx = new WriterContext("", null, false, new DummyRevision("1"),
        ImmutableSet.of(destinationFiles));
    Writer<Revision> wr = destination.newWriter(ctx);

    // create origin change
    Path o1 = Files.createDirectories(testDir.resolve("o1"));
    writeFile(o1, "dir/foo.txt", "a\nb\nc\n");
    // Add a file with special characters in its name to ensure they are handled
    // correctly
    writeFile(o1, "dir/special[]+*?.txt", "special");
    origin.addChange(0, o1, "test change", true);

    // import into the destination
    workflow.run(workdir, ImmutableList.of("HEAD"));
    // Merge import is enabled, but since this is the first import, there is no
    // baseline. In this case we're supposed to skip merge import, but we should
    // still generate the consistency file.
    console().assertThat().onceInLog(MessageType.WARNING,
        "Unable to determine a baseline; disabling merge import.");

    // create a destination-only change
    Path d1 = Files.createDirectories(testDir.resolve("d1"));
    writeProcessedChange(latestProcessedChange(), d1);
    writeFile(d1, "dir/foo.txt", "a\nb\nfoo\nc\n");

    // recreate the consistency file for the destination only change
    assertThat(deleteFile(d1, consistencyFilePath)).isTrue();
    ConsistencyFile consistencyFile =
        ConsistencyFile.generate(o1, d1, Hashing.sha256(), getGitEnv().getEnvironment(), false);
    writeFile(d1, consistencyFilePath, new String(consistencyFile.toBytes(), UTF_8));

    // write the destination change
    wr.write(TransformResults.of(d1, new DummyRevision("1")),
        Glob.createGlob(ImmutableList.of(destinationFiles)), console());

    // create second origin change
    Path o2 = Files.createDirectories(testDir.resolve("o2"));
    writeFile(o2, "dir/foo.txt", "a\nb\nc\n");
    writeFile(o2, "dir/bar.txt", "Another file");
    origin.addChange(1, o2, "change 2", true);

    // import the second origin change, which should use merge import
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // verify the first merge import
    Path out1 = Files.createDirectories(testDir.resolve("out1"));
    writeProcessedChange(latestProcessedChange(), out1);
    // the destination change should be persisted
    assertThatPath(out1).containsFile("dir/foo.txt", "a\nb\nfoo\nc\n");
    // a consistency file file should exist transforming the destination repo
    // into the latest origin change
    assertThatPath(out1).containsFiles(consistencyFilePath);
    ConsistencyFile sp =
        ConsistencyFile.fromBytes(Files.readAllBytes(out1.resolve(consistencyFilePath)));
    sp.reversePatches(out1, getGitEnv().getEnvironment());
    assertThatPath(out1).containsFile("dir/foo.txt", "a\nb\nc\n");
    assertThatPath(out1).containsFile("dir/bar.txt", "Another file");

    // create a config change and run the workflow
    // this will reveal whether import baseline or consistency file baseline is being used
    originFiles = "glob(['**'], exclude = ['copy.bara.sky', 'excluded/**', 'dir/bar.txt'])";
    workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");

    workflow.run(workdir, ImmutableList.of("HEAD"));

    // verify the second merge import
    Path out2 = Files.createDirectories(testDir.resolve("out2"));
    writeProcessedChange(latestProcessedChange(), out2);
    // the destination and config changes should be persisted
    assertThatPath(out2).containsFile("dir/foo.txt", "a\nb\nfoo\nc\n");

    // if import baseline is used, then this file will still remain in the destination
    // alongside a patch that creates it
    assertThatPath(out2).containsNoFiles("dir/bar.txt");

    // verify that the patch takes the output state back to the origin state
    assertThatPath(out2).containsFiles(consistencyFilePath);
    sp = ConsistencyFile.fromBytes(Files.readAllBytes(out2.resolve(consistencyFilePath)));
    sp.reversePatches(out2, getGitEnv().getEnvironment());
    assertThatPath(out2).containsFile("dir/foo.txt", "a\nb\nc\n");
    assertThatPath(out2).containsNoFiles("dir/bar.txt");
  }

  @Test
  public void mergeImport_iterativeMode() throws Exception {
    skylark = new SkylarkTestExecutor(options);
    transformations = ImmutableList.of();
    mergeImport =
        """
        core.merge_import_config(
          package_path = "",
          use_consistency_file = True,
        )\
        """;
    consistencyFilePath = "\"foo.bara.consistency\"";

    Path testDir = Files.createTempDirectory("merge_import_iterative");
    Path base1 = Files.createDirectories(testDir.resolve("base1"));
    writeFile(base1, "foo.txt", "a\nb\nc\n");
    origin.addChange(0, base1, "base change", true);

    Path base2 = Files.createDirectories(testDir.resolve("base2"));
    FileUtil.copyFilesRecursively(base1, base2, CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS);
    writeFile(base2, "foo.txt", "a\nb\nMODIFIED\nc\n");
    origin.addChange(1, base2, "change 1", true);

    Path base3 = Files.createDirectories(testDir.resolve("base3"));
    FileUtil.copyFilesRecursively(base2, base3, CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS);
    writeFile(base3, "bar.txt", "new file");
    origin.addChange(2, base3, "change 2", true);

    options.workflowOptions.lastRevision = origin.changes.get(0).asString();

    Workflow<?, ?> workflow = skylarkWorkflow("default", WorkflowMode.ITERATIVE);
    workflow.run(workdir, ImmutableList.of(origin.changes.get(2).asString()));

    assertThat(destination.processed).hasSize(2);
    assertThat(destination.processed.get(0).getChangesSummary()).contains("change 1");
    assertThat(destination.processed.get(1).getChangesSummary()).contains("change 2");
  }

  @Test
  public void mergeImport_iterativeMode_withSkippedChanges() throws Exception {
    skylark = new SkylarkTestExecutor(options);
    transformations = ImmutableList.of();
    mergeImport =
        """
        core.merge_import_config(
          package_path = "",
          use_consistency_file = True,
        )\
        """;
    consistencyFilePath = "\"foo.bara.consistency\"";

    Path testDir = Files.createTempDirectory("merge_import_iterative_skipped");
    Path base1 = Files.createDirectories(testDir.resolve("base1"));
    writeFile(base1, "foo.txt", "a\nb\nc\n");
    origin.addChange(0, base1, "base change", true);

    Path base2 = Files.createDirectories(testDir.resolve("base2"));
    FileUtil.copyFilesRecursively(base1, base2, CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS);
    writeFile(base2, "foo.txt", "a\nb\nMODIFIED_1\nc\n");
    origin.addChange(1, base2, "change 1", true);

    Path base3 = Files.createDirectories(testDir.resolve("base3"));
    FileUtil.copyFilesRecursively(base2, base3, CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS);
    writeFile(base3, "excluded/bar.txt", "excluded file change");
    origin.addChange(2, base3, "change 2 - skipped", false);

    Path base4 = Files.createDirectories(testDir.resolve("base4"));
    FileUtil.copyFilesRecursively(base3, base4, CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS);
    writeFile(base4, "foo.txt", "a\nb\nMODIFIED_1\nc\nEXTRA\n");
    origin.addChange(3, base4, "change 3", true);

    options.workflowOptions.lastRevision = origin.changes.get(0).asString();

    Workflow<?, ?> workflow = skylarkWorkflow("default", WorkflowMode.ITERATIVE);
    workflow.run(workdir, ImmutableList.of(origin.changes.get(3).asString()));

    assertThat(destination.processed).hasSize(2);
    assertThat(destination.processed.get(0).getChangesSummary()).contains("change 1");
    assertThat(destination.processed.get(0).getChangesSummary()).doesNotContain("change 2");
    assertThat(destination.processed.get(1).getChangesSummary()).contains("change 3");
    assertThat(destination.processed.get(1).getChangesSummary()).doesNotContain("change 2");
  }

  @Test
  public void mergeImport_consistencyFile_validatesAgainstVersionOfConsistencyFileEdit()
      throws Exception {
    // options setup
    skylark = new SkylarkTestExecutor(options);

    // config setup
    mergeImport =
        """
        core.merge_import_config(
          package_path = "",
          use_consistency_file = True,
        )\
        """;
    consistencyFilePath = "\"foo.bara.consistency\"";
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    Path testDir = Files.createTempDirectory("consistencyFile");
    String consistencyFilePath = workflow.getConsistencyFilePath();

    // create writer for emulating manual destination changes
    WriterContext ctx =
        new WriterContext(
            "", null, false, new DummyRevision("1"), ImmutableSet.of(destinationFiles));
    Writer<Revision> wr = destination.newWriter(ctx);

    // create the baseline origin change
    Path o1 = Files.createDirectories(testDir.resolve("o1"));
    writeFile(o1, "dir/foo.txt", "a\nb\nc\n");
    origin.addChange(0, o1, "test change", true);
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // create a change to import on top of the baseline
    Path o2 = Files.createDirectories(testDir.resolve("o2"));
    writeFile(o2, "dir/foo.txt", "a\nb\nc\n");
    writeFile(o2, "dir/bar.txt", "bar\n");
    origin.addChange(0, o2, "test change", true);

    // import into the destination
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // create a destination-only change
    Path d1 = Files.createDirectories(testDir.resolve("d1"));
    writeProcessedChange(latestProcessedChange(), d1);
    assertThatPath(d1).containsFiles(consistencyFilePath);
    wr.write(
        TransformResults.of(d1, new DummyRevision("1")),
        Glob.createGlob(ImmutableList.of(destinationFiles)),
        console());

    // create an invalid ConsistencyFile state by updating a file without updating the
    // ConsistencyFile
    writeFile(d1, "dir/foo.txt", "a\nb\nfoo\nc\n");
    wr.write(
        TransformResults.of(d1, new DummyRevision("1")),
        Glob.createGlob(ImmutableList.of(destinationFiles)),
        console());

    // the inconsistency in the destination should not result in a validation error
    workflow.run(workdir, ImmutableList.of("HEAD"));
  }

  @Test
  public void mergeImport_consistencyFile_validationFails() throws Exception {
    // options setup
    skylark = new SkylarkTestExecutor(options);

    // config setup
    mergeImport =
        """
        core.merge_import_config(
          package_path = "",
          use_consistency_file = True,
        )\
        """;
    consistencyFilePath = "\"foo.bara.consistency\"";
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    Path testDir = Files.createTempDirectory("consistencyFile");
    String consistencyFilePath = workflow.getConsistencyFilePath();

    // create writer for emulating manual destination changes
    WriterContext ctx = new WriterContext("", null, false, new DummyRevision("1"),
        ImmutableSet.of(destinationFiles));
    Writer<Revision> wr = destination.newWriter(ctx);

    // create the baseline origin change
    Path o1 = Files.createDirectories(testDir.resolve("o1"));
    writeFile(o1, "dir/foo.txt", "a\nb\nc\n");
    origin.addChange(0, o1, "test change", true);
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // create a change to import on top of the baseline
    Path o2 = Files.createDirectories(testDir.resolve("o2"));
    writeFile(o2, "dir/foo.txt", "a\nb\nc\n");
    writeFile(o2, "dir/bar.txt", "bar\n");
    origin.addChange(0, o2, "test change", true);

    // import into the destination
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // create a destination-only change that also edits the consistency file
    // and results in an invalid state
    Path d1 = Files.createDirectories(testDir.resolve("d1"));
    writeProcessedChange(latestProcessedChange(), d1);
    assertThatPath(d1).containsFiles(consistencyFilePath);
    Files.delete(d1.resolve(consistencyFilePath));

    // spoof an invalid ConsistencyFile state
    writeFile(d1, "dir/foo.txt", "a\nb\nfoo\nc\n");
    ConsistencyFile consistencyFile =
        ConsistencyFile.generate(o2, d1, Hashing.sha256(), getGitEnv().getEnvironment(), false);
    writeFile(d1, "dir/foo.txt", "a\nb\nfoo\nbar\nc\n");
    writeFile(d1, consistencyFilePath, new String(consistencyFile.toBytes(), UTF_8));

    wr.write(
        TransformResults.of(d1, new DummyRevision("1")),
        Glob.createGlob(ImmutableList.of(destinationFiles)),
        console());

    for (boolean supportsGetHash : new boolean[]{true, false}) {
      options.testingOptions.destination.supportsGetHash = supportsGetHash;
      Throwable throwable =
          assertThrows(
              ValidationException.class, () -> workflow.run(workdir, ImmutableList.of("HEAD")));
      assertThat(throwable)
          .hasMessageThat()
          .containsMatch("has hash value \\w+ in ConsistencyFile but \\w+ in directory");
    }
  }

  @Test
  public void mergeImport_consistencyFile_isOverridden() throws Exception {
    // options setup
    skylark = new SkylarkTestExecutor(options);

    // config setup
    mergeImport =
        """
        core.merge_import_config(
          package_path = "",
          use_consistency_file = True,
        )\
        """;
    consistencyFilePath = "\"foo.bara.consistency\"";
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    Path testDir = Files.createTempDirectory("consistencyFile");
    String consistencyFilePath = workflow.getConsistencyFilePath();

    // create writer for emulating manual destination changes
    WriterContext ctx =
        new WriterContext(
            "", null, false, new DummyRevision("1"), ImmutableSet.of(destinationFiles));
    Writer<Revision> wr = destination.newWriter(ctx);

    // create the baseline origin change
    Path o1 = Files.createDirectories(testDir.resolve("o1"));
    writeFile(o1, "dir/foo.txt", "a\nb\nc\n");
    origin.addChange(0, o1, "test change", true);
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // create a change to import on top of the baseline
    Path o2 = Files.createDirectories(testDir.resolve("o2"));
    writeFile(o2, "dir/foo.txt", "a\nb\nc\n");
    writeFile(o2, "dir/bar.txt", "bar\n");
    origin.addChange(0, o2, "test change", true);

    // import into the destination
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // create a destination-only change that also edits the consistency file
    // and results in an invalid state
    Path d1 = Files.createDirectories(testDir.resolve("d1"));
    writeProcessedChange(latestProcessedChange(), d1);
    assertThatPath(d1).containsFiles(consistencyFilePath);
    Files.delete(d1.resolve(consistencyFilePath));

    // spoof an invalid ConsistencyFile state
    writeFile(d1, "dir/foo.txt", "a\nb\nfoo\nc\n");
    ConsistencyFile consistencyFile =
        ConsistencyFile.generate(o2, d1, Hashing.sha256(), getGitEnv().getEnvironment(), false);
    writeFile(d1, "dir/foo.txt", "a\nb\nfoo\nbar\nc\n");
    writeFile(d1, consistencyFilePath, new String(consistencyFile.toBytes(), UTF_8));

    wr.write(
        TransformResults.of(d1, new DummyRevision("1")),
        Glob.createGlob(ImmutableList.of(destinationFiles)),
        console());

    Throwable throwable =
        assertThrows(
            ValidationException.class, () -> workflow.run(workdir, ImmutableList.of("HEAD")));
    assertThat(throwable)
        .hasMessageThat()
        .containsMatch("has hash value \\w+ in ConsistencyFile but \\w+ in directory");

    // disable the usage of the consistency file
    options.workflowOptions.disableConsistencyMergeImport = true;
    skylark = new SkylarkTestExecutor(options);
    Workflow<?, ?> overrideWorkflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");

    // should not throw
    overrideWorkflow.run(workdir, ImmutableList.of("HEAD"));

    // the consistency file should exist
    Path out1 = Files.createDirectories(testDir.resolve("out1"));
    writeProcessedChange(latestProcessedChange(), out1);
    assertThatPath(out1).containsFiles(consistencyFilePath);
  }

  @Test
  public void mergeImport_mergeConflict_writesDestinationEffect() throws Exception {
    mergeImport =
        """
        core.merge_import_config(
          package_path = "",
          use_consistency_file = True,
        )\
        """;
    consistencyFilePath = "\"foo.bara.consistency\"";
    afterMigration = "[lambda ctx: ctx.destination.message(str(ctx.effects))]";
    Path testDir = Files.createTempDirectory("merge_import");
    Path base1 = Files.createDirectories(testDir.resolve("base1"));

    // populate the baseline
    writeFile(base1, "dir/foo.txt", "a\nb\nc\n");
    origin.addChange(
        0,
        base1,
        String.format("One Change\n\n%s=42", destination.getLabelNameWhenOrigin()),
        /* matchesGlob= */ true);

    // run the workflow
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // origin edits file
    Path base2 = Files.createDirectories(testDir.resolve("base2"));
    FileUtil.copyFilesRecursively(base1, base2, CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS);
    writeFile(base2, "dir/foo.txt", "origin\nb\nc\n");
    origin.addChange(1, base2, "change 1", /* matchesGlob= */ true);

    // destination-only change that edits same file
    Path base3 = Files.createDirectories(testDir.resolve("base3"));
    writeFile(base3, "dir/foo.txt", "destination\nb\nc\n");
    ConsistencyFile cf =
        ConsistencyFile.generate(
            base1, base3, Hashing.sha256(), getGitEnv().getEnvironment(), false);
    writeFile(base3, "foo.bara.consistency", new String(cf.toBytes(), UTF_8));
    WriterContext ctx =
        new WriterContext(
            "", null, false, new DummyRevision("1"), ImmutableSet.of(destinationFiles));
    Writer<Revision> wr = destination.newWriter(ctx);
    wr.write(
        TransformResults.of(base3, new DummyRevision("1")),
        Glob.createGlob(ImmutableList.of(destinationFiles)),
        console());

    // run workflow again to import the origin edit
    workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // check that a merge conflict was generated
    assertThat(Iterables.getLast(destination.processed).getWorkdir().get("dir/foo.txt"))
        .contains(">>>>>>>");

    assertThat(destination.getEndpoint().getMessages().toString())
        .contains("Found merge errors for paths");
  }

  @Test
  public void mergeImport_mergeSuccess_fileDeleteSuccess_squash_autoPatchGenerated()
      throws Exception {
    mergeImport = "True";
    autoPatchFileDirectoryPrefix = "'dir'";
    autoPatchfileContentsPrefix = "'This patch file was generated by Copybara!\\n'";
    autoPatchfileSuffix = "'.patch'";
    autoPatchfileDirectory = "'GOIMPORT/AUTOPATCHES/'";
    autoPatchfileStripFilenamesAndLineNumbers = true;
    autoPatchfileGlob = "glob(include = ['**'], exclude = ['**no_patch**'])";
    FileSystem fileSystem = Jimfs.newFileSystem();
    Path base1 = Files.createTempDirectory(fileSystem.getPath("/"), "base");

    // populate the baseline
    writeFile(base1, "dir/foo.txt", "a\nb\nc\n");
    writeFile(base1, "dir/no_patch.txt", "a\nb\nc\n");
    writeFile(base1, "dir/to_delete.txt", "I will be deleted");
    origin.addChange(
        0,
        base1,
        String.format("One Change\n\n%s=42", destination.getLabelNameWhenOrigin()),
        /*matchesGlob=*/ true);

    // run the workflow
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // a second change that isn't baseline
    Path base2 = Files.createTempDirectory(fileSystem.getPath("/"), "base");
    FileUtil.copyFilesRecursively(base1, base2, CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS);
    writeFile(base2, "dir/bar.txt", "Another file");
    origin.addChange(1, base2, "change 1", /*matchesGlob=*/ true);

    // fake a destination-only change
    Path base3 = Files.createTempDirectory(fileSystem.getPath("/"), "base");
    writeFile(base3, "dir/foo.txt", "a\nb\nc\nbar");
    destination.processed.add(
        new ProcessedChange(
            TransformResults.of(base3, new DummyRevision("1")),
            ImmutableMap.of(
                "dir/foo.txt",
                "a\nb\nc\nbar",
                "dir/no_patch.txt",
                "a\nb\nc\n",
                "dir/to_delete.txt",
                "I will be deleted"),
            "1",
            Glob.createGlob(ImmutableList.of(destinationFiles)),
            false));

    // new origin change and run workflow again
    writeFile(base2, "dir/foo.txt", "foo\na\nb\nc\n");
    Files.delete(base2.resolve("dir/to_delete.txt"));
    // set last revision and reload workflow for it to take effect
    origin.addChange(2, base2, "change 2", true);
    options.setLastRevision(origin.changes.get(0).asString());
    // options reset
    workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    workflow.run(workdir, ImmutableList.of("HEAD"));

    assertThat(Iterables.getLast(destination.processed).getWorkdir())
        .containsEntry("dir/foo.txt", "foo\na\nb\nc\nbar");
    assertThat(Iterables.getLast(destination.processed).getWorkdir())
        .containsEntry(
            "dir/GOIMPORT/AUTOPATCHES/foo.txt.patch",
            """
            This patch file was generated by Copybara!
            @@ foo
             a
             b
             c
            +bar
            \\ No newline at end of file
            """);
    assertThat(Iterables.getLast(destination.processed).getWorkdir())
        .doesNotContainKey("dir/GOIMPORT/AUTOPATCHES/no_patch.txt.patch");
    assertThat(destination.processed.get(1).getWorkdir())
        .containsEntry("dir/to_delete.txt", "I will be deleted");
    assertThat(Iterables.getLast(destination.processed).getWorkdir())
        .doesNotContainKey("dir/to_delete.txt");
  }

  @Test
  public void afterMergeTransformations() throws Exception {
    mergeImport = "True";
    autoPatchFileDirectoryPrefix = "'dir'";
    autoPatchfileContentsPrefix = "'This patch file was generated by Copybara!\\n'";
    autoPatchfileSuffix = "'.patch'";
    autoPatchfileDirectory = "'GOIMPORT/AUTOPATCHES/'";
    autoPatchfileStripFilenamesAndLineNumbers = true;
    autoPatchfileGlob = "glob(include = ['**'], exclude = ['**no_patch**'])";
    FileSystem fileSystem = Jimfs.newFileSystem();
    Path base1 = Files.createTempDirectory(fileSystem.getPath("/"), "base");

    // populate the baseline
    writeFile(base1, "dir/foo.txt", "a\nb\nc\n");
    writeFile(base1, "dir/no_patch.txt", "a\nb\nc\n");
    writeFile(base1, "dir/to_delete.txt", "I will be deleted");
    origin.addChange(
        0,
        base1,
        String.format("One Change\n\n%s=42", destination.getLabelNameWhenOrigin()),
        /* matchesGlob= */ true);

    // run the workflow
    transformations = ImmutableList.of();
    afterMergeTransformations = "[core.replace('a', 'X', paths = glob(['**.txt']))]";
    Workflow<?, ?> workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // a second change that isn't baseline
    Path base2 = Files.createTempDirectory(fileSystem.getPath("/"), "base");
    FileUtil.copyFilesRecursively(base1, base2, CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS);
    writeFile(base2, "dir/bar.txt", "Another file");
    origin.addChange(1, base2, "change 1", /* matchesGlob= */ true);

    // fake a destination-only change
    Path base3 = Files.createTempDirectory(fileSystem.getPath("/"), "base");
    writeFile(base3, "dir/foo.txt", "a\nb\nc\nbar");
    destination.processed.add(
        new ProcessedChange(
            TransformResults.of(base3, new DummyRevision("1")),
            ImmutableMap.of(
                "dir/foo.txt",
                "a\nb\nc\nbar",
                "dir/no_patch.txt",
                "a\nb\nc\n",
                "dir/to_delete.txt",
                "I will be deleted"),
            "1",
            Glob.createGlob(ImmutableList.of(destinationFiles)),
            false));

    // new origin change and run workflow again
    writeFile(base2, "dir/foo.txt", "foo\na\nb\nc\n");
    Files.delete(base2.resolve("dir/to_delete.txt"));
    // set last revision and reload workflow for it to take effect
    origin.addChange(2, base2, "change 2", true);
    options.setLastRevision(origin.changes.get(0).asString());
    // options reset
    workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // a has been replaced with X
    assertThat(Iterables.getLast(destination.processed).getWorkdir())
        .containsEntry("dir/foo.txt", "foo\nX\nb\nc\nbXr");
    assertThat(Iterables.getLast(destination.processed).getWorkdir())
        .containsEntry(
            "dir/GOIMPORT/AUTOPATCHES/foo.txt.patch",
            """
            This patch file was generated by Copybara!
            @@
             foo
            -a
            +X
             b
             c
            +bXr
            \\ No newline at end of file
            """);
    assertThat(Iterables.getLast(destination.processed).getWorkdir())
        .doesNotContainKey("dir/GOIMPORT/AUTOPATCHES/no_patch.txt.patch");
    assertThat(destination.processed.get(1).getWorkdir())
        .containsEntry("dir/to_delete.txt", "I will be deleted");
    assertThat(Iterables.getLast(destination.processed).getWorkdir())
        .doesNotContainKey("dir/to_delete.txt");
  }

  @Test
  public void mergeImport_mergeSuccess_fileDeleteSuccess_changeRequest() throws Exception {
    mergeImport = "True";
    FileSystem fileSystem = Jimfs.newFileSystem();
    Path base1 = Files.createTempDirectory(fileSystem.getPath("/"), "base");

    // populate the baseline
    writeFile(base1, "foo.txt", "a\nb\nc\n");
    writeFile(base1, "to_delete.txt", "I will be deleted");
    origin.addChange(
        0,
        base1,
        String.format("One Change\n\n%s=42", destination.getLabelNameWhenOrigin()),
        /* matchesGlob= */ true);

    // a second change that isn't baseline
    Path base2 = Files.createTempDirectory(fileSystem.getPath("/"), "base");
    FileUtil.copyFilesRecursively(base1, base2, CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS);
    writeFile(base2, "bar.txt", "Another file");
    origin.addChange(1, base2, "change 1", /* matchesGlob= */ true);

    // run the workflow
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflow("default", CHANGE_REQUEST);
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // fake a destination-only change
    Path base3 = Files.createTempDirectory(fileSystem.getPath("/"), "base");
    writeFile(base3, "foo.txt", "a\nb\nc\nbar");
    destination.processed.add(
        new ProcessedChange(
            TransformResults.of(base3, new DummyRevision("1")),
            ImmutableMap.of("foo.txt", "a\nb\nc\nbar", "to_delete.txt", "I will be deleted"),
            "1",
            Glob.createGlob(ImmutableList.of(destinationFiles)),
            false));

    // new origin change and run workflow again
    writeFile(base2, "foo.txt", "foo\na\nb\nc\n");
    Files.delete(base2.resolve("to_delete.txt"));
    origin.addChange(2, base2, "change 2", true);
    workflow.run(workdir, ImmutableList.of("HEAD"));

    assertThat(Iterables.getLast(destination.processed).getWorkdir())
        .containsEntry("foo.txt", "foo\na\nb\nc\nbar");
    assertThat(destination.processed.get(1).getWorkdir())
        .containsEntry("to_delete.txt", "I will be deleted");
    assertThat(Iterables.getLast(destination.processed).getWorkdir())
        .doesNotContainKey("to_delete.txt");
  }

  @Test
  public void mergeImportConfiguration_wildcard_glob() throws Exception {
    mergeImport =
        """
        core.merge_import_config(
                package_path = "",
                paths = glob(
                    include = [
                        "**",
                    ],
                ),
            )\
        """;
    FileSystem fileSystem = Jimfs.newFileSystem();
    Path base1 = Files.createTempDirectory(fileSystem.getPath("/"), "base");

    // populate the baseline
    writeFile(base1, "foo.txt", "a\nb\nc\n");
    writeFile(base1, "foo2.txt", "x\ny\nz\n");
    origin.addChange(
        0,
        base1,
        String.format("One Change\n\n%s=42", destination.getLabelNameWhenOrigin()),
        /* matchesGlob= */ true);

    // a second change that isn't baseline
    Path base2 = Files.createTempDirectory(fileSystem.getPath("/"), "base");
    FileUtil.copyFilesRecursively(base1, base2, CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS);
    writeFile(base2, "bar.txt", "Another file");
    origin.addChange(1, base2, "change 1", /* matchesGlob= */ true);

    // run the workflow
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflow("default", CHANGE_REQUEST);
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // fake a destination-only change
    Path base3 = Files.createTempDirectory(fileSystem.getPath("/"), "base");
    writeFile(base3, "foo.txt", "a\nb\nc\nbar");
    writeFile(base3, "foo2.txt", "x\ny\nz\npost");
    destination.processed.add(
        new ProcessedChange(
            TransformResults.of(base3, new DummyRevision("1")),
            ImmutableMap.of("/foo.txt", "a\nb\nc\nbar", "/foo2.txt", "x\ny\nz\npost"),
            "1",
            Glob.createGlob(ImmutableList.of(destinationFiles)),
            false));

    // new origin change and run workflow again
    writeFile(base2, "foo.txt", "foo\na\nb\nc\n");
    writeFile(base2, "foo2.txt", "pre\nx\ny\nz\n");
    origin.addChange(2, base2, "change 2", true);
    workflow.run(workdir, ImmutableList.of("HEAD"));

    assertThat(Iterables.getLast(destination.processed).getWorkdir())
        .containsEntry("foo.txt", "foo\na\nb\nc\nbar");
    assertThat(Iterables.getLast(destination.processed).getWorkdir())
        .containsEntry("foo2.txt", "pre\nx\ny\nz\npost");
    assertThat(workflow.getMergeImport().mergeStrategy())
        .isEqualTo(MergeImportConfiguration.MergeStrategy.DIFF3);
  }

  @Test
  public void mergeImport_transformationNoopOnBaseline_throwsException() throws Exception {
    // options setup
    skylark = new SkylarkTestExecutor(options);
    options.workflowOptions.ignoreNoop = false;

    // config setup
    mergeImport =
        """
        core.merge_import_config(
          package_path = "",
        )\
        """;
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    Path testDir = Files.createTempDirectory("consistency");

    // create writer for emulating manual destination changes
    WriterContext ctx =
        new WriterContext(
            "", null, false, new DummyRevision("1"), ImmutableSet.of(destinationFiles));
    Writer<Revision> wr = destination.newWriter(ctx);

    // populate the baseline, intentionally no-op on foo -> bar transformation
    FileSystem fileSystem = Jimfs.newFileSystem();
    Path base1 = Files.createTempDirectory(fileSystem.getPath("/"), "base");
    writeFile(base1, "folder/foo.txt", "a\nb\nc\n");
    origin.addChange(
        0,
        base1,
        String.format("One Change\n\n%s=42", destination.getLabelNameWhenOrigin()),
        /* matchesGlob= */ true);

    // create origin change 1
    Path o1 = Files.createDirectories(testDir.resolve("o1"));
    writeFile(o1, "dir/foo.txt", "bar");
    origin.addChange(0, o1, "test change", true);

    // import into the destination
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // create a destination-only change
    Path d1 = Files.createDirectories(testDir.resolve("d1"));
    writeProcessedChange(latestProcessedChange(), d1);
    writeFile(d1, "dir/foo.txt", "foo\nbar");

    // write the destination change
    wr.write(
        TransformResults.of(d1, new DummyRevision("1")),
        Glob.createGlob(ImmutableList.of(destinationFiles)),
        console());

    // add intentional no-op transformation, reload workflow
    transformations =
        ImmutableList.of(
            ""
                + "                core.replace("
                + "                    before = 'foo',"
                + "                    after = 'bar',"
                + "                )");
    workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");

    // create second origin change
    Path o2 = Files.createDirectories(testDir.resolve("o2"));
    writeFile(o2, "dir/foo.txt", "foofoo");
    origin.addChange(1, o2, "change 2", true);

    // import the second origin change, which should use merge import (and fail on baseline no-op)
    Workflow<?, ?> finalWorkflow = workflow;
    assertThrows(
        VoidOperationException.class, () -> finalWorkflow.run(workdir, ImmutableList.of("HEAD")));
    assertThat(
            console().getMessages().stream()
                .anyMatch(
                    message ->
                        message.getText().contains("No-op detected in baseline transformations")))
        .isTrue();
  }

  @Test
  public void mergeImportConfiguration_selective_glob() throws Exception {
    mergeImport =
        """
        core.merge_import_config(
                package_path = "",
                paths = glob(
                    include = [
                        "foo.txt",
                    ],
                ),
            )\
        """;
    FileSystem fileSystem = Jimfs.newFileSystem();
    Path base1 = Files.createTempDirectory(fileSystem.getPath("/"), "base");

    // populate the baseline
    writeFile(base1, "foo.txt", "a\nb\nc\n");
    writeFile(base1, "not_merged.txt", "x\ny\nz\n");
    origin.addChange(
        0,
        base1,
        String.format("One Change\n\n%s=42", destination.getLabelNameWhenOrigin()),
        /* matchesGlob= */ true);

    // a second change that isn't baseline
    Path base2 = Files.createTempDirectory(fileSystem.getPath("/"), "base");
    FileUtil.copyFilesRecursively(base1, base2, CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS);
    writeFile(base2, "bar.txt", "Another file");
    origin.addChange(1, base2, "change 1", /* matchesGlob= */ true);

    // run the workflow
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflow("default", CHANGE_REQUEST);
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // fake a destination-only change
    Path base3 = Files.createTempDirectory(fileSystem.getPath("/"), "base");
    writeFile(base3, "foo.txt", "a\nb\nc\nbar");
    writeFile(base3, "not_merged.txt", "x\ny\nz\npost");
    destination.processed.add(
        new ProcessedChange(
            TransformResults.of(base3, new DummyRevision("1")),
            ImmutableMap.of("/foo.txt", "a\nb\nc\nbar", "/not_merged.txt", "x\ny\nz\npost"),
            "1",
            Glob.createGlob(ImmutableList.of(destinationFiles)),
            false));

    // new origin change and run workflow again
    writeFile(base2, "foo.txt", "foo\na\nb\nc\n");
    writeFile(base2, "not_merged.txt", "pre\nx\ny\nz\n");
    origin.addChange(2, base2, "change 2", true);
    workflow.run(workdir, ImmutableList.of("HEAD"));

    assertThat(Iterables.getLast(destination.processed).getWorkdir())
        .containsEntry("foo.txt", "foo\na\nb\nc\nbar");
    assertThat(Iterables.getLast(destination.processed).getWorkdir())
        .containsEntry("not_merged.txt", "pre\nx\ny\nz\n");
  }

  @Test
  public void mergeImportConfiguration_mergeStrategy() throws Exception {
    mergeImport = "core.merge_import_config(package_path = \"\", merge_strategy = 'PATCH_MERGE')";

    Workflow<?, ?> workflow = skylarkWorkflow("default", CHANGE_REQUEST);

    assertThat(workflow.getMergeImport().mergeStrategy())
        .isEqualTo(MergeImportConfiguration.MergeStrategy.PATCH_MERGE);
  }

  @Test
  public void mergeImportConfiguration_package_path() throws Exception {
    mergeImport =
        """
        core.merge_import_config(
                package_path = "folder",
                paths = glob(
                    include = [
                        "**",
                    ],
                    exclude = [
                        "not_merged.txt",
                    ],
                ),
            )\
        """;
    FileSystem fileSystem = Jimfs.newFileSystem();
    Path base1 = Files.createTempDirectory(fileSystem.getPath("/"), "base");

    // populate the baseline
    writeFile(base1, "folder/foo.txt", "a\nb\nc\n");
    writeFile(base1, "folder/not_merged.txt", "x\ny\nz\n");
    origin.addChange(
        0,
        base1,
        String.format("One Change\n\n%s=42", destination.getLabelNameWhenOrigin()),
        /* matchesGlob= */ true);

    // a second change that isn't baseline
    Path base2 = Files.createTempDirectory(fileSystem.getPath("/"), "base");
    FileUtil.copyFilesRecursively(base1, base2, CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS);
    writeFile(base2, "bar.txt", "Another file");
    origin.addChange(1, base2, "change 1", /* matchesGlob= */ true);

    // run the workflow
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflow("default", CHANGE_REQUEST);
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // fake a destination-only change
    Path base3 = Files.createTempDirectory(fileSystem.getPath("/"), "base");
    writeFile(base3, "folder/foo.txt", "a\nb\nc\nbar");
    writeFile(base3, "folder/not_merged.txt", "x\ny\nz\npost");
    destination.processed.add(
        new ProcessedChange(
            TransformResults.of(base3, new DummyRevision("1")),
            ImmutableMap.of(
                "/folder/foo.txt", "a\nb\nc\nbar", "/folder/not_merged.txt", "x\ny\nz\npost"),
            "1",
            Glob.createGlob(ImmutableList.of(destinationFiles)),
            false));

    // new origin change and run workflow again
    writeFile(base2, "folder/foo.txt", "foo\na\nb\nc\n");
    writeFile(base2, "folder/not_merged.txt", "pre\nx\ny\nz\n");
    origin.addChange(2, base2, "change 2", true);
    workflow.run(workdir, ImmutableList.of("HEAD"));

    assertThat(Iterables.getLast(destination.processed).getWorkdir())
        .containsEntry("folder/foo.txt", "foo\na\nb\nc\nbar");
    assertThat(Iterables.getLast(destination.processed).getWorkdir())
        .containsEntry("folder/not_merged.txt", "pre\nx\ny\nz\n");
  }

  @Test
  public void changeRequestEmptyChanges() throws Exception {
    Path originPath = Files.createTempDirectory("origin");
    GitRepository origin =
        GitRepository.newRepo(/* verbose= */ true, originPath, getGitEnv()).init();

    String primaryBranch = origin.getPrimaryBranch();

    String config =
        "def after_all(ctx):\n"
            + "  ctx.destination.message('after_all '"
            + " + str([e.type + ' '+ e.summary for e in ctx.effects]))\n"
            + "\n"
            + "core.workflow("
            + "    name = 'default',"
            + String.format("    origin = git.origin( url = 'file://%s', ref = '%s'),\n",
            origin.getWorkTree(), primaryBranch)
            + "    destination = testing.destination(),\n"
            + "    authoring = " + authoring + ","
            + "    origin_files = glob(['included/**']),"
            + "    mode = '" + WorkflowMode.CHANGE_REQUEST + "',"
            + "    after_workflow = [after_all]"
            + ")\n";

    Migration workflow = loadConfig(config).getMigration("default");

    Files.createDirectory(originPath.resolve("included"));
    Files.writeString(originPath.resolve("included/foo.txt"), "a");
    origin.add().files("included/foo.txt").run();
    origin.commit(
        "Foo <foo@bara.com>",
        InstantSource.system().instant().atZone(ZoneId.systemDefault()),
        "the baseline\n\n" + destination.getLabelNameWhenOrigin() + "=42");

    Files.createDirectory(originPath.resolve("excluded"));
    Files.writeString(originPath.resolve("excluded/foo.txt"), "a");
    origin.add().files("excluded/foo.txt").run();
    origin.commit(
        "Foo <foo@bara.com>",
        InstantSource.system().instant().atZone(ZoneId.systemDefault()),
        "head change");

    EmptyChangeException thrown =
        assertThrows(EmptyChangeException.class, () -> workflow.run(workdir, ImmutableList.of()));
    assertThat(thrown)
        .hasMessageThat()
        .contains(
            "doesn't include any change for origin_files = glob(include = [\"included/**\"])");
    assertThat(destination.getEndpoint().messages).hasSize(1);
    assertThat(destination.getEndpoint().messages.get(0))
        .containsMatch(".*didn't affect any destination file.*");
  }

  @Test
  public void reversibleCheckSymlinkError() throws Exception {
    // Otherwise the symlink check fails the migration before the reversible check runs.
    options.general.setTemporaryFeaturesForTest(ImmutableMap.of("strict_symlinks", "false"));
    Path someRoot = Files.createTempDirectory("someRoot");
    Path originPath = someRoot.resolve("origin");
    Files.createDirectories(originPath);

    GitRepository origin =
        GitRepository.newRepo(/* verbose= */ true, originPath, getGitEnv()).init();
    String primaryBranch = origin.getPrimaryBranch();

    String config = "core.workflow(\n"
        + "    name = 'default',\n"
        + String.format("    origin = git.origin( url = 'file://%s', ref = '%s'),\n",
        origin.getWorkTree(), primaryBranch)
        + "    destination = testing.destination(),\n"
        + "    authoring = " + authoring + ",\n"
        + "    origin_files = glob(['included/**']),\n"
        + "    reversible_check = True,\n"
        + "    mode = '" + WorkflowMode.SQUASH + "',\n"
        + ")\n";

    Migration workflow = loadConfig(config).getMigration("default");

    Path included = originPath.resolve("included");
    Files.createDirectory(included);
    Files.writeString(originPath.resolve("included/foo.txt"), "a");

    Path fileOutsideCheckout = someRoot.resolve("file_outside_checkout");
    Files.writeString(fileOutsideCheckout, "THE CONTENT");
    Files.createSymbolicLink(included.resolve("symlink"), included.relativize(fileOutsideCheckout));

    origin.add().files("included/foo.txt").run();
    origin.add().files("included/symlink").run();
    origin.commit(
        "Foo <foo@bara.com>",
        InstantSource.system().instant().atZone(ZoneId.systemDefault()),
        "A commit");

    ValidationException expected =
        assertThrows(ValidationException.class, () -> workflow.run(workdir, ImmutableList.of()));
    assertThat(expected)
        .hasMessageThat()
        .matches(
            ""
                + "Failed to perform reversible check of transformations due to a symlink that "
                + "points outside the checkout dir. Consider removing this symlink from your "
                + "origin_files or, alternatively, set reversible_check = False in your "
                + "workflow.");
  }

  @Test
  public void symlinkOutsideOfCheckout_fails() throws Exception {
    Migration workflow = symlinkWorkflow(ImmutableMap.of("symlink", "../outside.txt"), "");

    ValidationException e =
        assertThrows(ValidationException.class, () -> workflow.run(workdir, ImmutableList.of()));

    assertThat(e).hasMessageThat().contains("Symlinks that point outside of");
    assertThat(e).hasMessageThat().contains(": symlink.");
  }

  @Test
  public void symlinkMovedToPointOutsideOfCheckout_fails() throws Exception {
    Migration workflow =
        symlinkWorkflow(
            ImmutableMap.of("a/b/symlink", "../../foo.txt"), "core.move('a/b/symlink', 'symlink')");

    ValidationException e =
        assertThrows(ValidationException.class, () -> workflow.run(workdir, ImmutableList.of()));

    assertThat(e).hasMessageThat().contains(": symlink.");
  }

  @Test
  public void symlinkTraversingOutAndReenteringCheckout_fails() throws Exception {
    Migration workflow =
        symlinkWorkflow(ImmutableMap.of("reenter", "../checkout/foo.txt"), "");

    ValidationException e =
        assertThrows(ValidationException.class, () -> workflow.run(workdir, ImmutableList.of()));

    assertThat(e).hasMessageThat().contains("Symlinks that point outside of");
    assertThat(e).hasMessageThat().contains(": reenter.");
  }

  @Test
  public void symlinkMovedToPointOutsideOfCheckout_inReverseTransform_fails() throws Exception {
    Path originPath = Files.createTempDirectory("someRoot").resolve("origin");
    Files.createDirectories(originPath);
    GitRepository gitOrigin =
        GitRepository.newRepo(/* verbose= */ true, originPath, getGitEnv()).init();
    Files.writeString(originPath.resolve("foo.txt"), "a");
    Files.createDirectories(originPath.resolve("a/b"));
    Files.createSymbolicLink(originPath.resolve("a/b/symlink"), Path.of("../../foo.txt"));
    gitOrigin.add().files("foo.txt", "a/b/symlink").run();
    gitOrigin.commit(
        "Foo <foo@bara.com>",
        InstantSource.system().instant().atZone(ZoneId.systemDefault()),
        "A commit");
    String config =
        "core.workflow(\n"
            + "    name = 'default',\n"
            + String.format(
                "    origin = git.origin(url = 'file://%s', ref = '%s'),\n",
                gitOrigin.getWorkTree(), gitOrigin.getPrimaryBranch())
            + "    destination = testing.destination(),\n"
            + "    authoring = "
            + authoring
            + ",\n"
            + "    reversible_check = True,\n"
            + "    transformations = [\n"
            + "        core.transform(\n"
            + "            [core.move('a/b/symlink', 'c/d/symlink')],\n"
            + "            reversal = [core.move('c/d/symlink', 'symlink')],\n"
            + "        ),\n"
            + "    ],\n"
            + "    mode = '"
            + WorkflowMode.SQUASH
            + "',\n"
            + ")\n";
    Migration workflow = loadConfig(config).getMigration("default");

    ValidationException e =
        assertThrows(ValidationException.class, () -> workflow.run(workdir, ImmutableList.of()));

    assertThat(e).hasMessageThat().contains("Symlinks that point outside of");
    assertThat(e).hasMessageThat().contains(": symlink.");
  }

  @Test
  public void symlinkMovedToPointOutsideOfCheckout_inAfterMergeTransformations_fails()
      throws Exception {
    Path originPath = Files.createTempDirectory("someRoot").resolve("origin");
    Files.createDirectories(originPath);
    GitRepository gitOrigin =
        GitRepository.newRepo(/* verbose= */ true, originPath, getGitEnv()).init();
    Files.writeString(originPath.resolve("foo.txt"), "a\n");
    Files.createDirectories(originPath.resolve("a/b"));
    Files.createSymbolicLink(originPath.resolve("a/b/symlink"), Path.of("../../foo.txt"));
    gitOrigin.add().files("foo.txt", "a/b/symlink").run();
    gitOrigin.commit(
        "Foo <foo@bara.com>",
        InstantSource.system().instant().atZone(ZoneId.systemDefault()),
        "Initial commit");
    String baselineRev = gitOrigin.parseRef("HEAD");
    Files.writeString(originPath.resolve("foo.txt"), "b\n");
    gitOrigin.add().files("foo.txt").run();
    gitOrigin.commit(
        "Foo <foo@bara.com>",
        InstantSource.system().instant().atZone(ZoneId.systemDefault()),
        "Second commit");

    Path destBase = Files.createTempDirectory("destBase");
    Files.writeString(destBase.resolve("foo.txt"), "a\n");
    destination.processed.add(
        new ProcessedChange(
            TransformResults.of(destBase, new DummyRevision("1")),
            ImmutableMap.of("foo.txt", "a\n"),
            "1",
            Glob.ALL_FILES,
            false));
    options.setLastRevision(baselineRev);

    String config =
        "core.workflow(\n"
            + "    name = 'default',\n"
            + String.format(
                "    origin = git.origin(url = 'file://%s', ref = '%s'),\n",
                gitOrigin.getWorkTree(), gitOrigin.getPrimaryBranch())
            + "    destination = testing.destination(),\n"
            + "    authoring = "
            + authoring
            + ",\n"
            + "    merge_import = True,\n"
            + "    after_merge_transformations = [core.move('a/b/symlink', 'symlink')],\n"
            + "    mode = '"
            + WorkflowMode.SQUASH
            + "',\n"
            + ")\n";
    Migration workflow = loadConfig(config).getMigration("default");

    ValidationException e =
        assertThrows(ValidationException.class, () -> workflow.run(workdir, ImmutableList.of()));

    assertThat(e).hasMessageThat().contains("Symlinks that point outside of");
    assertThat(e).hasMessageThat().contains(": symlink.");
  }

  @Test
  public void symlinksInsideOfCheckout_succeed() throws Exception {
    Migration workflow =
        symlinkWorkflow(
            ImmutableMap.of("a/b/symlink", "../../foo.txt"),
            "core.move('a/b/symlink', 'c/d/symlink')");

    workflow.run(workdir, ImmutableList.of());
  }

  @Test
  public void danglingSymlinkInCheckout_fails() throws Exception {
    Migration workflow = symlinkWorkflow(ImmutableMap.of("dangling", "missing.txt"), "");

    ValidationException e =
        assertThrows(ValidationException.class, () -> workflow.run(workdir, ImmutableList.of()));

    assertThat(e).hasMessageThat().contains("Symlinks that point outside of");
    assertThat(e).hasMessageThat().contains(": dangling.");
  }

  @Test
  public void strictSymlinksDisabled_symlinksOutsideOfCheckout_migrated() throws Exception {
    options.general.setTemporaryFeaturesForTest(ImmutableMap.of("strict_symlinks", "false"));
    Migration workflow =
        symlinkWorkflow(
            ImmutableMap.of("symlink", "../outside.txt", "a/b/moved", "../../foo.txt"),
            "core.move('a/b/moved', 'moved')");

    workflow.run(workdir, ImmutableList.of());
  }

  private Migration symlinkWorkflow(ImmutableMap<String, String> symlinks, String transformation)
      throws Exception {
    Path originPath = Files.createTempDirectory("someRoot").resolve("origin");
    Files.createDirectories(originPath);
    GitRepository origin =
        GitRepository.newRepo(/* verbose= */ true, originPath, getGitEnv()).init();
    Files.writeString(originPath.resolve("foo.txt"), "a");
    origin.add().files("foo.txt").run();
    for (String link : symlinks.keySet()) {
      Path path = originPath.resolve(link);
      Files.createDirectories(path.getParent());
      Files.createSymbolicLink(path, Path.of(symlinks.get(link)));
      origin.add().files(link).run();
    }
    origin.commit(
        "Foo <foo@bara.com>",
        InstantSource.system().instant().atZone(ZoneId.systemDefault()),
        "A commit");
    String config =
        "core.workflow(\n"
            + "    name = 'default',\n"
            + String.format(
                "    origin = git.origin(url = 'file://%s', ref = '%s'),\n",
                origin.getWorkTree(), origin.getPrimaryBranch())
            + "    destination = testing.destination(),\n"
            + "    authoring = "
            + authoring
            + ",\n"
            + "    transformations = ["
            + transformation
            + "],\n"
            + "    mode = '"
            + WorkflowMode.SQUASH
            + "',\n"
            + ")\n";
    return loadConfig(config).getMigration("default");
  }

  @Test
  public void reversibleCheckFiles() throws Exception {
    Path someRoot = Files.createTempDirectory("someRoot");
    Path originPath = someRoot.resolve("origin");
    Files.createDirectories(originPath);

    GitRepository origin =
        GitRepository.newRepo(/* verbose= */ true, originPath, getGitEnv()).init();
    String primaryBranch = origin.getPrimaryBranch();

    String config = "core.workflow(\n"
        + "    name = 'default',\n"
        + String.format("    origin = git.origin( url = 'file://%s', ref = '%s'),\n",
        origin.getWorkTree(), primaryBranch)
        + "    destination = testing.destination(),\n"
        + "    authoring = " + authoring + ",\n"
        + "    reversible_check = True,\n"
        + "    reversible_check_ignore_files = glob([\"to_ignore/**\"],"
        + "                                          exclude = [\"to_ignore/exclude\"]),\n"
        + "    mode = '" + WorkflowMode.SQUASH + "',\n"
        + "    transformations = ["
        + "      core.replace(before = 'aa', after = 'bb')"
        + "    ]"
        + ")\n";

    Migration workflow = loadConfig(config).getMigration("default");

    GitTestUtil.writeFile(originPath, "test", "aabb");
    GitTestUtil.writeFile(originPath, "to_ignore/test", "aabb");
    GitTestUtil.writeFile(originPath, "to_ignore/exclude", "aabb");

    origin.add().all().run();
    origin.simpleCommand("commit", "-m", "change");

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                workflow.run(Files.createDirectory(someRoot.resolve("run1")), ImmutableList.of()));
    assertThat(e).hasMessageThat().contains("is not reversible");
    String msg =
        console().getMessages().stream()
            .filter(m -> m.getType() == MessageType.ERROR && m.getText().contains("non-reversible"))
            .findFirst()
            .get()
            .getText();
    assertThat(msg).contains("--- a/origin/test");
    assertThat(msg).doesNotContain("--- a/origin/to_ignore/test");
    assertThat(msg).contains("--- a/origin/to_ignore/exclude");

    // Now lets fix the only file that we check in reversible check:
    GitTestUtil.writeFile(originPath, "test", "aa");
    GitTestUtil.writeFile(originPath, "to_ignore/exclude", "aa");
    origin.add().all().run();
    origin.simpleCommand("commit", "-m", "change 2");
    workflow.run(Files.createDirectory(someRoot.resolve("run2")), ImmutableList.of());
  }

  @Test
  public void testGitDescribeVersionSemanticsForFilteredChanges_squash() throws Exception {
    runGitDescribeVersionSemanticsForFilteredChanges("SQUASH");

    assertThat(destination.processed).hasSize(1);
    // GIT_DESCRIBE_REQUESTED_VERSION points to the resolved, head revision
    // GIT_CHANGE_DESCRIBE_REVISION points to the most up-to-date change that is being migrated
    assertThat(destination.processed.get(0).getChangesSummary()).matches(
        "Resolved revision is 0.1-3-g.* and change revision is 0.1-2-g(.|\n)*"
    );
  }

  @Test
  public void testGitDescribeVersionSemanticsForFilteredChanges_iterative() throws Exception {
    runGitDescribeVersionSemanticsForFilteredChanges("ITERATIVE");

    assertThat(destination.processed).hasSize(2);

    // GIT_DESCRIBE_REQUESTED_VERSION points to the resolved, head revision
    // GIT_CHANGE_DESCRIBE_REVISION points to the current change that is being migrated
    assertThat(destination.processed.get(0).getChangesSummary()).matches(
        "Resolved revision is 0.1-3-g.* and change revision is 0.1-1-g(.|\n)*"
    );
    assertThat(destination.processed.get(1).getChangesSummary()).matches(
        "Resolved revision is 0.1-3-g.* and change revision is 0.1-2-g(.|\n)*"
    );
  }

  private void runGitDescribeVersionSemanticsForFilteredChanges(String mode)
      throws IOException, RepoException, ValidationException {
    Path someRoot = Files.createTempDirectory("someRoot");
    Path originPath = someRoot.resolve("origin");
    Files.createDirectories(originPath);

    GitRepository origin =
        GitRepository.newRepo(/* verbose= */ true, originPath, getGitEnv()).init();
    String primaryBranch = origin.getPrimaryBranch();

    String config = "core.workflow(\n"
        + "    name = 'default',\n"
        + String.format("    origin = git.origin( url = 'file://%s', ref = '%s'),\n",
        origin.getWorkTree(), primaryBranch)
        + "    destination = testing.destination(),\n"
        + "    authoring = " + authoring + ",\n"
        + "    origin_files = glob(['included/**']),\n"
        + "    mode = '" + mode + "',\n"
        + "    transformations = ["
        + "metadata.add_header('Resolved revision is ${GIT_DESCRIBE_REQUESTED_VERSION}"
        + " and change revision is ${GIT_DESCRIBE_CHANGE_VERSION}')]"
        + ")\n";

    GitTestUtil.writeFile(originPath, "initial.txt", "initial");
    origin.add().files("initial.txt").run();
    origin.commit(
        "Foo <foo@bara.com>",
        InstantSource.system().instant().atZone(ZoneId.systemDefault()),
        "Initial");
    origin.simpleCommand("tag", "-m", "this is a tag!", "0.1");

    options.setLastRevision(origin.parseRef("HEAD"));
    Migration workflow = loadConfig(config).getMigration("default");

    GitTestUtil.writeFile(originPath, "included/foo.txt", "a");
    origin.add().files("included/foo.txt").run();
    origin.commit(
        "Foo <foo@bara.com>",
        InstantSource.system().instant().atZone(ZoneId.systemDefault()),
        "one");

    GitTestUtil.writeFile(originPath, "included/foo.txt", "b");
    origin.add().files("included/foo.txt").run();
    origin.commit(
        "Foo <foo@bara.com>",
        InstantSource.system().instant().atZone(ZoneId.systemDefault()),
        "two");

    GitTestUtil.writeFile(originPath, "excluded/foo.txt", "c");
    origin.add().files("excluded/foo.txt").run();
    origin.commit(
        "Foo <foo@bara.com>",
        InstantSource.system().instant().atZone(ZoneId.systemDefault()),
        "three");

    workflow.run(workdir, ImmutableList.of());
  }

  @Test
  public void customIdentityTest() throws Exception {
    options.workflowOptions.initHistory = true;
    Config config = loadConfig(""
        + "core.workflow(\n"
        + "    name = 'one',\n"
        + "    authoring = " + authoring + "\n,"
        + "    origin = testing.origin(),\n"
        + "    destination = testing.destination(),\n"
        + "    transformations = [metadata.expose_label('some_label', 'new_label')],\n"
        + "    change_identity = '${copybara_config_path}foo${label:new_label}',\n"
        + "    mode = 'ITERATIVE',\n"
        + ")\n\n"
        + "core.workflow(\n"
        + "    name = 'two',\n"
        + "    authoring = " + authoring + "\n,"
        + "    origin = testing.origin(),\n"
        + "    destination = testing.destination(),\n"
        + "    change_identity = '${copybara_config_path}foo${label:some_label}',\n"
        + "    mode = 'ITERATIVE',\n"
        + ")\n\n"
        + "core.workflow(\n"
        + "    name = 'three',\n"
        + "    authoring = " + authoring + "\n,"
        + "    origin = testing.origin(),\n"
        + "    destination = testing.destination(),\n"
        + "    change_identity = '${copybara_config_path}foo${label:not_found}',\n"
        + "    mode = 'ITERATIVE',\n"
        + ")\n\n"
        + "");

    origin.addSimpleChange(1, "change\n\nsome_label=a");
    origin.addSimpleChange(2, "change\n\nsome_label=b");
    origin.addSimpleChange(3, "change\n\nsome_label=c");

    config.getMigration("one").run(workdir, ImmutableList.of());

    assertThat(destination.processed).hasSize(3);
    ImmutableList<String> oneResult =
        destination.processed.stream()
            .map(ProcessedChange::getChangeIdentity)
            .collect(toImmutableList());

    // Different identities
    assertThat(ImmutableSet.copyOf(oneResult)).hasSize(3);

    destination.processed.clear();

    config.getMigration("two").run(workdir, ImmutableList.of());

    ImmutableList<String> twoResult =
        destination.processed.stream()
            .map(ProcessedChange::getChangeIdentity)
            .collect(toImmutableList());

    assertThat(oneResult).isEqualTo(twoResult);

    destination.processed.clear();
    config.getMigration("three").run(workdir, ImmutableList.of());

    ImmutableList<String> threeResult =
        destination.processed.stream()
            .map(ProcessedChange::getChangeIdentity)
            .collect(toImmutableList());

    assertThat(oneResult).isNotEqualTo(threeResult);
  }

  @Test
  public void customIdentity_customPathIncluded() throws Exception {
    options.workflowOptions.initHistory = true;
    byte[] cfgContent =
        (""
            + "core.workflow(\n"
            + "    name = 'default',\n"
            + "    authoring = "
            + authoring
            + "\n,"
            + "    origin = testing.origin(),\n"
            + "    destination = testing.destination(),\n"
            + "    change_identity = '${copybara_config_path}foo${label:some_label}',\n"
            + "    mode = 'ITERATIVE',\n"
            + ")\n\n"
            + "")
            .getBytes(UTF_8);
    Config config1 = skylark.loadConfig(
        new MapConfigFile(ImmutableMap.of("foo/copy.bara.sky", cfgContent), "foo/copy.bara.sky"));

    Config config2 = skylark.loadConfig(
        new MapConfigFile(ImmutableMap.of("bar/copy.bara.sky", cfgContent), "bar/copy.bara.sky"));

    origin.addSimpleChange(1, "change\n\nsome_label=a");

    config1.getMigration("default").run(workdir, ImmutableList.of());
    ImmutableList<String> oneResult =
        destination.processed.stream()
            .map(ProcessedChange::getChangeIdentity)
            .collect(toImmutableList());
    destination.processed.clear();
    config2.getMigration("default").run(workdir, ImmutableList.of());
    ImmutableList<String> twoResult =
        destination.processed.stream()
            .map(ProcessedChange::getChangeIdentity)
            .collect(toImmutableList());

    assertThat(oneResult).isNotEqualTo(twoResult);
  }

  @Test
  public void changeRequest_findParentBaseline() throws Exception {
    origin
        .addSimpleChange(0, "One Change\n" + destination.getLabelNameWhenOrigin() + "=42")
        .addSimpleChange(1, "Last Change\n" + destination.getLabelNameWhenOrigin() + "=BADBAD");
    Workflow<?, ?> workflow = changeRequestWorkflow(null);
    workflow.run(workdir, ImmutableList.of("1"));
    assertThat(destination.processed.get(0).getBaseline()).isEqualTo("42");
  }

  @Test
  public void testNullAuthoring() throws Exception {
    assertThrows(
        ValidationException.class,
        () ->
            loadConfig(
                ""
                    + "core.workflow(\n"
                    + "    name = 'foo',\n"
                    + "    origin = testing.origin(),\n"
                    + "    destination = testing.destination(),\n"
                    + ")\n"));
    console()
        .assertThat()
        .onceInLog(MessageType.ERROR, ".*missing 1 required named argument: authoring.*");
  }

  private Config loadConfig(String content) throws IOException, ValidationException {
    return skylark.loadConfig(
        new MapConfigFile(
            ImmutableMap.of("copy.bara.sky", content.getBytes(UTF_8)), "copy.bara.sky"));
  }

  private Config loadConfigInDirectory(String content, String dir)
      throws IOException, ValidationException {
    return skylark.loadConfig(
        new MapConfigFile(
            ImmutableMap.of(dir.concat("copy.bara.sky"), content.getBytes(UTF_8)),
            dir.concat("copy.bara.sky")));
  }

  @Test
  public void testNullOrigin() throws Exception {
    assertThrows(
        ValidationException.class,
        () ->
            loadConfig(
                ""
                    + "core.workflow(\n"
                    + "    name = 'foo',\n"
                    + "    authoring = "
                    + authoring
                    + "\n,"
                    + "    destination = testing.destination(),\n"
                    + ")\n"));
    for (Message message : console().getMessages()) {
      System.err.println(message);
    }
    console()
        .assertThat()
        .onceInLog(MessageType.ERROR, ".*missing 1 required named argument: origin.*");
  }

  @Test
  public void testMessageTransformerForSquash() throws Exception {
    runWorkflowForMessageTransform(SQUASH, /*thirdTransform=*/null);
    ProcessedChange change = Iterables.getOnlyElement(destination.processed);
    assertThat(change.getChangesSummary())
        .isEqualTo(""
            + "CHANGE: third commit (2) by Foo Baz\n"
            + "CHANGE: second commit (1) by Foo Bar\n"
            + "\n"
            + "BAR = foo\n");
    assertThat(change.getAuthor().toString()).isEqualTo("Someone <someone@somewhere.com>");
  }

  @Test
  public void testMessageTransformerForIterative() throws Exception {
    runWorkflowForMessageTransform(WorkflowMode.ITERATIVE, /*thirdTransform=*/null);
    ProcessedChange secondCommit = destination.processed.get(0);
    assertThat(secondCommit.getChangesSummary())
        .isEqualTo(""
            + "CHANGE: second commit (1) by Foo Bar\n"
            + "\n"
            + "BAR = foo\n");
    assertThat(secondCommit.getAuthor().toString()).isEqualTo("Someone <someone@somewhere.com>");
    ProcessedChange thirdCommit = destination.processed.get(1);
    assertThat(thirdCommit.getChangesSummary())
        .isEqualTo(""
            + "CHANGE: third commit (2) by Foo Baz\n"
            + "\n"
            + "BAR = foo\n");
    assertThat(thirdCommit.getAuthor().toString()).isEqualTo("Someone <someone@somewhere.com>");
  }

  @Test
  public void testMessageTransformerForIterativeWithMigrated() throws Exception {
    runWorkflowForMessageTransform(WorkflowMode.ITERATIVE, ""
        + "def third(ctx):\n"
        + "  msg = ''\n"
        + "  for c in ctx.changes.migrated:\n"
        + "    msg+='PREV: %s (%s) by %s\\n' %  (c.message, c.ref, c.author.name)\n"
        + "  ctx.set_message(ctx.message + '\\nPREVIOUS CHANGES:\\n' + msg)\n");
    ProcessedChange secondCommit = destination.processed.get(0);
    assertThat(secondCommit.getChangesSummary())
        .isEqualTo(""
            + "CHANGE: second commit (1) by Foo Bar\n"
            + "\n"
            + "BAR = foo\n"
            + "\n"
            + "PREVIOUS CHANGES:\n");
    assertThat(secondCommit.getAuthor().toString()).isEqualTo("Someone <someone@somewhere.com>");
    ProcessedChange thirdCommit = destination.processed.get(1);
    assertThat(thirdCommit.getChangesSummary())
        .isEqualTo(""
            + "CHANGE: third commit (2) by Foo Baz\n"
            + "\n"
            + "BAR = foo\n"
            + "\n"
            + "PREVIOUS CHANGES:\n"
            + "PREV: second commit (1) by Foo Bar\n");
    assertThat(thirdCommit.getAuthor().toString()).isEqualTo("Someone <someone@somewhere.com>");
  }

  @Test
  public void testDateTimeOffset() throws Exception {
    runWorkflowForMessageTransform(WorkflowMode.ITERATIVE, ""
        + "def third(ctx):\n"
        + "  msg = ''\n"
        + "  for c in ctx.changes.current:\n"
        + "    msg += c.date_time_iso_offset + '\\n'\n"
        + "  ctx.set_message(msg)\n");
    ProcessedChange change = destination.processed.get(1);

    TemporalAccessor actual = DateTimeFormatter.ISO_OFFSET_DATE_TIME.parse(
        change.getChangesSummary().trim());

    // Refers to the same time
    assertThat(actual.getLong(ChronoField.INSTANT_SECONDS))
        .isEqualTo(change.getTimestamp().getLong(ChronoField.INSTANT_SECONDS));

    // With the same time-zone
    assertThat(actual.getLong(ChronoField.OFFSET_SECONDS))
        .isEqualTo(change.getTimestamp().getLong(ChronoField.OFFSET_SECONDS));
  }

  @Test
  public void testMessageTransformerForChangeRequest() throws Exception {
    options.workflowOptions.changeBaseline = "1";
    runWorkflowForMessageTransform(WorkflowMode.CHANGE_REQUEST, /*thirdTransform=*/null);
    ProcessedChange change = Iterables.getOnlyElement(destination.processed);
    assertThat(change.getChangesSummary())
        .isEqualTo(""
            + "CHANGE: third commit (2) by Foo Baz\n"
            + "\n"
            + "BAR = foo\n");
    assertThat(change.getAuthor().toString()).isEqualTo("Someone <someone@somewhere.com>");
  }

  private void runWorkflowForMessageTransform(WorkflowMode mode, @Nullable String thirdTransform)
      throws IOException, RepoException, ValidationException {
    origin.addSimpleChange(0, "first commit")
        .setAuthor(new Author("Foo Bar", "foo@bar.com"))
        .addSimpleChange(1, "second commit")
        .setAuthor(new Author("Foo Baz", "foo@baz.com"))
        .addSimpleChange(2000000000, "third commit");

    options.workflowOptions.lastRevision = "0";
    passThruAuthoring();

    Config config =
        loadConfig(
            ""
                + "def first(ctx):\n"
                + "  msg =''\n"
                + "  for c in ctx.changes.current:\n"
                + "    msg+='CHANGE: %s (%s) by %s\\n' %  (c.message, c.ref, c.author.name)\n"
                + "  ctx.set_message(msg)\n"
                + "def second(ctx):\n"
                + "  ctx.set_message(ctx.message +'\\nBAR = foo\\n')\n"
                + "  ctx.set_author(new_author('Someone <someone@somewhere.com>'))\n"
                + "\n"
                + Strings.nullToEmpty(thirdTransform)
                + "core.workflow(\n"
                + "    name = 'default',\n"
                + "    origin =  testing.origin(),\n"
                + "    authoring = "
                + authoring
                + "\n,"
                + "    destination = testing.destination(),\n"
                + "    mode = '"
                + mode
                + "',\n"
                + "    transformations = [\n"
                + "      first, second"
                + (thirdTransform == null ? "" : ", third")
                + "]\n"
                + ")\n");
    config.getMigration("default").run(workdir, ImmutableList.of("2"));
  }

  @Test
  public void testNullDestination() throws Exception {
    assertThrows(
        ValidationException.class,
        () ->
            loadConfig(
                ""
                    + "core.workflow(\n"
                    + "    name = 'foo',\n"
                    + "    authoring = "
                    + authoring
                    + "\n,"
                    + "    origin = testing.origin(),\n"
                    + ")\n"));
    console()
        .assertThat()
        .onceInLog(MessageType.ERROR, ".*missing 1 required named argument: destination.*");
  }

  @Test
  public void testNoNestedSequenceProgressMessage() throws Exception {
    Transformation transformation = ((Workflow<?, ?>) loadConfig(""
        + "core.workflow(\n"
        + "    name = 'default',\n"
        + "    authoring = " + authoring + "\n,"
        + "    origin = testing.origin(),\n"
        + "    destination = testing.destination(),\n"
        + "    transformations = ["
        + "        core.transform("
        + "             ["
        + "                 core.transform("
        + "                     ["
        + "                         core.move('foo', 'bar'),"
        + "                         core.move('bar', 'foo')"
        + "                     ],"
        + "                     reversal = [],"
        + "                 )"
        + "             ],"
        + "             reversal = []"
        + "        )\n"
        + "    ],"
        + ")\n").getMigration("default")).getTransformation();

    Files.write(workdir.resolve("foo"), new byte[0]);
    transformation.transform(TransformWorks.of(workdir, "message", console()));

    // Check that we don't nest sequence progress messages
    console().assertThat().onceInLog(MessageType.PROGRESS, "^\\[ 1/2\\] Transform Moving foo");
    console().assertThat().onceInLog(MessageType.PROGRESS, "^\\[ 2/2\\] Transform Moving bar");
  }

  @Test
  public void testFailWithNoopFunc() throws Exception {
    Transformation transformation = ((Workflow<?, ?>) loadConfig(""
        + "def fail_test(ctx):\n"
        + "  core.fail_with_noop('Hello, this is empty!')\n"
        + ""
        + "core.workflow(\n"
        + "    name = 'default',\n"
        + "    authoring = " + authoring + "\n,"
        + "    origin = testing.origin(),\n"
        + "    destination = testing.destination(),\n"
        + "    transformations = [fail_test],"
        + ")\n").getMigration("default")).getTransformation();

    EmptyChangeException e =
        assertThrows(
            EmptyChangeException.class,
            () -> transformation.transform(TransformWorks.of(workdir, "message", console())));
    assertThat(e).hasMessageThat().contains("Hello, this is empty!");
  }

  @Test
  public void testWorkflowDefinedInParentConfig() throws Exception {
    Workflow<?, ?> wf = ((Workflow<?, ?>) skylark.loadConfig(
        new MapConfigFile(
            ImmutableMap.of(
                "foo.bara.sky", (""
                    + "def foo_wf(name):\n"
                    + "  core.workflow(\n"
                    + "      name = 'default',\n"
                    + "      authoring = " + authoring + "\n,"
                    + "      origin = testing.origin(),\n"
                    + "      destination = testing.destination(),\n"
                    + ")\n"
                    + "").getBytes(UTF_8),
                "copy.bara.sky", (""
                    + "load('foo', 'foo_wf')\n"
                    + "foo_wf('default')\n"
                    + "").getBytes(UTF_8)), "copy.bara.sky")).getMigration("default"));

    assertThat(wf.getName()).isEqualTo("default");
  }

  @Test
  public void testNonFreezeParentDynamicFunction() throws Exception {
    origin.singleFileChange(0, "one commit", "foo.txt", "1");
    Workflow<?, ?> wf = ((Workflow<?, ?>) skylark.loadConfig(
        new MapConfigFile(
            ImmutableMap.of(
                "foo.bara.sky", (""
                    + "def _dynamic_foo(ctx):\n"
                    + "  for f in ctx.run(glob(['**'])):\n"
                    + "    if f.attr.size > 10:\n"
                    + "      ctx.console.info('Hello! this is function!')\n"
                    + "\n"
                    + "def dynamic_foo():\n"
                    + "  return [_dynamic_foo]\n"
                    + "").getBytes(UTF_8),
                "copy.bara.sky", (""
                    + "load('foo', 'dynamic_foo')\n"
                    + "transformations = dynamic_foo()\n"
                    + "core.workflow(\n"
                    + "    name = 'default',\n"
                    + "    authoring = " + authoring + "\n,"
                    + "    origin = testing.origin(),\n"
                    + "    destination = testing.destination(),\n"
                    + "    transformations = transformations,\n"
                    + ")\n"
                    + "").getBytes(UTF_8)), "copy.bara.sky")).getMigration("default"));

    wf.run(workdir, ImmutableList.of("HEAD"));
  }


  @Test
  public void testDynamicTransformThrowingRepoException() throws Exception {
    SkylarkTestExecutor exec = skylark.withStaticModules(ImmutableSet.of(ThrowingCallable.class));
    origin.singleFileChange(0, "one commit", "foo.txt", "1");

    Workflow<?, ?> wf = ((Workflow<?, ?>) exec.loadConfig(
        new MapConfigFile(
            ImmutableMap.of(
                "copy.bara.sky", (""
                    + "def dynamic_foo(ctx):\n"
                    + "  dynamic_test.throw_repo()\n"
                    + ""
                    + "core.workflow(\n"
                    + "    name = 'default',\n"
                    + "    authoring = " + authoring + "\n,"
                    + "    origin = testing.origin(),\n"
                    + "    destination = testing.destination(),\n"
                    + "    transformations = [dynamic_foo],\n"
                    + ")\n"
                    + "").getBytes(UTF_8)), "copy.bara.sky")).getMigration("default"));

    RepoException expected =
        assertThrows(RepoException.class, () -> wf.run(workdir, ImmutableList.of("HEAD")));
    assertThat(expected).hasMessageThat().contains("Oh noes");
  }

  @StarlarkBuiltin(name = "dynamic_test", documented = false, doc = "Just a Test.")
  public static class ThrowingCallable implements StarlarkValue {

    @SuppressWarnings("unused")
    @StarlarkMethod(
        name = "throw_repo",
        documented = false,
        doc = "Throw repo exception.")
    public String throwRepoException() throws RepoException {
      throw new RepoException("Oh noes");
    }

    @SuppressWarnings("unused")
    @StarlarkMethod(
        name = "use_jj_repo",
        documented = false,
        doc = "Initializes and verifies the workflow's jj repository.",
        parameters = {@Param(name = "ctx")})
    public void useJjRepo(TransformWork work) throws RepoException, ValidationException {
      assertThat(work.getJjRepository()).isSameInstanceAs(work.getJjRepository());
    }

    @SuppressWarnings("unused")
    @StarlarkMethod(
        name = "print_destination_files",
        documented = false,
        doc = "Prints the workflow's destination_files glob.",
        parameters = {@Param(name = "ctx")})
    public void printDestinationFiles(TransformWork work) throws ValidationException {
      work.getConsole().info("destination_files: " + work.getDestinationFiles());
    }

    @SuppressWarnings("unused")
    @StarlarkMethod(
        name = "print_primary_pass",
        documented = false,
        doc = "Prints whether the workflow is running its primary pass.",
        parameters = {@Param(name = "ctx")})
    public void printPrimaryPass(TransformWork work) {
      work.getConsole().info("is_primary_pass: " + work.isPrimaryPass());
    }
  }

  @Test
  public void mergeImport_baselineTransformWork_isPrimaryPassFalse() throws Exception {
    skylark =
        new SkylarkTestExecutor(options).withStaticModules(ImmutableSet.of(ThrowingCallable.class));
    mergeImport =
        """
        core.merge_import_config(
          package_path = "",
        )\
        """;
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    Path testDir = Files.createTempDirectory("baseline");

    Path o1 = Files.createDirectories(testDir.resolve("o1"));
    writeFile(o1, "dir/foo.txt", "foo");
    origin.addChange(0, o1, "change 1", /* matchesGlob= */ true);
    workflow.run(workdir, ImmutableList.of("HEAD"));

    transformations = ImmutableList.of("lambda ctx: dynamic_test.print_primary_pass(ctx)");
    workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    Path o2 = Files.createDirectories(testDir.resolve("o2"));
    writeFile(o2, "dir/foo.txt", "foofoo");
    origin.addChange(1, o2, "change 2", /* matchesGlob= */ true);
    workflow.run(workdir, ImmutableList.of("HEAD"));

    console().assertThat().onceInLog(MessageType.INFO, "^is_primary_pass: true$");
    console()
        .assertThat()
        .onceInLog(MessageType.INFO, "^Migrating baseline for diff: is_primary_pass: false$");
  }

  @Test
  public void smartPrune_baselineTransformWork_isPrimaryPassFalse() throws Exception {
    skylark =
        new SkylarkTestExecutor(options).withStaticModules(ImmutableSet.of(ThrowingCallable.class));
    smartPrune = true;
    FileSystem fileSystem = Jimfs.newFileSystem();
    Path base1 = Files.createTempDirectory(fileSystem.getPath("/"), "base");
    writeFile(base1, "file.txt", "foo");
    origin.addChange(
        0,
        base1,
        String.format("Base\n\n%s=42", destination.getLabelNameWhenOrigin()),
        /* matchesGlob= */ true);
    Path base2 = Files.createTempDirectory(fileSystem.getPath("/"), "base");
    writeFile(base2, "file.txt", "bar");
    origin.addChange(1, base2, "Change", /* matchesGlob= */ true);

    transformations = ImmutableList.of("lambda ctx: dynamic_test.print_primary_pass(ctx)");
    Workflow<?, ?> workflow = skylarkWorkflow("default", WorkflowMode.CHANGE_REQUEST);
    workflow.run(workdir, ImmutableList.of("HEAD"));

    console().assertThat().onceInLog(MessageType.INFO, "^is_primary_pass: true$");
    console()
        .assertThat()
        .onceInLog(MessageType.INFO, "^Migrating baseline for diff: is_primary_pass: false$");
  }

  @Test
  public void importAndTransformRevision_baselineTransformWork_isPrimaryPassFalse()
      throws Exception {
    skylark =
        new SkylarkTestExecutor(options).withStaticModules(ImmutableSet.of(ThrowingCallable.class));
    Path testDir = Files.createTempDirectory("regen");
    Path o1 = Files.createDirectories(testDir.resolve("o1"));
    writeFile(o1, "foo.txt", "foo");
    origin.addChange(0, o1, "change 1", /* matchesGlob= */ true);
    transformations = ImmutableList.of("lambda ctx: dynamic_test.print_primary_pass(ctx)");
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);
    DummyRevision rev = origin.resolve(null);

    // skylarkWorkflow returns a wildcard Workflow, but the test origin always produces
    // DummyRevisions, so the cast is safe.
    @SuppressWarnings("unchecked")
    Workflow<DummyRevision, Revision> typedWorkflow = (Workflow<DummyRevision, Revision>) workflow;
    var _ =
        typedWorkflow
            .newRunHelper(workdir, rev, "HEAD", e -> {})
            .importAndTransformRevision(console(), null, rev, null);

    console()
        .assertThat()
        .onceInLog(MessageType.INFO, "^Migrating baseline for diff: is_primary_pass: false$");
  }

  @Test
  public void jjPatchOnBaselineAndRebase_withMergeImportBoolean_failsToLoad() {
    mergeImport = "True";
    transformations =
        ImmutableList.of(
            "jj.patch_on_baseline_and_rebase(transformations = [patch.apply(patches = [])],"
                + " baseline_reconstruction_method = 'REVERSE_APPLY')");

    ValidationException e =
        assertThrows(ValidationException.class, () -> skylarkWorkflow("default", SQUASH));
    assertThat(e)
        .hasMessageThat()
        .contains(
            "jj.patch_on_baseline_and_rebase cannot be used with merge_import. Remove one or the"
                + " other.");
  }

  @Test
  public void jjPatchOnBaselineAndRebase_withMergeImportConfig_failsToLoad() {
    mergeImport = "core.merge_import_config(package_path = '')";
    transformations =
        ImmutableList.of(
            "jj.patch_on_baseline_and_rebase(transformations = [patch.apply(patches = [])],"
                + " baseline_reconstruction_method = 'REVERSE_APPLY')");

    ValidationException e =
        assertThrows(ValidationException.class, () -> skylarkWorkflow("default", SQUASH));
    assertThat(e)
        .hasMessageThat()
        .contains(
            "jj.patch_on_baseline_and_rebase cannot be used with merge_import. Remove one or the"
                + " other.");
  }

  @Test
  public void jjPatchOnBaselineAndRebase_nestedInCoreTransformWithMergeImport_failsToLoad() {
    mergeImport = "True";
    transformations =
        ImmutableList.of(
            "core.transform([jj.patch_on_baseline_and_rebase(transformations ="
                + " [patch.apply(patches = [])], baseline_reconstruction_method ="
                + " 'REVERSE_APPLY')], reversal ="
                + " [core.replace('b', 'a')])");

    ValidationException e =
        assertThrows(ValidationException.class, () -> skylarkWorkflow("default", SQUASH));
    assertThat(e)
        .hasMessageThat()
        .contains(
            "jj.patch_on_baseline_and_rebase cannot be used with merge_import. Remove one or the"
                + " other.");
  }

  @Test
  public void jjPatchOnBaselineAndRebase_withSmartPrune_failsToLoad() {
    smartPrune = true;
    transformations =
        ImmutableList.of(
            "jj.patch_on_baseline_and_rebase(transformations = [patch.apply(patches = [])],"
                + " baseline_reconstruction_method = 'REVERSE_APPLY')");

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> skylarkWorkflow("default", WorkflowMode.CHANGE_REQUEST));
    assertThat(e)
        .hasMessageThat()
        .contains(
            "jj.patch_on_baseline_and_rebase cannot be used with smart_prune. Remove one or the"
                + " other.");
  }

  @Test
  public void nonJjMergeImportConfig_stillLoads() throws Exception {
    mergeImport = "core.merge_import_config(package_path = '')";
    transformations = ImmutableList.of("core.replace('a', 'b')");

    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);
    assertThat(workflow.isMergeImport()).isTrue();
  }

  @Test
  public void mergeImport_baselineTransformWork_hasDestinationFiles() throws Exception {
    skylark =
        new SkylarkTestExecutor(options).withStaticModules(ImmutableSet.of(ThrowingCallable.class));
    mergeImport =
        """
        core.merge_import_config(
          package_path = "",
        )\
        """;
    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    Path testDir = Files.createTempDirectory("baseline");

    Path o1 = Files.createDirectories(testDir.resolve("o1"));
    writeFile(o1, "dir/foo.txt", "foo");
    origin.addChange(0, o1, "change 1", /* matchesGlob= */ true);
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // The second import uses the first origin change as the merge_import baseline, so the
    // transformations also run on a baseline checkout.
    transformations =
        ImmutableList.of("lambda ctx: dynamic_test.print_destination_files(ctx)");
    workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    Path o2 = Files.createDirectories(testDir.resolve("o2"));
    writeFile(o2, "dir/foo.txt", "foofoo");
    origin.addChange(1, o2, "change 2", /* matchesGlob= */ true);
    workflow.run(workdir, ImmutableList.of("HEAD"));

    console()
        .assertThat()
        .onceInLog(
            MessageType.INFO, "Migrating baseline for diff: destination_files: .*");
  }

  @Test
  public void nonReversibleButCheckReverseSet() throws Exception {
    origin
        .singleFileChange(0, "one commit", "foo.txt", "1")
        .singleFileChange(1, "one commit", "test.txt", "1\nTRANSFORMED42");
    Workflow<?, ?> workflow = changeRequestWorkflow("0");
    ValidationException e =
        assertThrows(ValidationException.class, () -> workflow.run(workdir, ImmutableList.of("1")));
    assertThat(e).hasMessageThat().isEqualTo("Workflow 'default' is not reversible");
    console()
        .assertThat()
        .onceInLog(MessageType.PROGRESS, "Checking that the transformations can be reverted");
  }

  @Test
  public void testReverseMetadata() throws IOException, ValidationException, RepoException {
    origin.singleFileChange(0, "one commit", "foo.txt", "1");

    String config = ""
        + "def forward(ctx):\n"
        + "  ctx.set_message('modified message')\n"
        + "def reverse(ctx):\n"
        + "  if ctx.message != 'modified message':\n"
        + "    ctx.console.error('Expecting \"modified message\": '+ ctx.message)\n"
        + "core.workflow(\n"
        + "    name = 'default',\n"
        + "    origin = testing.origin(),\n"
        + "    destination = testing.destination(),\n"
        + "    transformations = [core.transform([forward], reversal=[reverse])],\n"
        + "    authoring = " + authoring + ",\n"
        + "    reversible_check = True,\n"
        + ")\n";
    loadConfig(config).getMigration("default").run(workdir, ImmutableList.of());
  }

  @Test
  public void testSkylarkTransformParams() throws Exception {
    origin.singleFileChange(0, "one commit", "foo.txt", "1");

    String config = ""
        + "def _test_impl(ctx):\n"
        + "  ctx.set_message("
        + "    ctx.message + ctx.params['name'] + str(ctx.params['number']) + '\\n')\n"
        + "\n"
        + "def test(name, number = 2):\n"
        + "  return core.dynamic_transform(impl = _test_impl,\n"
        + "                           params = { 'name': name, 'number': number})\n"
        + "\n"
        + "core.workflow(\n"
        + "  name = 'default',\n"
        + "  origin = testing.origin(),\n"
        + "  destination = testing.destination(),\n"
        + "  transformations = [\n"
        + "    metadata.replace_message(''),\n"
        + "    test('example'),\n"
        + "    test('other', 42),\n"
        + "  ],\n"
        + "  authoring = " + authoring + ",\n"
        + ")\n";
    loadConfig(config).getMigration("default").run(workdir, ImmutableList.of());
    assertThat(Iterables.getOnlyElement(destination.processed).getChangesSummary())
        .isEqualTo(
            """
            example2
            other42
            """);
  }

  @Test
  public void testOnFinishHook() throws Exception {
    origin.singleFileChange(0, "one commit", "foo.txt", "1",
        ImmutableListMultimap.of("FOO", "BAR"));

    String config =
        "def _test_impl(ctx):\n"
            + "  for effect in ctx.effects:\n"
            + "    ctx.origin.message(effect.origin_refs[0].ref + ' created ' +"
            + " effect.destination_ref.id + ' ' + ctx.params['name'] + str(ctx.params['number']))\n"
            + "    ctx.destination.message(effect.origin_refs[0].ref + ' created ' +"
            + " effect.destination_ref.id + ' ' + ctx.params['name'] + str(ctx.params['number']))\n"
            + "\n"
            + "def other(ctx):\n"
            + "  ctx.origin.message('constant')\n"
            + "  ctx.destination.message('constant')\n"
            + "\n"
            + "def test(name, number = 2):\n"
            + "  return core.action(impl = _test_impl,\n"
            + "                               params = { 'name': name, 'number': number})\n"
            + "\n"
            + "def template(ctx):\n"
            + "  ctx.origin.message(ctx.template_fill('${FOO}'))\n"
            + "\n"
            + "core.workflow(\n"
            + "  name = 'default',\n"
            + "  origin = testing.origin(),\n"
            + "  destination = testing.destination(),\n"
            + "  transformations = [],\n"
            + "  authoring = "
            + authoring
            + ",\n"
            + "  after_migration = [test('example'), test('other', 42), other]"
            + ")\n";
    loadConfig(config).getMigration("default").run(workdir, ImmutableList.of());
    assertThat(origin.getEndpoint().getMessages())
        .containsExactly("0 created destination/1 example2",
            "0 created destination/1 other42",
            "constant");
    assertThat(destination.getEndpoint().getMessages())
        .containsExactly("0 created destination/1 example2",
            "0 created destination/1 other42",
            "constant");
  }

  @Test
  public void testCliLabelsInAfterMigration() throws Exception {
    origin.singleFileChange(0, "one commit", "foo.txt", "1");
    options.setLabels(ImmutableMap.of("foo", "label_bar"));

    String config = ""
        + "def _test_impl(ctx):\n"
        + "  for effect in ctx.effects:\n"
        + "    ctx.origin.message(ctx.cli_labels['foo'])\n"
        + "\n"
        + "def test():\n"
        + "  return core.action(impl = _test_impl,\n"
        + "                               params = {})\n"
        + "\n"
        + "core.workflow(\n"
        + "  name = 'default',\n"
        + "  origin = testing.origin(),\n"
        + "  destination = testing.destination(),\n"
        + "  transformations = [],\n"
        + "  authoring = " + authoring + ",\n"
        + "  after_migration = [test()]"
        + ")\n";
    loadConfig(config).getMigration("default").run(workdir, ImmutableList.of());
    assertThat(origin.getEndpoint().getMessages())
        .containsExactly("label_bar");
  }

  @Test
  public void testAfterAllMigrations1() throws Exception {
    checkAfterAllMigrations("1", ITERATIVE);
    assertThat(destination.getEndpoint().messages).containsExactly(
        "after [\"CREATED destination/1\"]",
        "after_all [\"CREATED destination/1\"]");
  }

  @Test
  public void testAfterAllMigrations2() throws Exception {
    checkAfterAllMigrations("3", ITERATIVE);
    assertThat(destination.getEndpoint().messages).containsExactly(
        "after [\"CREATED destination/1\"]",
        "after [\"CREATED destination/2\"]",
        "after [\"CREATED destination/3\"]",
        "after_all [\"CREATED destination/1\","
            + " \"CREATED destination/2\","
            + " \"CREATED destination/3\"]");
  }

  @Test
  public void testAfterAllMigrations3() throws Exception {
    checkAfterAllMigrations("3", SQUASH);
    assertThat(destination.getEndpoint().messages).containsExactly(
        "after [\"CREATED destination/1\"]",
        "after_all [\"CREATED destination/1\"]");
  }

  private void checkAfterAllMigrations(String rev, WorkflowMode mode) throws Exception {
    origin.singleFileChange(0, "base commit", "foo.txt", "0");
    DummyRevision base = origin.resolve("HEAD");
    origin.singleFileChange(1, "first commit", "foo.txt", "1");
    origin.singleFileChange(2, "second commit", "foo.txt", "2");
    origin.singleFileChange(3, "third commit", "foo.txt", "3");

    String config = ""
        + "def after_all(ctx):\n"
        + "  ctx.destination.message('after_all '"
        + " + str([e.type + ' ' + e.destination_ref.id for e in ctx.effects]))\n"
        + "def after(ctx):\n"
        + "  ctx.destination.message('after '"
        + " + str([e.type + ' ' + e.destination_ref.id for e in ctx.effects]))\n"
        + "\n"
        + "core.workflow(\n"
        + "  name = 'default',\n"
        + "  origin = testing.origin(),\n"
        + "  destination = testing.destination(),\n"
        + "  transformations = [],\n"
        + "  mode = \"" + mode.name() + "\",\n"
        + "  authoring = " + authoring + ",\n"
        + "  after_migration = [after],\n"
        + "  after_workflow = [after_all]"
        + ")\n";
    options.setLastRevision(base.asString());
    loadConfig(config).getMigration("default").run(workdir, ImmutableList.of(rev));
  }

  @Test
  public void testOnFinishHookCreatesEffects() throws Exception {
    origin.singleFileChange(0, "one commit", "foo.txt", "1");

    String config = ""
        + "def test(ctx):\n"
        + "  origin_refs = [ctx.origin.new_origin_ref('1111')]\n"
        + "  dest_ref = ctx.destination.new_destination_ref(ref = '9999', type = 'some_type')\n"
        + "  ctx.record_effect('New effect', origin_refs, dest_ref)\n"
        + "\n"
        + "core.workflow(\n"
        + "  name = 'default',\n"
        + "  origin = testing.origin(),\n"
        + "  destination = testing.destination(),\n"
        + "  transformations = [],\n"
        + "  authoring = " + authoring + ",\n"
        + "  after_migration = [test]"
        + ")\n";
    loadConfig(config).getMigration("default").run(workdir, ImmutableList.of());

    assertThat(eventMonitor.changeMigrationFinishedEventCount()).isEqualTo(1);
    ChangeMigrationFinishedEvent event =
        Iterables.getOnlyElement(eventMonitor.changeMigrationFinishedEvents);
    assertThat(event.getDestinationEffects()).hasSize(2);
    DestinationEffect firstEffect = event.getDestinationEffects().get(0);
    assertThat(firstEffect.getSummary()).isEqualTo("Change created");
    assertThat(firstEffect.getOriginRefs().get(0).getRef()).isEqualTo("0");
    assertThat(firstEffect.getDestinationRef().getId()).isEqualTo("destination/1");
    DestinationEffect secondEffect = event.getDestinationEffects().get(1);
    assertThat(secondEffect.getSummary()).isEqualTo("New effect");
    assertThat(secondEffect.getType()).isEqualTo(DestinationEffect.Type.UPDATED);
    assertThat(secondEffect.getOriginRefs().get(0).getRef()).isEqualTo("1111");
    assertThat(secondEffect.getDestinationRef().getId()).isEqualTo("9999");
  }

  // Validates that the hook is executed when the workflow throws ValidationException, and that
  // the correct effect is populated
  @Test
  public void testOnFinishHook_error() throws Exception {
    options.testingOptions.destination = new RecordsProcessCallDestination() {
      @Override
      public Writer<Revision> newWriter(WriterContext writerContext) {
        return new RecordsProcessCallDestination.WriterImpl(false) {
          @Override
          public ImmutableList<DestinationEffect> write(TransformResult transformResult,
              Glob destinationFiles, Console console) throws ValidationException {
            throw new ValidationException("Validation exception!");
          }
        };
      }
    };
    verifyHookForException(
        ValidationException.class, DestinationEffect.Type.ERROR, "Validation exception!");
  }

  // Validates that the hook is executed when the workflow throws an exception != VE, and that
  // the correct effect is populated
  @Test
  public void testOnFinishHook_temporaryError() throws Exception {
    options.testingOptions.destination = new RecordsProcessCallDestination() {
      @Override
      public Writer<Revision> newWriter(WriterContext writerContext) {
        return new RecordsProcessCallDestination.WriterImpl(false) {
          @Override
          public ImmutableList<DestinationEffect> write(TransformResult transformResult,
              Glob destinationFiles, Console console) throws RepoException {
            throw new RepoException("Repo exception!");
          }
        };
      }
    };
    verifyHookForException(
        RepoException.class, DestinationEffect.Type.TEMPORARY_ERROR, "Repo exception!");
  }

  @Test
  public void testOnFinishHook_missingPreconditionException() throws Exception {
    origin.setResolveException(
        new MissingPreconditionException("Missing required approvals!", ImmutableList.of("12345")));

    String config =
        ""
            + "def test(ctx):\n"
            + "  for effect in ctx.effects:\n"
            + "    ctx.origin.message(\n"
            + "        'hook called: type=' + effect.type\n"
            + "        + ', summary=' + effect.summary\n"
            + "        + ', origin_ref=' + effect.origin_refs[0].ref\n"
            + "        + ', revision=' + str(ctx.revision))\n"
            + "\n"
            + "core.workflow(\n"
            + "  name = 'default',\n"
            + "  origin = testing.origin(),\n"
            + "  destination = testing.destination(),\n"
            + "  transformations = [],\n"
            + "  authoring = "
            + authoring
            + ",\n"
            + "  after_workflow = [test]\n"
            + ")\n";

    Migration migration = loadConfig(config).getMigration("default");
    MissingPreconditionException expected =
        assertThrows(
            MissingPreconditionException.class,
            () -> migration.run(workdir, ImmutableList.of("12345")));
    assertThat(expected).hasMessageThat().contains("Missing required approvals!");

    assertThat(origin.getEndpoint().getMessages())
        .containsExactly(
            "hook called: type=INSUFFICIENT_APPROVALS, summary=Missing required approvals!,"
                + " origin_ref=12345, revision=None");
  }

  private <T extends Exception> void verifyHookForException(
      Class<T> expectedExceptionType,
      DestinationEffect.Type expectedEffectType,
      String expectedErrorMsg)
      throws IOException, ValidationException, RepoException {
    origin.singleFileChange(0, "one commit", "foo.txt", "1");

    String config = ""
        + "def test(ctx):\n"
        + "  origin_refs = [ctx.origin.new_origin_ref('1111')]\n"
        + "  dest_ref = ctx.destination.new_destination_ref(ref = '9999', type = 'some_type')\n"
        + "  ctx.record_effect('New effect', origin_refs, dest_ref)\n"
        + "\n"
        + "core.workflow(\n"
        + "  name = 'default',\n"
        + "  origin = testing.origin(),\n"
        + "  destination = testing.destination(),\n"
        + "  transformations = [],\n"
        + "  authoring = " + authoring + ",\n"
        + "  after_migration = [test]"
        + ")\n";
    try {
      loadConfig(config).getMigration("default").run(workdir, ImmutableList.of());
      fail();
    } catch (Exception expected) {
      if (!expectedExceptionType.isInstance(expected)) {
        throw expected;
      }
      assertThat(expected).hasMessageThat().contains(expectedErrorMsg);
    }

    assertThat(eventMonitor.changeMigrationFinishedEventCount()).isEqualTo(1);
    ChangeMigrationFinishedEvent event =
        Iterables.getOnlyElement(eventMonitor.changeMigrationFinishedEvents);
    assertThat(event.getDestinationEffects()).hasSize(2);
    DestinationEffect firstEffect = event.getDestinationEffects().get(0);
    assertThat(firstEffect.getType()).isEqualTo(expectedEffectType);
    assertThat(firstEffect.getSummary()).isEqualTo("Errors happened during the migration");
    assertThat(firstEffect.getErrors()).contains(expectedErrorMsg);
    // Effect from the hook is also created
    DestinationEffect secondEffect = event.getDestinationEffects().get(1);
    assertThat(secondEffect.getSummary()).isEqualTo("New effect");
    assertThat(secondEffect.getType()).isEqualTo(DestinationEffect.Type.UPDATED);
    assertThat(secondEffect.getOriginRefs().get(0).getRef()).isEqualTo("1111");
    assertThat(secondEffect.getDestinationRef().getId()).isEqualTo("9999");
  }

  @Test
  @SuppressWarnings("AssertThrowsMinimizer")
  public void testOnFinishHookDoesNotReturnResult() throws Exception {
    origin.singleFileChange(0, "one commit", "foo.txt", "1");

    String config = ""
        + "def _test_impl(ctx):\n"
        + "  return 'foo'\n"
        + "\n"
        + "def test(name, number = 2):\n"
        + "  return core.action(impl = _test_impl,\n"
        + "                               params = { 'name': name, 'number': number})\n"
        + "\n"
        + "core.workflow(\n"
        + "  name = 'default',\n"
        + "  origin = testing.origin(),\n"
        + "  destination = testing.destination(),\n"
        + "  transformations = [],\n"
        + "  authoring = " + authoring + ",\n"
        + "  after_migration = [test('example'), test('other', 42), other]"
        + ")\n";
    ValidationException expected =
        assertThrows(
            ValidationException.class,
            () -> loadConfig(config).getMigration("default").run(workdir, ImmutableList.of()));
    assertThat(expected).hasMessageThat().contains("Error loading config file");
  }

  @Test
  public void testDryRun() throws Exception {
    options.general.dryRunMode = true;
    checkDryRun(ImmutableList.of());
  }

  @Test
  public void testDryRun_false() throws Exception {
    options.general.dryRunMode = false;
    ValidationException ignored =
        assertThrows(ValidationException.class, () -> checkDryRun(ImmutableList.of()));
    assertThat(ignored)
        .hasMessageThat()
        .contains("Error while executing the skylark transformation other");
  }

  @Test
  public void testDryRun_false_configError() throws Exception {
    options.general.dryRunMode = false;
    ValidationException ignored =
        assertThrows(ValidationException.class, () -> checkDryRunBadConfig(ImmutableList.of()));

    // even though the hooks migration failed, the original config error is still thrown
    assertThat(ignored)
        .hasMessageThat()
        .containsMatch(
            "Transformation 'Replace\\{before=fooo, after=bar, regexGroups=\\{\\}, firstOnly=false,"
                + " multiline=false, path=glob\\(include = \\[\"\\*\\*\"\\]\\),"
                + " patternsToIgnore=\\[\\], location=copy\\.bara\\.sky:[0-9]+:[0-9]+\\}' was a"
                + " no-op because it didn't change any of the matching files\\.");

    assertThat(ignored.getSuppressed()[0])
        .hasMessageThat()
        .containsMatch(
            "Error while executing the skylark transformation other: Traceback \\(most"
                + " recent call last\\):");

    assertThat(ignored.getSuppressed()[0]).hasCauseThat().isNull();
  }

  @Test
  public void testDryRun_no_changes() throws Exception {
    options.general.dryRunMode = true;
    options.setForce(true);
    options.setLastRevision("0");
    checkDryRun(ImmutableList.of("0"));
  }

  private void checkDryRun(ImmutableList<String> refs)
      throws IOException, RepoException, ValidationException {
    origin.singleFileChange(0, "one commit", "foo.txt", "1");
    String config = ""
        + "def other(ctx):\n"
        + "  a = 3 + 'cannot add int to string!'\n"
        + "\n"
        + "core.workflow(\n"
        + "  name = 'default',\n"
        + "  origin = testing.origin(),\n"
        + "  destination = testing.destination(),\n"
        + "  transformations = [],\n"
        + "  authoring = " + authoring + ",\n"
        + "  after_migration = [other]"
        + ")\n";

    try {
      loadConfig(config).getMigration("default").run(workdir, refs);
    } finally {
      assertThat(destination.processed.get(0).isDryRun()).isEqualTo(options.general.dryRunMode);
    }
  }

  private void checkDryRunBadConfig(ImmutableList<String> refs)
      throws IOException, RepoException, ValidationException {
    origin.singleFileChange(0, "one commit", "foo.txt", "1");
    String config =
        ""
            + "def other(ctx):\n"
            + "  a = 3 + 'cannot add int to string!'\n"
            + "\n"
            + "core.workflow(\n"
            + "  name = 'default',\n"
            + "  origin = testing.origin(),\n"
            + "  destination = testing.destination(),\n"
            + "  transformations = [core.replace(\"fooo\", \"bar\")],\n"
            + "  authoring = "
            + authoring
            + ",\n"
            + "  after_migration = [other]"
            + ")\n";

    loadConfig(config).getMigration("default").run(workdir, refs);
  }

  @Test
  public void testReversibleInsideGit() throws IOException, ValidationException, RepoException {
    origin.singleFileChange(0, "one commit", "foo.txt", "foo\nbaz\n");

    GitRepository.newRepo(/* verbose= */ true, workdir, getGitEnv()).init();
    Path subdir = Files.createDirectory(workdir.resolve("subdir"));
    String config = ""
        + "core.workflow(\n"
        + "    name = 'default',\n"
        + "    origin = testing.origin(),\n"
        + "    destination = testing.destination(),\n"
        + "    transformations = [core.transform(\n"
        + "       [core.replace('foo', 'bar')], reversal=[core.replace('bar', 'foo')])],\n"
        + "    authoring = " + authoring + ",\n"
        + "    reversible_check = True,\n"
        + ")\n";
    Migration workflow = loadConfig(config).getMigration("default");
    // Should not throw.
    workflow.run(subdir, ImmutableList.of());
  }

  @Test
  public void errorWritingFileThatDoesNotMatchDestinationFiles() throws Exception {
    destinationFiles = "glob(['foo*'], exclude = ['foo42'])";
    transformations = ImmutableList.of();

    origin.singleFileChange(/*timestamp=*/44, "one commit", "bar.txt", "1");
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);

    NotADestinationFileException thrown =
        assertThrows(
            NotADestinationFileException.class,
            () -> workflow.run(workdir, ImmutableList.of(HEAD)));
    assertThat(thrown).hasMessageThat().contains("[bar.txt]");
  }

  @Test
  public void errorWritingMultipleFilesThatDoNotMatchDestinationFiles() throws Exception {
    // 'foo42' is like a file that is expected to be in the destination but not
    // originating from the origin repo (e.g. a metadata file specific to one repo type).
    // In this example, though, the file is copied from the origin, hence an error.
    destinationFiles = "glob(['foo*'], exclude = ['foo42'])";
    transformations = ImmutableList.of();

    Path originDir = Files.createTempDirectory("change1");
    Files.write(originDir.resolve("bar"), new byte[]{});
    Files.write(originDir.resolve("foo_included"), new byte[]{});
    Files.write(originDir.resolve("foo42"), new byte[]{});
    origin.addChange(/*timestamp=*/42, originDir, "change1", /*matchesGlob=*/true);
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);

    NotADestinationFileException thrown =
        assertThrows(
            NotADestinationFileException.class,
            () -> workflow.run(workdir, ImmutableList.of(HEAD)));
    assertThat(thrown).hasMessageThat().contains("[bar, foo42]");
  }

  @Test
  public void checkForNonMatchingDestinationFilesAfterTransformations() throws Exception {
    destinationFiles = "glob(['foo*'])";
    options.workflowOptions.ignoreNoop = true;
    transformations = ImmutableList.of("core.move('bar.txt', 'foo53')");

    origin.singleFileChange(/*timestamp=*/44, "commit 1", "bar.txt", "1");
    origin.singleFileChange(/*timestamp=*/45, "commit 2", "foo42", "1");
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);

    workflow.run(workdir, ImmutableList.of(HEAD));
  }

  @Test
  public void changeRequestWithFolderDestinationError() throws Exception {
    origin.singleFileChange(/*timestamp=*/44, "commit 1", "bar.txt", "1");

    Migration migration =
        loadConfig(
                "core.workflow(\n"
                    + "    name = 'foo',\n"
                    + "    origin = testing.origin(),\n"
                    + "    destination = folder.destination(),\n"
                    + "    authoring = "
                    + authoring
                    + ",\n"
                    + "    mode = 'CHANGE_REQUEST',\n"
                    + ")\n")
            .getMigration("foo");
    ValidationException thrown =
        assertThrows(ValidationException.class, () -> migration.run(workdir, ImmutableList.of()));
    assertThat(thrown)
        .hasMessageThat()
        .contains(
            "'CHANGE_REQUEST' is incompatible with destinations that don't support" + " history");
  }

  @Test
  public void checkLastRevStatus_squash() throws Exception {
    checkLastRevStatus(WorkflowMode.SQUASH);
  }

  @Test
  public void checkLastRevStatus_iterative() throws Exception {
    checkLastRevStatus(WorkflowMode.ITERATIVE);
  }

  @Test
  public void checkLastRevStatus_change_request() throws Exception {
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> checkLastRevStatus(WorkflowMode.CHANGE_REQUEST));
    assertThat(e)
        .hasMessageThat()
        .isEqualTo("--check-last-rev-state is not compatible with CHANGE_REQUEST");
  }

  @Test
  public void sameVersionWithDiff() throws Exception {
    Path originPath = Files.createTempDirectory("origin");
    Path destinationPath = Files.createTempDirectory("destination");
    GitRepository origin =
        GitRepository.newRepo(/* verbose= */ true, originPath, getGitEnv()).init();
    GitRepository destination =
        GitRepository.newRepo(/* verbose= */ true, destinationPath, getGitEnv()).init();
    String primaryBranch = origin.getPrimaryBranch();

    String config =
        "core.workflow("
            + "    name = '"
            + "default"
            + "',"
            + String.format(
            "    origin = git.origin( url = 'file://%s', ref = '%s'),\n",
            origin.getWorkTree(), primaryBranch)
            + "    destination = git.destination("
            + "        url = 'file://"
            + destination.getWorkTree()
            + "',\n"
            + "        push = '"
            + primaryBranch
            + "',\n"
            + "    ),\n"
            + "    authoring = "
            + authoring
            + ","
            + "    mode = '"
            + WorkflowMode.ITERATIVE
            + "',"
            + ")\n";

    Files.writeString(originPath.resolve("foo.txt"), "not important");
    origin.add().files("foo.txt").run();
    origin.commit(
        "Foo <foo@bara.com>",
        InstantSource.system().instant().atZone(ZoneId.systemDefault()),
        "not important");
    String firstCommit = origin.parseRef("HEAD");

    options.gitDestination.committerName = "Foo";
    options.gitDestination.committerEmail = "foo@foo.com";
    options.workflowOptions.initHistory = true;
    options.setForce(true);
    destination.simpleCommand("config", "receive.denyCurrentBranch", "ignore");
    loadConfig(config).getMigration("default").run(workdir, ImmutableList.of(firstCommit));

    destination.simpleCommand("checkout", destination.getPrimaryBranch());

    Files.writeString(destinationPath.resolve("bar.txt"), "a bar");
    destination.add().files("bar.txt").run();
    destination.simpleCommand("commit", "-a", "-m", "something different");

    // Fails with empty change exception when importSaveVersion is false
    options.workflowOptions.importSameVersion = true;
    options.setForce(false);
    options.workflowOptions.initHistory = false;
    loadConfig(config).getMigration("default").run(workdir, ImmutableList.of());
    // bar.txt present in because it was reverted
    assertThat(destination.log("HEAD").withLimit(1).includeFiles(true).run().get(0).files())
        .contains("bar.txt");
  }

  @Test
  public void sameVersionAndLastRevNullThrowsVE() throws Exception {
    options.setLastRevision(null);
    options.workflowOptions.importSameVersion = true;
    options.setForce(true);
    options.workflowOptions.initHistory = true;
    origin.addSimpleChange(100);
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);

    ValidationException ve =
        assertThrows(
            ValidationException.class, () -> workflow.run(workdir, ImmutableList.of("HEAD")));

    assertThat(ve)
        .hasMessageThat()
        .contains(
            "Could not process ref. If using --same-version flag, please either (1) check our"
                + " METADATA file to confirm version is properly formatted or (2) also use the"
                + " --last-rev flag to manually specify");
  }

  @Test
  // getMigration returns a wildcard Migration type, requiring an unchecked cast to Info<Revision>.
  @SuppressWarnings("unchecked")
  public void givenLastRevFlagInfoCommandUsesIt() throws Exception {
    Path originPath = Files.createTempDirectory("origin");
    Path destinationPath = Files.createTempDirectory("destination");
    GitRepository origin =
        GitRepository.newRepo(/* verbose= */ true, originPath, getGitEnv()).init();
    GitRepository destination =
        GitRepository.newRepo(/* verbose= */ true, destinationPath, getGitEnv()).init();
    String primaryBranch = origin.getPrimaryBranch();

    String config = "core.workflow("
        + "    name = '" + "default" + "',"
        + String.format("    origin = git.origin( url = 'file://%s', ref = '%s'),\n",
        origin.getWorkTree(), primaryBranch)
        + "    destination = git.destination("
        + "        url = 'file://" + destination.getWorkTree() + "',\n"
        + "    ),\n"
        + "    authoring = " + authoring + ","
        + "    mode = '" + WorkflowMode.ITERATIVE + "',"
        + ")\n";

    Files.writeString(originPath.resolve("foo.txt"), "not important");
    origin.add().files("foo.txt").run();
    origin.commit(
        "Foo <foo@bara.com>",
        InstantSource.system().instant().atZone(ZoneId.systemDefault()),
        "not important");
    origin.tag("1_0_0").run();
    String firstCommit = origin.parseRef("HEAD");

    Files.writeString(destinationPath.resolve("foo.txt"), "not important");
    destination.add().files("foo.txt").run();
    destination.commit(
        "Foo <foo@bara.com>",
        InstantSource.system().instant().atZone(ZoneId.systemDefault()),
        "not important");

    Files.writeString(originPath.resolve("foo.txt"), "foo");
    origin.add().files("foo.txt").run();
    origin.commit(
        "Foo <foo@bara.com>",
        InstantSource.system().instant().atZone(ZoneId.systemDefault()),
        "change1");
    options.setWorkdirToRealTempDir();
    // Pass custom HOME directory so that we run an hermetic test and we
    // can add custom configuration to $HOME/.gitconfig.
    options.setEnvironment(getGitEnv().getEnvironment());
    options.setHomeDir(Files.createTempDirectory("home").toString());
    options.gitDestination.committerName = "Foo";
    options.gitDestination.committerEmail = "foo@foo.com";
    options.workflowOptions.checkLastRevState = true;
    options.setLastRevision(firstCommit);

    Info<Revision> info = (Info<Revision>) loadConfig(config).getMigration("default").getInfo();
    verifyInfo(info, "change1\n");
    assertThat(info.originDescription())
        .valuesForKey("url")
        .containsExactly("file://" + origin.getWorkTree());
    assertThat(info.destinationDescription())
        .valuesForKey("url")
        .containsExactly("file://" + destination.getWorkTree());
    Iterable<MigrationReference<Revision>> refs = info.migrationReferences();
    assertThat(Iterables.getFirst(refs, null).getLastMigrated()
        .associatedLabel(GIT_DESCRIBE_ABBREV)).containsExactly("1_0_0");
    assertThat(
            Iterables.getOnlyElement(info.migrationReferences())
                .getLastMigratedChange()
                .getLabels())
        .valuesForKey(GIT_DESCRIBE_ABBREV)
        .containsExactly("1_0_0");
  }

  @Test

  public void testToFolderFlag() throws Exception {
    Path originPath = Files.createTempDirectory("origin");
    Path destinationPath = Files.createTempDirectory("destination");
    GitRepository origin =
        GitRepository.newRepo(/* verbose= */ true, originPath, getGitEnv()).init();
    GitRepository destination =
        GitRepository.newRepo(/* verbose= */ true, destinationPath, getGitEnv()).init();
    String primaryBranch = origin.getPrimaryBranch();

    String config = "core.workflow("
        + "    name = '" + "default" + "',"
        + String.format("    origin = git.origin( url = 'file://%s', ref = '%s'),\n",
        origin.getWorkTree(), primaryBranch)
        + "    destination = git.destination("
        + "        url = 'file://" + destination.getWorkTree() + "',\n"
        + "    ),\n"
        + "    authoring = " + authoring + ","
        + "    mode = '" + WorkflowMode.ITERATIVE + "',"
        + ")\n";

    Files.writeString(originPath.resolve("foo.txt"), "change");
    origin.add().files("foo.txt").run();
    origin.commit(
        "Foo <foo@bara.com>",
        InstantSource.system().instant().atZone(ZoneId.systemDefault()),
        "not important");

    options.workflowOptions.toFolder = true;
    options.general.squash = true;

    Path localFolder = Files.createTempDirectory("local_folder");
    options.folderDestination.localFolder = localFolder.toString();

    options.setWorkdirToRealTempDir();
    // Pass custom HOME directory so that we run an hermetic test and we
    // can add custom configuration to $HOME/.gitconfig.
    options.setEnvironment(getGitEnv().getEnvironment());
    options.setHomeDir(Files.createTempDirectory("home").toString());
    options.gitDestination.committerName = "Foo";
    options.gitDestination.committerEmail = "foo@foo.com";
    options.workflowOptions.checkLastRevState = true;

    loadConfig(config).getMigration("default").
        run(Files.createTempDirectory("checkout"), ImmutableList.of());

    FileSubjects.assertThatPath(localFolder)
        .containsFile("foo.txt", "change")
        .containsNoMoreFiles();

    assertThrows(CannotResolveRevisionException.class, () -> destination.resolveReference("HEAD"));
  }

  @Test
  @Ignore // TODO(b/110368464) re-enable this test
  public void testHgOriginNoFlags() throws Exception {
    Path originPath = Files.createTempDirectory("origin");
    HgRepository origin = new HgRepository(originPath, true, DEFAULT_TIMEOUT).init();

    Path destinationPath = Files.createTempDirectory("destination");
    GitRepository destRepo = GitRepository
        .newBareRepo(destinationPath, getGitEnv(), true, DEFAULT_TIMEOUT, /*noVerify=*/ false)
        .init();
    String primaryBranch = destRepo.getPrimaryBranch();

    String config = "core.workflow("
        + "    name = 'default',"
        + "    origin = hg.origin( url = 'file://" + origin.getHgDir() + "', ref = 'default'),\n"
        + "    destination = git.destination("
        + "                                  url = 'file://" + destRepo.getGitDir() + "',\n"
        + "                                  fetch = '" + primaryBranch + "',\n"
        + "                                  push = '" + primaryBranch + "',\n"
        + "    ),\n"
        + "    authoring = " + authoring + ","
        + "    mode = '" + WorkflowMode.ITERATIVE + "',"
        + ")\n";

    Files.writeString(originPath.resolve("foo.txt"), "testing foo");
    origin.hg(originPath, "add", "foo.txt");
    origin.hg(originPath, "commit", "-m", "add foo");

    options.gitDestination.committerName = "Foo";
    options.gitDestination.committerEmail = "foo@foo.com";
    options.setWorkdirToRealTempDir();
    options.setHomeDir(Files.createTempDirectory("home").toString());
    options.workflowOptions.initHistory = true;
    Migration workflow = loadConfig(config).getMigration("default");
    workflow.run(workdir, ImmutableList.of());

    ImmutableList<GitLogEntry> destCommits = destRepo.log("HEAD").run();
    assertThat(destCommits).hasSize(1);
    assertThat(destCommits.get(0).body()).contains("add foo");

    Files.writeString(originPath.resolve("bar.txt"), "testing bar");
    origin.hg(originPath, "add", "bar.txt");
    origin.hg(originPath, "commit", "-m", "add bar");

    options.workflowOptions.initHistory = false;
    workflow.run(workdir, ImmutableList.of());

    destCommits = destRepo.log("HEAD").run();
    assertThat(destCommits).hasSize(2);
    assertThat(destCommits.get(0).body()).contains("add bar");
    assertThat(destCommits.get(1).body()).contains("add foo");
  }

  @Test
  // getMigration returns a wildcard Migration type, requiring an unchecked cast to Info<Revision>.
  @SuppressWarnings("unchecked")
  public void testInfoSkipsChangesThatDontAffectOriginPaths() throws Exception {
    originFiles = "glob(['**'], exclude = ['folder/**'])";
    transformations = ImmutableList.of();

    Workflow<?, ?> workflow = iterativeWorkflow(/* previousRef= */ "0");

    origin.singleFileChange(0, "change1", "file.txt", "aaa");
    origin.singleFileChange(1, "change2", "file.txt", "bbb");
    origin.singleFileChange(2, "change3", "folder/foo.txt", "bar");
    origin.singleFileChange(3, "change4", "file.txt", "ccc");

    workflow.run(workdir, ImmutableList.of("1"));

    workflow = iterativeWorkflow(/* previousRef= */ null);

    verifyInfo((Info<Revision>) workflow.getInfo(), "change4");

    workflow.run(workdir, ImmutableList.of("3"));

    // Empty list of changes
    verifyInfo((Info<Revision>) workflow.getInfo());
  }

  @Test
  public void iterativeInitHistory() throws Exception {
    transformations = ImmutableList.of();
    origin.singleFileChange(0, "change 1", "file.txt", "a");
    origin.singleFileChange(1, "change 2", "file.txt", "b");
    origin.singleFileChange(2, "change 3", "file.txt", "c");
    origin.singleFileChange(3, "change 4", "file.txt", "d");
    origin.singleFileChange(4, "change 5", "file.txt", "e");
    options.workflowOptions.initHistory = true;
    skylarkWorkflow("default", ITERATIVE).run(workdir, ImmutableList.of("3"));
    assertThat(Lists.transform(destination.processed, input -> input.getOriginRef().asString()))
        .containsExactly("0", "1", "2", "3")
        .inOrder();
  }

  @Test
  public void iterativeInitHistoryIgnored() throws Exception {
    options.workflowOptions.initHistory = true;

    transformations = ImmutableList.of();
    origin.singleFileChange(0, "change 1", "file.txt", "a");
    origin.singleFileChange(1, "change 2", "file.txt", "b");
    origin.singleFileChange(2, "change 3", "file.txt", "c");
    origin.singleFileChange(3, "change 4", "file.txt", "d");

    skylarkWorkflow("default", ITERATIVE).run(workdir, ImmutableList.of("3"));
    assertThat(Lists.transform(destination.processed, input -> input.getOriginRef().asString()))
        .containsExactly("0", "1", "2", "3")
        .inOrder();

    origin.singleFileChange(4, "change 5", "file.txt", "e");
    origin.singleFileChange(5, "change 6", "file.txt", "f");

    skylarkWorkflow("default", ITERATIVE).run(workdir, ImmutableList.of("5"));
    assertThat(Lists.transform(destination.processed, input -> input.getOriginRef().asString()))
        .containsExactly("0", "1", "2", "3", "4", "5")
        .inOrder();
    console().assertThat().onceInLog(MessageType.WARNING,
        ".*Ignoring --init-history because a previous imported revision '3' was found in "
            + "the destination.*");
  }

  @Test
  public void squashInitHistory() throws Exception {
    transformations = ImmutableList.of();
    origin.singleFileChange(0, "change 1", "file.txt", "a");
    origin.singleFileChange(1, "change 2", "file.txt", "b");
    origin.singleFileChange(2, "change 3", "file.txt", "c");
    origin.singleFileChange(3, "change 4", "file.txt", "d");
    origin.singleFileChange(4, "change 5", "file.txt", "e");
    options.workflowOptions.initHistory = true;
    skylarkWorkflow("default", SQUASH).run(workdir, ImmutableList.of("3"));
    assertThat(Lists.transform(destination.processed, input -> input.getOriginRef().asString()))
        .containsExactly("3");
  }

  @Test
  public void testSquashEmptyChangeWithForceTrue() throws Exception {
    originFiles = "glob(['foo/**'], exclude = ['copy.bara.sky', 'excluded/**'])";
    transformations = ImmutableList.of();
    origin.singleFileChange(0, "change 1", "bar/file.txt", "a");
    options.workflowOptions.initHistory = true;
    skylarkWorkflow("default", SQUASH).run(workdir, ImmutableList.of("0"));
    console().assertThat()
        .onceInLog(MessageType.WARNING,
            "No changes up to 0 match any origin_files. Migrating anyway because of --force");

  }

  @Test
  public void testSquashEmptyChangeWithForceFalse() throws Exception {
    originFiles = "glob(['foo/**'], exclude = ['copy.bara.sky', 'excluded/**'])";
    transformations = ImmutableList.of();
    options.workflowOptions.initHistory = true;
    origin.singleFileChange(0, "change 1", "bar/file.txt", "a");
    options.setForce(false);
    Workflow<?, ?> workflow = skylarkWorkflow("default", SQUASH);
    EmptyChangeException e =
        assertThrows(
            EmptyChangeException.class, () -> workflow.run(workdir, ImmutableList.of("0")));

    assertThat(e)
        .hasMessageThat()
        .contains(
            "No changes up to 0 match any origin_files. "
                + "Use --force if you really want to run the migration anyway (For example if the"
                + " copy.bara.sky file has changed).");
    assertThat(eventMonitor.changeMigrationFinishedEvents).hasSize(1);
    assertThat(eventMonitor.changeMigrationFinishedEvents.get(0).getDestinationEffects())
        .hasSize(1);
    assertThat(
            eventMonitor
                .changeMigrationFinishedEvents
                .get(0)
                .getDestinationEffects()
                .get(0)
                .getType())
        .isEqualTo(DestinationEffect.Type.NOOP);
    assertThat(
            eventMonitor
                .changeMigrationFinishedEvents
                .get(0)
                .getDestinationEffects()
                .get(0)
                .getSummary())
        .isEqualTo("No changes to migrate up to current revision '0'.");
  }

  @Test
  public void changeRequestInitHistory() throws Exception {
    options.workflowOptions.initHistory = true;
    options.general.enableEventMonitor("test", eventMonitor);
    options.general.setConsoleForTest(console());
    Workflow<?, ?> workflow = skylarkWorkflow("default", WorkflowMode.CHANGE_REQUEST);
    ValidationException e =
        assertThrows(ValidationException.class, () -> workflow.run(workdir, ImmutableList.of("")));
    assertThat(e)
        .hasMessageThat()
        .isEqualTo("--init-history is not compatible with CHANGE_REQUEST");
  }

  @Test
  public void testRemoteArchiveOriginThrowsOnUnforcedDowngrade() throws Exception {
    HttpStreamFactory mockTransport = Mockito.mock(HttpStreamFactory.class);
    options.general.setForceForTest(false);
    when(mockTransport.open(any(), isNull()))
        .thenReturn(
            new ByteArrayInputStream(
                BaseEncoding.base64()
                    .decode(
                        "UEsDBAoAAAAAAGptUVQtOwivDAAAAAwAAAAIABw"
                            + "AdGVzdC50eHRVVAkAA0iXDmJIlw5idXgLAAEE"
                            + "Se4JAARTXwEAaGVsbG8gd29ybGQKUEsBAh4DCg"
                            + "AAAAAAam1RVC07CK8MAAAADAAAAAgAGAAAAAAA"
                            + "AQAAAKSBAAAAAHRlc3QudHh0VVQFAANIlw5idX"
                            + "gLAAEESe4JAARTXwEAUEsFBgAAAAABAAEATgAA"
                            + "AE4AAAAAAA==")));
    options.remoteFile.transport = Suppliers.memoize(() -> mockTransport);
    options.workflowOptions.lastRevision = "v2.0.0";

    String config =
        ""
            + "core.workflow("
            + "  name = 'default',"
            + "authoring = "
            + authoring
            + ","
            + "  origin = remotefiles.origin("
            + "    unpack_method = 'ZIP',"
            + "    archive_source = 'https://example.com/archive-${VERSION}.zip',"
            + "    origin_version_selector = core.latest_version("
            + "      format = 'v${n0}.${n1}.${n2}',"
            + "      regex_groups = {"
            + "        'n0': '[0-9]+',"
            + "        'n1': '[0-9]+',"
            + "        'n2': '[0-9]+',"
            + "      },"
            + "    ),"
            + "  ),"
            + "  destination = testing.destination(),"
            + "  origin_files = glob(['**']),"
            + "  destination_files = glob(['**']),"
            + ")"
            + "";

    Migration workflow = loadConfig(config).getMigration("default");

    EmptyChangeException e =
        assertThrows(
            EmptyChangeException.class, () -> workflow.run(workdir, ImmutableList.of("v1.0.0")));

    assertThat(e)
        .hasMessageThat()
        .matches(
            "'v1.0.0' has been already migrated. Use --force if you really want to run the"
                + " migration again \\(For example if the copy.bara.sky file has changed\\).");
    console()
        .assertThat()
        .onceInLog(
            MessageType.WARNING,
            "The incoming ref \\[v1.0.0\\] is not newer than the baseline ref \\[v2.0.0\\]. The"
                + " change response will have no changes generated.");
  }

  @Test
  public void testRemoteArchiveOriginThrowsOnForcedDowngrade() throws Exception {
    HttpStreamFactory mockTransport = Mockito.mock(HttpStreamFactory.class);
    when(mockTransport.open(any(), isNull()))
        .thenReturn(
            new ByteArrayInputStream(
                BaseEncoding.base64()
                    .decode(
                        "UEsDBAoAAAAAAGptUVQtOwivDAAAAAwAAAAIABw"
                            + "AdGVzdC50eHRVVAkAA0iXDmJIlw5idXgLAAEE"
                            + "Se4JAARTXwEAaGVsbG8gd29ybGQKUEsBAh4DCg"
                            + "AAAAAAam1RVC07CK8MAAAADAAAAAgAGAAAAAAA"
                            + "AQAAAKSBAAAAAHRlc3QudHh0VVQFAANIlw5idX"
                            + "gLAAEESe4JAARTXwEAUEsFBgAAAAABAAEATgAA"
                            + "AE4AAAAAAA==")));
    options.remoteFile.transport = Suppliers.memoize(() -> mockTransport);
    options.workflowOptions.lastRevision = "v2.0.0";
    options.general.setForceForTest(true);
    String config =
        ""
            + "core.workflow("
            + "  name = 'default',"
            + "authoring = "
            + authoring
            + ","
            + "  origin = remotefiles.origin("
            + "    unpack_method = 'ZIP',"
            + "    archive_source = 'https://example.com/archive-${VERSION}.zip',"
            + "    origin_version_selector = core.latest_version("
            + "      format = 'v${n0}.${n1}.${n2}',"
            + "      regex_groups = {"
            + "        'n0': '[0-9]+',"
            + "        'n1': '[0-9]+',"
            + "        'n2': '[0-9]+',"
            + "      },"
            + "    ),"
            + "  ),"
            + "  destination = testing.destination(),"
            + "  origin_files = glob(['**']),"
            + "  destination_files = glob(['**']),"
            + ")"
            + "";

    Migration workflow = loadConfig(config).getMigration("default");

    workflow.run(workdir, ImmutableList.of("v1.0.0"));

    assertThat(Iterables.getOnlyElement(destination.processed).getOriginRef().fixedReference())
        .isEqualTo("v1.0.0");
  }

  /**
   * Regression that test that when using git.origin with first_parent = False, if the first parent
   * of a merge is already imported and the merge is a no-op, we detect the import as
   * EmptyChangeException instead of detecting the non-first parent as the change to import
   */
  @Test
  public void testFirstParentAlreadyImportedInNoFirstParent() throws Exception {
    Path originPath = Files.createTempDirectory("origin");
    GitRepository origin =
        GitRepository.newRepo(/* verbose= */ true, originPath, getGitEnv()).init();
    String primaryBranch = origin.getPrimaryBranch();

    options.setForce(false);
    options.workflowOptions.initHistory = true;

    String config = "core.workflow("
        + "    name = 'default',"
        + "    origin = git.origin( url = 'file://" + origin.getWorkTree() + "',\n"
        + "                         ref = '" + primaryBranch + "',\n"
        + "                         first_parent = False),\n"
        + "    destination = testing.destination(),\n"
        + "    authoring = " + authoring + ","
        + "    origin_files = glob(['included/**']),"
        + "    mode = '" + WorkflowMode.SQUASH + "',"
        + ")\n";

    Migration workflow = loadConfig(config).getMigration("default");

    addGitFile(originPath, origin, "included/foo.txt", "");
    GitRevision lastRev = commit(origin, "last_rev");
    workflow.run(workdir, ImmutableList.of());
    assertThat(destination.processed.get(0).getOriginRef()).isEqualTo(lastRev);

    origin.simpleCommand("checkout", "-b", "feature");
    addGitFile(originPath, origin, "included/foo.txt", "SHOULD NOT BE IN PRIMARY");
    commit(origin, "feature commit");
    origin.simpleCommand("revert", "HEAD");
    addGitFile(originPath, origin, "excluded/bar.txt", "don't migrate!");
    commit(origin, "excluded commit");
    origin.simpleCommand("checkout", primaryBranch);
    origin.simpleCommand("merge", "-s", "ours", "feature");
    EmptyChangeException e =
        assertThrows(EmptyChangeException.class, () -> workflow.run(workdir, ImmutableList.of()));
    assertThat(e)
        .hasMessageThat()
        .matches("No changes from " + lastRev.getHash() + " up to .* match any origin_files.*");
  }

  @Test
  public void testCredDescription() throws Exception{
    Path someRoot = Files.createTempDirectory("someRoot");
    Path originPath = someRoot.resolve("origin");
    Files.createDirectories(originPath);

    String config = "core.workflow(\n"
        + "    name = 'default',\n"
        + "    origin = git.origin( url = 'https://copybara.io', "
        + "      credentials = credentials.username_password(\n"
        + "        credentials.static_value('test@example.com'),\n"
        + "        credentials.static_secret('password', 'top_secret'))),\n"
        + "    destination = git.destination( url = 'https://copybara.io', "
        + "      credentials = credentials.username_password(\n"
        + "        credentials.static_value('test@example.com'),\n"
        + "        credentials.static_secret('password', 'top_secret'))),\n"
        + "    authoring = " + authoring + ",\n"
        + "    origin_files = glob(['included/**']),\n"
        + "    mode = 'SQUASH',\n"
        + "    transformations = ["
        + "metadata.add_header('Resolved revision is ${GIT_DESCRIBE_REQUESTED_VERSION}"
        + " and change revision is ${GIT_DESCRIBE_CHANGE_VERSION}')]"
        + ")\n";


    Workflow<?, ?> workflow = (Workflow) loadConfig(config).getMigration("default");
    assertThat(workflow.getCredentialDescription().get(0))
        .valuesForKey("endpoint")
        .containsExactly("origin");
    assertThat(workflow.getCredentialDescription().get(2))
        .valuesForKey("endpoint")
        .containsExactly("destination");
  }

  private GitRevision commit(GitRepository origin, String msg)
      throws RepoException, ValidationException {
    origin.commit(
        "Foo <foo@bara.com>", InstantSource.system().instant().atZone(ZoneId.systemDefault()), msg);
    return origin.resolveReference("HEAD");
  }

  private void addGitFile(Path originPath, GitRepository origin, String path, String content)
      throws IOException, RepoException {
    Files.createDirectories(originPath.resolve(path).getParent());
    Files.writeString(originPath.resolve(path), content);
    origin.add().files(path).run();
  }

  private void checkLastRevStatus(WorkflowMode mode) throws Exception {
    Path originPath = Files.createTempDirectory("origin");
    Path destinationWorkdir = Files.createTempDirectory("destination_workdir");
    GitRepository origin =
        GitRepository.newRepo(/* verbose= */ true, originPath, getGitEnv()).init();

    GitRepository destinationBare =
        newBareRepo(
            Files.createTempDirectory("destination"),
            getGitEnv(),
            /*verbose=*/ true,
            DEFAULT_TIMEOUT,
            /*noVerify=*/ false);
    destinationBare.init();
    GitRepository destination = destinationBare.withWorkTree(destinationWorkdir);
    String primaryBranch = destination.getPrimaryBranch();

    String config = "core.workflow("
        + "    name = '" + "default" + "',"
        + "    origin = git.origin("
        + "                        url = 'file://" + origin.getWorkTree() + "'\n,"
        + "                        ref = '" + primaryBranch + "'\n,"
        + "                        ),\n"
        + "    destination = git.destination("
        + "        url = 'file://" + destinationBare.getGitDir() + "',\n"
        + "        push = '" + primaryBranch + "',\n"
        + "        fetch = '" + primaryBranch + "'\n"
        + "    ),"
        + "    authoring = " + authoring + ","
        + "    mode = '" + mode + "',"
        + ")\n";

    Files.writeString(originPath.resolve("foo.txt"), "not important");
    origin.add().files("foo.txt").run();
    origin.commit(
        "Foo <foo@bara.com>",
        InstantSource.system().instant().atZone(ZoneId.systemDefault()),
        "not important");
    String firstCommit = origin.parseRef("HEAD");

    Files.writeString(originPath.resolve("foo.txt"), "foo");
    origin.add().files("foo.txt").run();
    origin.commit(
        "Foo <foo@bara.com>",
        InstantSource.system().instant().atZone(ZoneId.systemDefault()),
        "change1");

    options.setWorkdirToRealTempDir();
    // Pass custom HOME directory so that we run an hermetic test and we
    // can add custom configuration to $HOME/.gitconfig.
    options.setEnvironment(getGitEnv().getEnvironment());
    options.setHomeDir(Files.createTempDirectory("home").toString());
    options.gitDestination.committerName = "Foo";
    options.gitDestination.committerEmail = "foo@foo.com";
    options.workflowOptions.checkLastRevState = true;
    options.setLastRevision(firstCommit);

    loadConfig(config).getMigration("default").run(workdir, ImmutableList.of("HEAD"));

    // Modify destination last commit
    Files.writeString(destinationWorkdir.resolve("foo.txt"), "foo_changed");
    destination.add().files("foo.txt").run();
    destination.simpleCommand("commit", "--amend", "-a", "-C", "HEAD");

    Files.writeString(originPath.resolve("foo.txt"), "foo_origin_changed");
    origin.add().files("foo.txt").run();
    origin.commit(
        "Foo <foo@bara.com>",
        InstantSource.system().instant().atZone(ZoneId.systemDefault()),
        "change2");

    options.setForce(false);
    options.setLastRevision(null);
    Migration migration = loadConfig(config).getMigration("default");
    ValidationException thrown =
        assertThrows(
            ValidationException.class, () -> migration.run(workdir, ImmutableList.of("HEAD")));
    assertThat(thrown)
        .hasMessageThat()
        .contains(
            "didn't result in an empty change. This means that the result change of"
                + " that migration was modified ouside of Copybara");
  }

  private void prepareOriginExcludes(String content) throws IOException {
    FileSystem fileSystem = Jimfs.newFileSystem();
    Path base = fileSystem.getPath("excludesTest");
    Path folder = workdir.resolve("folder");
    Files.createDirectories(folder);
    touchFile(base, "folder/file.txt", content);
    touchFile(base, "folder/subfolder/file.txt", content);
    touchFile(base, "folder/subfolder/file.java", content);
    touchFile(base, "folder2/file.txt", content);
    touchFile(base, "folder2/subfolder/file.txt", content);
    touchFile(base, "folder2/subfolder/file.java", content);
    origin.addChange(1, base, "excludes", /*matchesGlob=*/true);
  }

  private void touchFile(Path base, String path, String content) throws IOException {
    Files.createDirectories(base.resolve(path).getParent());
    Files.writeString(base.resolve(path), content);
  }

  private Path writeFile(Path base, String path, String content) throws IOException {
    Files.createDirectories(base.resolve(path).getParent());
    return Files.write(base.resolve(path), content.getBytes(UTF_8));
  }

  private boolean deleteFile(Path base, String path) throws IOException {
    return Files.deleteIfExists(base.resolve(path));
  }

  private void verifyInfo(Info<Revision> info, String... expectedChanges) {
    ImmutableList<String> commitMessages =
        stream(info.migrationReferences())
            .flatMap(
                revisionMigrationReference ->
                    revisionMigrationReference.getAvailableToMigrate().stream())
            .map(Change::getMessage)
            .collect(toImmutableList());
    assertThat(commitMessages).containsExactlyElementsIn(expectedChanges);
  }

  @Test
  public void testInvalidMigrationName() {
    skylark.evalFails(
        ""
            + "core.workflow(\n"
            + "    name = 'foo| bad;name',\n"
            + "    origin = folder.origin(),\n"
            + "    destination = folder.destination(),\n"
            + "    authoring = authoring.overwrite('Foo <foo@example.com>')\n"
            + ")\n",
        ".*Migration name 'foo[|] bad;name' doesn't conform to expected pattern.*");
  }

  @Test
  public void testCustomRevIdFormat_validUsingUnderscoreWithREV_iD() throws Exception {
    origin.addSimpleChange(/* timestamp= */ 0);
    extraWorkflowFields = ImmutableList.of("custom_rev_id = \"CUSTOM_REV_ID\"");
    skylarkWorkflow("default", SQUASH).run(workdir, ImmutableList.of(HEAD));

    ProcessedChange change = Iterables.getOnlyElement(destination.processed);
    assertThat(change.getRevIdLabel()).isEqualTo("CUSTOM_REV_ID");
  }

  @Test
  @SuppressWarnings("AssertThrowsMinimizer")
  public void testCustomRevIdFormat_invalidUsingHyphenWithREV_iD() throws Exception {
    origin.addSimpleChange(/* timestamp= */ 0);
    extraWorkflowFields = ImmutableList.of("custom_rev_id = \"CUSTOM-REV_ID\"");
    assertThrows(
        ValidationException.class,
        () -> skylarkWorkflow("default", SQUASH).run(workdir, ImmutableList.of(HEAD)));
  }

  @Test
  public void testCustomRevIdFormat_validHyphenWithRevId() throws Exception {
    origin.addSimpleChange(/* timestamp= */ 0);
    extraWorkflowFields = ImmutableList.of("custom_rev_id = \"Custom-RevId\"");
    skylarkWorkflow("default", SQUASH).run(workdir, ImmutableList.of(HEAD));

    ProcessedChange change = Iterables.getOnlyElement(destination.processed);
    assertThat(change.getRevIdLabel()).isEqualTo("Custom-RevId");
  }

  @Test
  @SuppressWarnings("AssertThrowsMinimizer")
  public void testCustomRevIdFormat_invalidUsingUnderscoreWithRevId() throws Exception {
    origin.addSimpleChange(/* timestamp= */ 0);
    extraWorkflowFields = ImmutableList.of("custom_rev_id = \"CUSTOM_RevId\"");
    assertThrows(
        ValidationException.class,
        () -> skylarkWorkflow("default", SQUASH).run(workdir, ImmutableList.of(HEAD)));
  }

  @Test
  public void mergeImport_consistencyFileConfig_validateUsesConsistencyFileSet() throws Exception {
    // use_consistency_file is set to False by default, but setting it here for readability
    mergeImport =
        """
        core.merge_import_config(
          package_path = "",
          use_consistency_file = False,
        )\
        """;
    extraWorkflowFields = ImmutableList.of("consistency_file = True");

    ValidationException ve =
        assertThrows(
            ValidationException.class, () -> skylarkWorkflowInDirectory("default", SQUASH, "dir/"));
    assertThat(ve)
        .hasMessageThat()
        .contains(
            "error: consistency_file.path set and merge import is enabled, but use_consistency_file"
                + " in merge_import is false");
  }

  @Test
  public void workflow_mutualExclusivity_failsIfBothConsistencyFileParamsSet() throws Exception {
    consistencyFilePath = "\"old.bara.consistency\"";
    extraWorkflowFields = ImmutableList.of("consistency_file = True");

    ValidationException ve =
        assertThrows(
            ValidationException.class, () -> skylarkWorkflowInDirectory("default", SQUASH, "dir/"));
    assertThat(ve)
        .hasMessageThat()
        .contains(
            "Cannot use both 'consistency_file_path' and 'consistency_file' parameters in"
                + " workflow");
  }

  @Test
  public void workflow_coexistence_consistencyFileAndMergeImportSet_configParses()
      throws Exception {
    mergeImport =
        """
        core.merge_import_config(
          package_path = "",
          use_consistency_file = True,
        )\
        """;
    extraWorkflowFields = ImmutableList.of("consistency_file = True");

    Workflow<?, ?> workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    assertThat(workflow.getConsistencyFilePath()).isEqualTo("do-not-edit.bara.consistency");
  }

  @Test
  public void workflow_consistencyFile_booleanTrue_usesDefaultPath() throws Exception {
    extraWorkflowFields = ImmutableList.of("consistency_file = True");

    Workflow<?, ?> workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");

    assertThat(workflow.getConsistencyFilePath()).isEqualTo("do-not-edit.bara.consistency");
  }

  @Test
  public void mergeImportTrue_withConsistencyFileObject_passes() throws Exception {
    mergeImport = "True";
    extraWorkflowFields =
        ImmutableList.of(
            "consistency_file = core.consistency_file_config(path = 'some.bara.consistency')");

    Workflow<?, ?> workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");

    assertThat(workflow.getConsistencyFilePath()).isEqualTo("some.bara.consistency");
  }

  @Test
  public void workflow_consistencyFileConfig_respectsExcludeBuildFiles() throws Exception {
    extraWorkflowFields =
        ImmutableList.of(
            "consistency_file = core.consistency_file_config(path = 'some.bara.consistency',"
                + " exclude_build_files = True)");

    Workflow<?, ?> workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");

    assertThat(workflow.getConsistencyFileConfig().excludeBuildFiles()).isTrue();
    assertThat(workflow.getConsistencyFilePath()).isEqualTo("some.bara.consistency");

    // Set up origin changes containing standard file and BUILD file
    Path tempDir = Files.createTempDirectory("exclude_build_files_test");
    Path baseDir = Files.createDirectories(tempDir.resolve("base"));
    writeFile(baseDir, "dir/foo.txt", "42\n");
    writeFile(baseDir, "dir/BUILD", "java_library(name = 'foo')");

    origin.addChange(
        0,
        baseDir,
        String.format("Initial import\n\n%s=1", destination.getLabelNameWhenOrigin()),
        /* matchesGlob= */ true);

    // Run migration
    workflow.run(workdir, ImmutableList.of("HEAD"));

    // Retrieve processed change and read generated consistency file
    ProcessedChange change = Iterables.getOnlyElement(destination.processed);
    String consistencyFile = change.getContent("some.bara.consistency");

    // Verify destination hashes exclude BUILD file but include foo.txt
    assertThat(consistencyFile).contains("foo.txt");
    assertThat(consistencyFile).doesNotContain("BUILD");
  }

  @Test
  public void workflow_consistencyFileConfig_defaultPath() throws Exception {
    extraWorkflowFields =
        ImmutableList.of(
            "consistency_file = core.consistency_file_config(exclude_build_files = True)");

    Workflow<?, ?> workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");

    assertThat(workflow.getConsistencyFileConfig().excludeBuildFiles()).isTrue();
    assertThat(workflow.getConsistencyFilePath()).isEqualTo("do-not-edit.bara.consistency");
  }

  @Test
  public void mergeImport_copyDestinationFilesInBaselineTransform() throws Exception {
    String config =
        """
        def _copy_from_dest(ctx):
          ctx.destination_reader().copy_destination_files(glob(['dir/BUILD']))
          if not ctx.new_path('dir/BUILD').exists():
            fail('dir/BUILD was not copied into current TransformWork directory')
          ctx.run(core.replace(
              before = 'deps = []',
              after = 'deps = ["//copied"]',
              paths = glob(['dir/BUILD']),
          ))

        core.workflow(
            name = 'default',
            origin = testing.origin(),
            destination = testing.destination(),
            origin_files = glob(['dir/**'], exclude = ['dir/BUILD']),
            destination_files = glob(['dir/**']),
            authoring = authoring.pass_thru('Foo <foo@foo.com>'),
            mode = 'SQUASH',
            merge_import = core.merge_import_config(
                package_path = 'dir',
                paths = glob(['dir/**']),
                use_consistency_file = False,
            ),
            transformations = [
                core.dynamic_transform(_copy_from_dest),
            ],
        )
        """;
    Path testDir = Files.createTempDirectory("merge_import_dest_reader");
    Path base1 = Files.createDirectories(testDir.resolve("base1"));
    writeFile(base1, "dir/foo.txt", "v1\n");
    origin.addChange(0, base1, "Initial import", /* matchesGlob= */ true);
    Path destInit = Files.createDirectories(testDir.resolve("destInit"));
    writeFile(destInit, "dir/foo.txt", "v1\n");
    writeFile(destInit, "dir/BUILD", "deps = []\n");
    WriterContext ctx =
        new WriterContext("", null, false, new DummyRevision("0"), Glob.ALL_FILES.roots());
    Writer<Revision> wr = destination.newWriter(ctx);
    wr.write(TransformResults.of(destInit, new DummyRevision("0")), Glob.ALL_FILES, console());
    Path base2 = Files.createDirectories(testDir.resolve("base2"));
    writeFile(base2, "dir/foo.txt", "v2\n");
    origin.addChange(1, base2, "Second import", /* matchesGlob= */ true);
    Workflow<?, ?> workflow = (Workflow<?, ?>) loadConfig(config).getMigration("default");

    workflow.run(workdir, ImmutableList.of("1"));

    assertThat(destination.processed).hasSize(2);
    assertThat(destination.processed.get(1).getContent("dir/foo.txt")).isEqualTo("v2\n");
    assertThatPath(workdir.resolve("checkout"))
        .containsFile("dir/BUILD", "deps = [\"//copied\"]\n");
    assertThatPath(workdir.resolve("baseline"))
        .containsFile("dir/BUILD", "deps = [\"//copied\"]\n");
  }

  // Verifies that workflows sharing 'shared.bara.consistency' with workflow_name = 'default'
  // resolve to 'default' (while an unshared config defaults to its own workflow name), and that
  // running 'default_service' writes '# Workflow: copy.bara.sky:default' to the consistency file
  // header.
  @Test
  public void workflow_consistencyFileConfig_sharedPathUsesSecondaryWorkflowName()
      throws Exception {
    var shared =
        ImmutableList.of(
            "consistency_file = core.consistency_file_config("
                + "path = 'shared.bara.consistency', workflow_name = 'default')");
    var other =
        ImmutableList.of(
            "consistency_file = core.consistency_file_config(path = 'other.bara.consistency')");
    String configContent =
        getConfigString("default", SQUASH, shared)
            + "\n"
            + getConfigString("default_service", SQUASH, shared)
            + "\n"
            + getConfigString("other", SQUASH, other);
    Config config = loadConfig(configContent);
    Workflow<?, ?> defaultWorkflow = (Workflow<?, ?>) config.getMigration("default");
    Workflow<?, ?> serviceWorkflow = (Workflow<?, ?>) config.getMigration("default_service");
    Workflow<?, ?> otherWorkflow = (Workflow<?, ?>) config.getMigration("other");
    assertThat(defaultWorkflow.getConsistencyFileConfig().workflow()).isEqualTo("default");
    assertThat(serviceWorkflow.getConsistencyFileConfig().workflow()).isEqualTo("default");
    assertThat(otherWorkflow.getConsistencyFileConfig().workflow()).isNull();
    assertThat(otherWorkflow.getConsistencyFileConfig().workflowOrDefault(otherWorkflow.getName()))
        .isEqualTo("other");
    origin.addSimpleChange(/* timestamp= */ 1);

    serviceWorkflow.run(workdir, ImmutableList.of("HEAD"));

    ProcessedChange change = Iterables.getOnlyElement(destination.processed);
    String consistencyFile = change.getContent("shared.bara.consistency");
    assertThat(consistencyFile).contains("# Workflow: copy.bara.sky:default\n");
    assertThat(consistencyFile).doesNotContain("default_service");
  }

  // Sharing 'foo.bara.consistency' with workflow_name = 'default' across 'default' and
  // 'default_service' succeeds, and running a merge import with use_consistency_file = True on
  // 'default_service' writes '# Workflow: dir/copy.bara.sky:default' to the consistency file
  // header.
  @Test
  public void mergeImport_consistencyFile_sharedPathUsesSecondaryWorkflowName()
      throws Exception {
    skylark = new SkylarkTestExecutor(options);
    Path testDir = Files.createTempDirectory("testDir");
    Path base1 = Files.createDirectories(testDir.resolve("base1"));
    writeFile(base1, "dir/foo.txt", "a\nb\nc\n");
    origin.addChange(0, base1, "One Change\n", /* matchesGlob= */ true);

    transformations = ImmutableList.of();
    Workflow<?, ?> workflow = skylarkWorkflowInDirectory("default", SQUASH, "dir/");
    workflow.run(workdir, ImmutableList.of("HEAD"));
    mergeImport =
        """
        core.merge_import_config(
          package_path = "",
          use_consistency_file = True,
        )\
        """;
    var shared =
        ImmutableList.of(
            "consistency_file = core.consistency_file_config("
                + "path = 'foo.bara.consistency', workflow_name = 'default')");
    Path base2 = Files.createDirectories(testDir.resolve("base2"));
    FileUtil.copyFilesRecursively(base1, base2, CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS);
    writeFile(base2, "dir/bar.txt", "Another file");
    origin.addChange(1, base2, "change 1", /* matchesGlob= */ true);
    String configContent =
        getConfigString("default", SQUASH, shared)
            + "\n"
            + getConfigString("default_service", SQUASH, shared);
    Config config = loadConfigInDirectory(configContent, "dir/");
    Workflow<?, ?> serviceWorkflow = (Workflow<?, ?>) config.getMigration("default_service");

    serviceWorkflow.run(workdir, ImmutableList.of("HEAD"));

    String consistencyFileContent =
        Iterables.getLast(destination.processed).getWorkdir().get("foo.bara.consistency");
    assertThat(consistencyFileContent).contains("# Workflow: dir/copy.bara.sky:default\n");
    assertThat(consistencyFileContent).doesNotContain("default_service");
  }

  @Test
  public void workflow_consistencyFileConfig_reverseDefinitionOrder_usesAuthoritativeWorkflowName()
      throws Exception {
    var shared =
        ImmutableList.of(
            "consistency_file = core.consistency_file_config("
                + "path = 'shared.bara.consistency', workflow_name = 'default')");
    String configContent =
        getConfigString("default_service", SQUASH, shared)
            + "\n"
            + getConfigString("default", SQUASH, shared);
    Config config = loadConfig(configContent);
    Workflow<?, ?> serviceWorkflow = (Workflow<?, ?>) config.getMigration("default_service");
    origin.addSimpleChange(/* timestamp= */ 1);

    serviceWorkflow.run(workdir, ImmutableList.of("HEAD"));

    ProcessedChange change = Iterables.getOnlyElement(destination.processed);
    String consistencyFile = change.getContent("shared.bara.consistency");
    assertThat(consistencyFile).contains("# Workflow: copy.bara.sky:default\n");
  }

  @Test
  public void workflow_consistencyFileConfig_sharedPathWithoutWorkflowName_defaultsToOwnWorkflow()
      throws Exception {
    var shared =
        ImmutableList.of(
            "consistency_file = core.consistency_file_config(path = 'shared.bara.consistency')");
    String configContent =
        getConfigString("default", SQUASH, shared)
            + "\n"
            + getConfigString("default_service", SQUASH, shared);

    Config config = loadConfig(configContent);

    Workflow<?, ?> defaultWorkflow = (Workflow<?, ?>) config.getMigration("default");
    Workflow<?, ?> serviceWorkflow = (Workflow<?, ?>) config.getMigration("default_service");
    assertThat(defaultWorkflow.getConsistencyFileConfig().workflow()).isNull();
    assertThat(serviceWorkflow.getConsistencyFileConfig().workflow()).isNull();
    assertThat(
            defaultWorkflow.getConsistencyFileConfig().workflowOrDefault(defaultWorkflow.getName()))
        .isEqualTo("default");
    assertThat(
            serviceWorkflow.getConsistencyFileConfig().workflowOrDefault(serviceWorkflow.getName()))
        .isEqualTo("default_service");
    origin.addSimpleChange(/* timestamp= */ 1);

    serviceWorkflow.run(workdir, ImmutableList.of("HEAD"));

    ProcessedChange change = Iterables.getOnlyElement(destination.processed);
    assertThat(change.getContent("shared.bara.consistency"))
        .contains("# Workflow: copy.bara.sky:default_service\n");
  }

  @Test
  public void workflow_consistencyFileConfig_nonexistentWorkflowNameThrows() {
    var configFields =
        ImmutableList.of(
            "consistency_file = core.consistency_file_config("
                + "path = 'shared.bara.consistency', workflow_name = 'nonexistent')");
    String configContent = getConfigString("default", SQUASH, configFields);

    ValidationException ve =
        assertThrows(ValidationException.class, () -> loadConfig(configContent));

    assertThat(ve)
        .hasMessageThat()
        .contains(
            "consistency_file workflow_name 'nonexistent' in workflow 'default' must refer to a"
                + " workflow defined in the same config that uses consistency file"
                + " 'shared.bara.consistency'");
  }

  @Test
  public void workflow_consistencyFileConfig_workflowNameWithDifferentConsistencyPathThrows() {
    var defaultFields =
        ImmutableList.of(
            "consistency_file = core.consistency_file_config("
                + "path = 'shared.bara.consistency', workflow_name = 'other')");
    var otherFields =
        ImmutableList.of(
            "consistency_file = core.consistency_file_config(path = 'other.bara.consistency')");
    String configContent =
        getConfigString("default", SQUASH, defaultFields)
            + "\n"
            + getConfigString("other", SQUASH, otherFields);

    ValidationException ve =
        assertThrows(ValidationException.class, () -> loadConfig(configContent));

    assertThat(ve)
        .hasMessageThat()
        .contains(
            "consistency_file workflow_name 'other' in workflow 'default' must refer to a workflow"
                + " defined in the same config that uses consistency file"
                + " 'shared.bara.consistency'");
  }

  @Test
  public void workflow_consistencyFileConfig_sharedPathWithDifferentWorkflowNamesThrows() {
    var defaultConfig =
        ImmutableList.of(
            "consistency_file = core.consistency_file_config("
                + "path = 'shared.bara.consistency', workflow_name = 'default')");
    var serviceConfig =
        ImmutableList.of(
            "consistency_file = core.consistency_file_config("
                + "path = 'shared.bara.consistency', workflow_name = 'default_service')");
    String configContent =
        getConfigString("default", SQUASH, defaultConfig)
            + "\n"
            + getConfigString("default_service", SQUASH, serviceConfig);

    ValidationException ve =
        assertThrows(ValidationException.class, () -> loadConfig(configContent));

    assertThat(ve)
        .hasMessageThat()
        .contains(
            "Using different workflows with a single consistency file requires using a single,"
                + " authoritative workflow name (using the 'workflow_name' argument in the"
                + " 'consistency_file' parameter). The two conflicting workflows are"
                + " 'default' and 'default_service'.");
  }

  @Test
  public void workflow_consistencyFileConfig_sharedPathWithOnlyOneWorkflowNameThrows() {
    var withWorkflowName =
        ImmutableList.of(
            "consistency_file = core.consistency_file_config("
                + "path = 'shared.bara.consistency', workflow_name = 'default')");
    var withoutWorkflowName =
        ImmutableList.of(
            "consistency_file = core.consistency_file_config(path = 'shared.bara.consistency')");
    String configContent =
        getConfigString("default", SQUASH, withWorkflowName)
            + "\n"
            + getConfigString("default_service", SQUASH, withoutWorkflowName);

    ValidationException ve =
        assertThrows(ValidationException.class, () -> loadConfig(configContent));

    assertThat(ve)
        .hasMessageThat()
        .contains(
            "Using different workflows with a single consistency file requires using a single,"
                + " authoritative workflow name (using the 'workflow_name' argument in the"
                + " 'consistency_file' parameter). The two conflicting workflows are"
                + " 'default' and 'default_service'.");
  }

  @Test
  public void changeRequestSmartPrune_populatesConfigAndWorkflowLabelsInBaselineTransform()
      throws Exception {
    String config =
        """
        def _verify_labels(ctx):
          config_path = ctx.find_label('COPYBARA_CONFIG_PATH')
          workflow_name = ctx.find_label('COPYBARA_WORKFLOW_NAME')
          if config_path != 'copy.bara.sky':
            fail('Expected COPYBARA_CONFIG_PATH=copy.bara.sky, got: ' + str(config_path))
          if workflow_name != 'smart_prune_wf':
            fail('Expected COPYBARA_WORKFLOW_NAME=smart_prune_wf, got: ' + str(workflow_name))
          ctx.run(core.replace(
              before = 'TOKEN',
              after = workflow_name,
              paths = glob(['folder/modified.txt']),
          ))

        core.workflow(
            name = 'smart_prune_wf',
            origin = testing.origin(),
            destination = testing.destination(),
            authoring = authoring.pass_thru('Foo <foo@foo.com>'),
            mode = 'CHANGE_REQUEST',
            smart_prune = True,
            reversible_check = False,
            transformations = [
                core.dynamic_transform(_verify_labels),
            ],
        )
        """;
    FileSystem fileSystem = Jimfs.newFileSystem();
    Path base1 = Files.createTempDirectory(fileSystem.getPath("/"), "base1");
    writeFile(base1, "folder/unmodified.txt", "unchanged");
    writeFile(base1, "folder/modified.txt", "TOKEN-v1");
    origin.addChange(
        0,
        base1,
        String.format("Baseline change\n\n%s=42", destination.getLabelNameWhenOrigin()),
        /* matchesGlob= */ true);

    Path base2 = Files.createTempDirectory(fileSystem.getPath("/"), "base2");
    FileUtil.copyFilesRecursively(base1, base2, CopySymlinkStrategy.FAIL_OUTSIDE_SYMLINKS);
    writeFile(base2, "folder/modified.txt", "TOKEN-v2");
    writeFile(base2, "folder/added.txt", "new");
    origin.addChange(1, base2, "Feature change", /* matchesGlob= */ true);

    Workflow<?, ?> workflow = (Workflow<?, ?>) loadConfig(config).getMigration("smart_prune_wf");

    workflow.run(workdir, ImmutableList.of("HEAD"));

    assertThat(destination.processed).hasSize(1);
    ProcessedChange processed = destination.processed.get(0);
    assertThat(processed.getBaseline()).isEqualTo("42");
    assertThat(processed.getContent("folder/modified.txt")).isEqualTo("smart_prune_wf-v2");
    ImmutableMap<String, DiffFile> affectedByName =
        Maps.uniqueIndex(processed.getAffectedFilesForSmartPrune(), DiffFile::getName);
    assertThat(affectedByName).hasSize(2);
    assertThat(affectedByName.get("folder/modified.txt").getOperation()).isEqualTo(MODIFIED);
    assertThat(affectedByName.get("folder/added.txt").getOperation()).isEqualTo(ADD);
    assertThat(affectedByName).doesNotContainKey("folder/unmodified.txt");
  }

  @Test
  public void mergeImport_populatesConfigAndWorkflowLabelsInBaselineTransform() throws Exception {
    String config =
        """
        def _verify_labels(ctx):
          config_path = ctx.find_label('COPYBARA_CONFIG_PATH')
          workflow_name = ctx.find_label('COPYBARA_WORKFLOW_NAME')
          if config_path != 'copy.bara.sky':
            fail('Expected COPYBARA_CONFIG_PATH=copy.bara.sky, got: ' + str(config_path))
          if workflow_name != 'merge_import_wf':
            fail('Expected COPYBARA_WORKFLOW_NAME=merge_import_wf, got: ' + str(workflow_name))
          ctx.run(core.replace(
              before = 'TOKEN',
              after = workflow_name,
              paths = glob(['dir/foo.txt']),
          ))

        core.workflow(
            name = 'merge_import_wf',
            origin = testing.origin(),
            destination = testing.destination(),
            origin_files = glob(['dir/**']),
            destination_files = glob(['dir/**']),
            authoring = authoring.pass_thru('Foo <foo@foo.com>'),
            mode = 'SQUASH',
            merge_import = core.merge_import_config(
                package_path = '',
                use_consistency_file = False,
            ),
            transformations = [
                core.dynamic_transform(_verify_labels),
            ],
        )
        """;
    Path testDir = Files.createTempDirectory("merge_import_labels");
    Path base1 = Files.createDirectories(testDir.resolve("base1"));
    writeFile(base1, "dir/foo.txt", "TOKEN\nline1\nline2\nline3\n");
    origin.addChange(0, base1, "Initial import", /* matchesGlob= */ true);

    Path destInit = Files.createDirectories(testDir.resolve("destInit"));
    writeFile(destInit, "dir/foo.txt", "merge_import_wf\nline1\nline2\nline3\ndest_edit\n");
    WriterContext ctx =
        new WriterContext("", null, false, new DummyRevision("0"), Glob.ALL_FILES.roots());
    Writer<Revision> wr = destination.newWriter(ctx);
    wr.write(TransformResults.of(destInit, new DummyRevision("0")), Glob.ALL_FILES, console());

    Path base2 = Files.createDirectories(testDir.resolve("base2"));
    writeFile(base2, "dir/foo.txt", "TOKEN\norigin_edit\nline2\nline3\n");
    origin.addChange(1, base2, "Second import", /* matchesGlob= */ true);

    Workflow<?, ?> workflow = (Workflow<?, ?>) loadConfig(config).getMigration("merge_import_wf");

    workflow.run(workdir, ImmutableList.of("1"));

    assertThat(destination.processed).hasSize(2);
    assertThat(destination.processed.get(1).getContent("dir/foo.txt"))
        .isEqualTo("merge_import_wf\norigin_edit\nline2\nline3\ndest_edit\n");
    assertThatPath(workdir.resolve("baseline"))
        .containsFile("dir/foo.txt", "merge_import_wf\nline1\nline2\nline3\n");
  }
}

