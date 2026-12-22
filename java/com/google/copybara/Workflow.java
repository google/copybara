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

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.copybara.LazyResourceLoader.memoized;
import static com.google.copybara.WorkflowMode.CHANGE_REQUEST;
import static com.google.copybara.WorkflowMode.CHANGE_REQUEST_FROM_SOT;
import static com.google.copybara.exception.ValidationException.checkCondition;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.MoreObjects;
import com.google.common.base.Preconditions;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSetMultimap;
import com.google.common.flogger.FluentLogger;
import com.google.copybara.Destination.DestinationStatus;
import com.google.copybara.Destination.Writer;
import com.google.copybara.Info.MigrationReference;
import com.google.copybara.Origin.Reader;
import com.google.copybara.Origin.Reader.ChangesResponse;
import com.google.copybara.action.Action;
import com.google.copybara.authoring.Authoring;
import com.google.copybara.config.ConfigFile;
import com.google.copybara.config.Migration;
import com.google.copybara.effect.DestinationEffect;
import com.google.copybara.exception.CommandLineException;
import com.google.copybara.exception.MissingPreconditionException;
import com.google.copybara.exception.RepoException;
import com.google.copybara.exception.ValidationException;
import com.google.copybara.feedback.FinishHookContext;
import com.google.copybara.jj.JjOptions;
import com.google.copybara.monitor.EventMonitor.ChangeMigrationFinishedEvent;
import com.google.copybara.monitor.EventMonitor.EventMonitors;
import com.google.copybara.profiler.Profiler;
import com.google.copybara.profiler.Profiler.ProfilerTask;
import com.google.copybara.revision.Change;
import com.google.copybara.revision.OriginRef;
import com.google.copybara.revision.Revision;
import com.google.copybara.templatetoken.Token;
import com.google.copybara.templatetoken.Token.TokenType;
import com.google.copybara.transform.SkylarkConsole;
import com.google.copybara.util.Glob;
import com.google.copybara.util.Identity;
import com.google.copybara.util.console.Console;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import javax.annotation.Nullable;
import net.starlark.java.eval.StarlarkThread;

/**
 * Represents a particular migration operation that can occur for a project. Each project can have
 * multiple workflows. Each workflow has a particular origin and destination.
 * @param <O> Origin revision type.
 * @param <D> Destination revision type.
 */
public class Workflow<O extends Revision, D extends Revision> implements Migration {

  private static final FluentLogger logger = FluentLogger.forEnclosingClass();

  static final String COPYBARA_CONFIG_PATH_IDENTITY_VAR = "copybara_config_path";
  static final String COPYBARA_WORKFLOW_NAME_IDENTITY_VAR = "copybara_workflow_name";
  static final String COPYBARA_REFERENCE_IDENTITY_VAR = "copybara_reference";
  static final String COPYBARA_REFERENCE_LABEL_VAR = "label:";

  private final String name;
  @Nullable private final String description;
  private final Origin<O> origin;
  private final Destination<D> destination;
  private final Authoring authoring;
  private final Transformation transformation;

  @Nullable
  private final String lastRevisionFlag;
  private final boolean initHistoryFlag;
  private final Console console;
  private final GeneralOptions generalOptions;
  private final Glob originFiles;
  private final Glob destinationFiles;
  private final WorkflowMode mode;
  private final WorkflowOptions workflowOptions;
  private final JjOptions jjOptions;

  @Nullable
  private final Transformation reverseTransformForCheck;
  private final boolean verbose;
  private Glob reversibleCheckIgnoreFiles;
  private final boolean askForConfirmation;
  private final boolean force;
  private final ConfigFile mainConfigFile;
  private final Supplier<ImmutableMap<String, ConfigFile>> allConfigFiles;
  private final boolean effectiveDryRunMode;
  private final boolean dryRunModeField;
  private final ImmutableList<Action> afterMigrationActions;
  private final ImmutableList<Token> changeIdentity;
  private final boolean setRevId;
  private final boolean smartPrune;
  private final MergeImportConfiguration mergeImport;
  private final AutoPatchfileConfiguration autoPatchfileConfiguration;
  final Transformation afterMergeTransformations;
  private final boolean migrateNoopChanges;
  private final boolean checkLastRevState;
  private final ImmutableList<Action> afterAllMigrationActions;
  @Nullable private final String customRevId;
  private final boolean checkout;

  @Nullable private final ConsistencyFileConfiguration consistencyFileConfig;
  @Nullable private final String expectedFixedRef;
  @Nullable private final String pinnedFixedRef;
  private final ImmutableList<StarlarkThread.CallStackEntry> definitionStack;
  private final ImmutableList<ImmutableMap<String, String>> definitionStackLocals;

  public Workflow(
      String name,
      @Nullable String description,
      Origin<O> origin,
      Destination<D> destination,
      Authoring authoring,
      Transformation transformation,
      @Nullable String lastRevisionFlag,
      boolean initHistoryFlag,
      GeneralOptions generalOptions,
      Glob originFiles,
      Glob destinationFiles,
      WorkflowMode mode,
      WorkflowOptions workflowOptions,
      JjOptions jjOptions,
      @Nullable Transformation reverseTransformForCheck,
      Glob reversibleCheckIgnoreFiles,
      boolean askForConfirmation,
      ConfigFile mainConfigFile,
      Supplier<ImmutableMap<String, ConfigFile>> allConfigFiles,
      boolean dryRunModeField,
      boolean checkLastRevState,
      ImmutableList<Action> afterMigrationActions,
      ImmutableList<Action> afterAllMigrationActions,
      ImmutableList<Token> changeIdentity,
      boolean setRevId,
      boolean smartPrune,
      @Nullable MergeImportConfiguration mergeImport,
      @Nullable AutoPatchfileConfiguration autoPatchfileConfiguration,
      Transformation afterMergeTransformations,
      boolean migrateNoopChanges,
      @Nullable String customRevId,
      boolean checkout,
      @Nullable ConsistencyFileConfiguration consistencyFileConfig,
      @Nullable String expectedFixedRef,
      @Nullable String pinnedFixedRef,
      ImmutableList<StarlarkThread.CallStackEntry> definitionStack,
      ImmutableList<ImmutableMap<String, String>> definitionStackLocals) {
    this.name = Preconditions.checkNotNull(name);
    this.description = description;
    this.origin = Preconditions.checkNotNull(origin);
    this.destination = Preconditions.checkNotNull(destination);
    this.authoring = Preconditions.checkNotNull(authoring);
    this.transformation = Preconditions.checkNotNull(transformation);
    this.lastRevisionFlag = lastRevisionFlag;
    this.initHistoryFlag = initHistoryFlag;
    this.console = Preconditions.checkNotNull(generalOptions.console());
    this.generalOptions = generalOptions;
    this.originFiles = Preconditions.checkNotNull(originFiles);
    this.destinationFiles = Preconditions.checkNotNull(destinationFiles);
    this.mode = Preconditions.checkNotNull(mode);
    this.workflowOptions = Preconditions.checkNotNull(workflowOptions);
    this.jjOptions = Preconditions.checkNotNull(jjOptions);
    this.reverseTransformForCheck = reverseTransformForCheck;
    this.verbose = generalOptions.isVerbose();
    this.reversibleCheckIgnoreFiles = reversibleCheckIgnoreFiles;
    this.askForConfirmation = askForConfirmation;
    this.force = generalOptions.isForced();
    this.mainConfigFile = Preconditions.checkNotNull(mainConfigFile);
    this.allConfigFiles = allConfigFiles;
    this.checkLastRevState = checkLastRevState;
    this.customRevId = customRevId;
    this.checkout = checkout;
    this.effectiveDryRunMode = dryRunModeField || generalOptions.dryRunMode;
    this.dryRunModeField = dryRunModeField;
    this.afterMigrationActions = Preconditions.checkNotNull(afterMigrationActions);
    this.afterAllMigrationActions = Preconditions.checkNotNull(afterAllMigrationActions);
    this.changeIdentity = Preconditions.checkNotNull(changeIdentity);
    this.setRevId = setRevId;
    this.smartPrune = smartPrune;
    this.mergeImport = mergeImport;
    this.autoPatchfileConfiguration = autoPatchfileConfiguration;
    this.afterMergeTransformations = afterMergeTransformations;
    this.migrateNoopChanges = migrateNoopChanges;
    this.consistencyFileConfig = consistencyFileConfig;
    this.expectedFixedRef = expectedFixedRef;
    this.pinnedFixedRef = pinnedFixedRef;
    this.definitionStack = definitionStack;
    this.definitionStackLocals = definitionStackLocals;
  }

  @Override
  public String getName() {
    return name;
  }

  @Nullable
  @Override
  public String getDescription() {
    return description;
  }

  /**
   * The repository that represents the source of truth
   */
  public Origin<O> getOrigin() {
    return origin;
  }

  /**
   * The destination repository to copy to.
   */
  public Destination<D> getDestination() {
    return destination;
  }

  /**
   * The author mapping between an origin and a destination
   */
  public Authoring getAuthoring() {
    return authoring;
  }

  /**
   * Transformation to run before writing them to the destination.
   */
  public Transformation getTransformation() {
    return transformation;
  }

  /** Transformation to run after a merge import before writing to the destination. */
  public Transformation getAfterMergeTransformations() {
    return afterMergeTransformations;
  }

  public boolean isAskForConfirmation() {
    return askForConfirmation;
  }

  /**
   * Includes only the fields that are part of the configuration: Console is not part of the config,
   * configName is in the parent, and lastRevisionFlag is a command-line flag.
   */
  @Override
  public String toString() {
    return MoreObjects.toStringHelper(this)
        .add("name", name)
        .add("origin", origin)
        .add("destination", destination)
        .add("authoring", authoring)
        .add("transformation", transformation)
        .add("originFiles", originFiles)
        .add("destinationFiles", destinationFiles)
        .add("mode", mode)
        .add("reverseTransformForCheck", reverseTransformForCheck)
        .add("askForConfirmation", askForConfirmation)
        .add("checkLastRevState", checkLastRevState)
        .add("afterMigrationActions", afterMigrationActions)
        .add("changeIdentity", changeIdentity)
        .add("setRevId", setRevId)
        .toString();
  }

  @Override
  public void run(Path workdir, ImmutableList<String> sourceRefs)
      throws RepoException, IOException, ValidationException {
    if (sourceRefs.size() > 1) {
      throw new CommandLineException(
          String.format(
              "Workflow does not support multiple source_ref arguments yet: %s",
              ImmutableList.copyOf(sourceRefs)));
    }
    @Nullable
    String sourceRef = sourceRefs.size() == 1 ? sourceRefs.get(0) : null;

    validateFlags();
    try (ProfilerTask ignore = profiler().start("run/" + name)) {
      console.progress("Getting last revision: "
          + "Resolving " + ((sourceRef == null) ? "origin reference" : sourceRef));
      O resolvedRef = null;
      try (var _ = profiler().start("origin.resolve_source_ref")) {
        resolvedRef = origin.resolve(sourceRef);
      } catch (MissingPreconditionException e) {
        if (!getGeneralOptions().dryRunMode) {
          try (ProfilerTask ignored = profiler().start("after_all_migration")) {
            console.infoFmt(
                "Failed to resolve source ref %s, running after_all_migration hooks", sourceRef);
            // Create a synthetic DestinationEffect for the cases where we did not fetch from the
            // origin
            ImmutableList<DestinationEffect> effects =
                runHooks(
                    ImmutableList.of(
                        new DestinationEffect(
                            DestinationEffect.Type.INSUFFICIENT_APPROVALS,
                            e.getMessage(),
                            e.getRefs().stream().map(OriginRef::new).collect(toImmutableList()),
                            /* destinationRef= */ null)),
                    getAfterAllMigrationActions(),
                    memoized(
                        c ->
                            getOrigin()
                                .newReader(getOriginFiles(), getAuthoring())
                                .getFeedbackEndPoint(c)),
                    /* destination= */ null,
                    /* resolvedRef= */ null);
            if (effects.size() != 1) {
              console.warn(
                  "DestinationEffects where created in after_workflow, but they are ignored.");
            }
          }
        }
        throw e;
      }
      if (!Strings.isNullOrEmpty(expectedFixedRef) && !Strings.isNullOrEmpty(pinnedFixedRef)) {
        throw new CommandLineException(
            "Using --expected-fixed-ref and --pinned-fixed-ref together is not supported.");
      }

      if (!Strings.isNullOrEmpty(expectedFixedRef)) {
        validateExpectedFixedRef(resolvedRef);
      }

      if (!Strings.isNullOrEmpty(pinnedFixedRef)) {
        resolvedRef = handlePinnedFixedRef(resolvedRef, pinnedFixedRef);
      }

      logger.atInfo().log(
              "Running Copybara for workflow '%s' and ref '%s': %s",
              name, resolvedRef.asString(),
              this);
      logger.atInfo().log("Using working directory : %s", workdir);
      ImmutableList.Builder<DestinationEffect> allEffects = ImmutableList.builder();
      WorkflowRunHelper<O, D> helper = newRunHelper(workdir, resolvedRef, sourceRef,
          event -> {
            allEffects.addAll(event.getDestinationEffects());
            eventMonitors().dispatchEvent(m -> m.onChangeMigrationFinished(event));
          });
      try (ProfilerTask ignored = profiler().start(mode.toString().toLowerCase(Locale.ROOT))) {
        mode.run(helper);
      } finally {
        if (!getGeneralOptions().dryRunMode) {
          try (ProfilerTask ignored = profiler().start("after_all_migration")) {
            ImmutableList<DestinationEffect> effects = allEffects.build();
            ImmutableList<DestinationEffect> resultEffects = runHooks(
                effects,
                getAfterAllMigrationActions(),
                // Only do this once for all the actions
                memoized(c -> helper.getOriginReader().getFeedbackEndPoint(c)),
                // Only do this once for all the actions
                memoized(c -> helper.getDestinationWriter().getFeedbackEndPoint(c)),
                resolvedRef);
            if (effects.size() != resultEffects.size()) {
              console.warn("Effects where created in after_all_migrations, but they are ignored.");
            }
          }
        }
      }
    }
  }

  private void validateExpectedFixedRef(O resolvedRef) throws ValidationException {
    if (!Strings.isNullOrEmpty(expectedFixedRef)
        && !Strings.isNullOrEmpty(resolvedRef.fixedReference())
        && !resolvedRef.fixedReference().equals(expectedFixedRef)) {
      throw new ValidationException(
          String.format(
              "Not migrating ref %s, its fixed ref %s did not match the expected fixed ref %s.",
              Optional.ofNullable(resolvedRef.contextReference()).orElse(resolvedRef.asString()),
              resolvedRef.fixedReference(),
              expectedFixedRef));
    }
  }

  private O handlePinnedFixedRef(O resolvedMigrationRef, String pinnedFixedRef)
      throws ValidationException, RepoException {
    // Resolve the ref specified with --pinned-fixed-ref to ensure it is in the local repo cache, so
    // `git merge-base` does not fail.
    try {
      O resolvedPinnedRef =
          generalOptions.repoTask(
              "origin.resolve_pinned_fixed_ref", () -> origin.resolve(pinnedFixedRef));
      return origin.resolveAncestorRef(resolvedPinnedRef.fixedReference(), resolvedMigrationRef);
    } catch (ValidationException e) {
      throw new ValidationException(
          String.format("Could not enforce --pinned-fixed-ref. Cause: %s", e.getMessage()), e);
    }
  }

  /**
   * Validates if flags are compatible with this workflow.
   *
   * @throws ValidationException if flags are invalid for this workflow
   */
  private void validateFlags() throws ValidationException {
    console.verboseFmt("Using %s parallel threads for transformations", workflowOptions.threads);
    checkCondition(!isInitHistory() || mode != CHANGE_REQUEST,
        "%s is not compatible with %s",
            WorkflowOptions.INIT_HISTORY_FLAG, CHANGE_REQUEST);
    checkCondition(!isCheckLastRevState() || mode != CHANGE_REQUEST,
            "%s is not compatible with %s",
                WorkflowOptions.CHECK_LAST_REV_STATE, CHANGE_REQUEST);
    checkCondition(
        !isSmartPrune() || mode == CHANGE_REQUEST,
        "'smart_prune = True' is only supported for CHANGE_REQUEST mode.");
    if (!isSetRevId()) {
      checkCondition(
          mode == CHANGE_REQUEST || mode == CHANGE_REQUEST_FROM_SOT,
          "'set_rev_id = False' is only supported"
              + " for CHANGE_REQUEST and CHANGE_REQUEST_FROM_SOT mode.");
    }
  }

  public WorkflowRunHelper<O, D> newRunHelper(
      Path workdir,
      O resolvedRef,
      String rawSourceRef,
      Consumer<ChangeMigrationFinishedEvent> migrationFinishedMonitor)
      throws ValidationException {

    Reader<O> reader = getOrigin()
        .newReader(getOriginFiles(), getAuthoring());
    return new WorkflowRunHelper<>(
        this, workdir, resolvedRef, reader, createWriter(resolvedRef), rawSourceRef,
        migrationFinishedMonitor);
  }

  /**
   * Return the config files relative to their roots. For example a config file like 'admin/foo/bar'
   * with a root 'admin' would return 'foo/bar'.
   */
  Set<String> configPaths() {
    return allConfigFiles.get().values().stream()
        .map(ConfigFile::getIdentifier)
        .collect(Collectors.toSet());
  }

  @Override
  public Info<? extends Revision> getInfo() throws RepoException, ValidationException {
    return generalOptions.repoTask(
        "info",
        (Callable<Info<? extends Revision>>)
            () -> {
              O lastResolved =
                  generalOptions.repoTask(
                      "origin.last_resolved", () -> origin.resolve(/* reference= */ null));

              Reader<O> oReader = origin.newReader(originFiles, authoring);
              Change<O> lastResolvedChange = null;
              try {
                lastResolvedChange =
                    generalOptions.repoTask(
                        "origin.last_resolved",
                        () -> (lastResolved == null) ? null : oReader.change(lastResolved));
              } catch (RepoException | ValidationException e) {
                logger.atInfo().withCause(e).log("Error resolving change for %s", lastResolved);
              }

              DestinationStatus destinationStatus =
                  generalOptions.repoTask(
                      "destination.previous_ref", () -> getDestinationStatus(lastResolved));

              O lastMigrated =
                  generalOptions.repoTask(
                      "origin.last_migrated",
                      () ->
                          (destinationStatus == null)
                              ? null
                              : origin.resolveLastRev(destinationStatus.getBaseline()));

              Change<O> lastMigratedChange = null;
              try {
                lastMigratedChange =
                    generalOptions.repoTask(
                        "origin.last_migrated",
                        () -> (lastMigrated == null) ? null : oReader.change(lastMigrated));
              } catch (RepoException | ValidationException e) {
                logger.atInfo().withCause(e).log("Error resolving change for %s", lastMigrated);
              }
              ImmutableList<Change<O>> allChanges =
                  generalOptions.repoTask(
                      "origin.changes",
                      () -> {
                        ChangesResponse<O> changes = oReader.changes(lastMigrated, lastResolved);
                        // Add additional labels to first and last available
                        if (!changes.isEmpty()) {
                          return changes.getChanges();
                        }
                        return ImmutableList.of();
                      });
              WorkflowRunHelper<O, D> helper =
                  newRunHelper(
                      // We shouldn't use this path for info
                      Paths.get("shouldnt_be_used"),
                      lastResolved,
                      /* rawSourceRef= */ null,
                      // We don't create effects on info
                      changeMigrationFinishedEvent -> {});

              List<Change<O>> affectedChanges = new ArrayList<>();
              for (Change<O> change : allChanges) {
                if (helper.getMigratorForChange(change).shouldSkipChange(change)) {
                  continue;
                }
                affectedChanges.add(change);
              }
              MigrationReference<O> migrationRef =
                  MigrationReference.create(
                      String.format("workflow_%s", name),
                      lastMigrated,
                      lastMigratedChange,
                      affectedChanges,
                      lastResolvedChange);

              ImmutableList<Change<O>> originVersions = ImmutableList.of();
              if (workflowOptions.infoIncludeVersions) {
                originVersions = oReader.getVersions();
              }

              return Info.create(
                  getOriginDescription(),
                  getDestinationDescription(),
                  ImmutableList.of(migrationRef),
                  originVersions);
            });
  }

  @Nullable
  private DestinationStatus getDestinationStatus(O revision)
      throws RepoException, ValidationException {
    if (getLastRevisionFlag() != null) {
      return new DestinationStatus(getLastRevisionFlag(), ImmutableList.of());
    }
    return createDryRunWriter(revision)
        .getDestinationStatus(getDestinationFiles(), getRevIdLabel());
  }

  String getRevIdLabel() {
    return customRevId != null ? customRevId : origin.getLabelName();
  }

  /**
   * Returns the label used to record the migrated origin revision in the destination.
   *
   * <p>In {@code CHANGE_REQUEST} mode, {@code custom_rev_id} only selects the label used to find
   * the baseline in the origin, so the origin's own label is written to the destination.
   */
  String getDestinationRevIdLabel() {
    return mode == CHANGE_REQUEST ? origin.getLabelName() : getRevIdLabel();
  }

  /** Create a writer that respects the effectiveDryRunMode value */
  Writer<D> createWriter(O revision) throws ValidationException {
    return destination.newWriter(new WriterContext(
        name,
        workflowOptions.workflowIdentityUser,
        effectiveDryRunMode,
        revision,
        destinationFiles.roots()));
  }

  /** Create a writer in dry-run mode */
  Writer<D> createDryRunWriter(O revision) throws ValidationException {
    return destination.newWriter(new WriterContext(
        name, workflowOptions.workflowIdentityUser,
        /*dryRun=*/true,
        revision,
        destinationFiles.roots()));
  }

  @Override
  public ImmutableSetMultimap<String, String> getOriginDescription() {
    return origin.describe(originFiles);
  }

  @Override
  public ImmutableSetMultimap<String, String> getDestinationDescription() {
    return destination.describe(destinationFiles);
  }

  @Override
  public ImmutableList<ImmutableSetMultimap<String, String>> getCredentialDescription() {
    ImmutableList.Builder<ImmutableSetMultimap<String, String>> allCreds = ImmutableList.builder();
    for (Map.Entry<String, ConfigItemDescription> entry :
        ImmutableMap.<String, ConfigItemDescription>
            of("origin", origin, "destination", destination).entrySet()) {
      allCreds.addAll(entry.getValue().describeCredentials(entry.getKey()));
    }
    return allCreds.build();
  }

  public Glob getOriginFiles() {
    return originFiles;
  }

  public Glob getDestinationFiles() {
    return destinationFiles;
  }

  public Console getConsole() {
    return console;
  }

  public WorkflowOptions getWorkflowOptions() {
    return workflowOptions;
  }

  public boolean isForce() {
    return force;
  }

  @Nullable
  @VisibleForTesting
  public Transformation getReverseTransformForCheck() {
    return reverseTransformForCheck;
  }

  public boolean isVerbose() {
    return verbose;
  }

  @Nullable
  String getLastRevisionFlag() {
    return lastRevisionFlag;
  }

  boolean isInitHistory() {
    return initHistoryFlag;
  }

  public WorkflowMode getMode() {
    return mode;
  }

  @Override
  public String getModeString() {
    return mode.toString();
  }

  boolean isCheckLastRevState() {
    return checkLastRevState;
  }

  boolean isDryRunMode() {
    return effectiveDryRunMode;
  }

  public boolean isDryRunModeField() {
    return dryRunModeField;
  }

  public boolean isCheckout() {
    return checkout;
  }

  /**
   * Migration identity tries to create a stable identifier for the migration that is stable between
   * Copybara invocations for the same reference. For example it will contain the copy.bara.sky
   * config file location relative to the root, the workflow name or the context reference used in
   * the request.
   *
   * <p>This identifier can be used by destinations to reuse code reviews, etc.
   */
  String getMigrationIdentity(Revision requestedRevision, TransformWork transformWork) {
    boolean contextRefDefined = requestedRevision.contextReference() != null;
    // In iterative mode we want to use the revision, since we could have an export from
    // git.origin(master) -> git.gerrit_destination. In that case we want to create one change
    // per origin commit. We are loosing some destination change reuse on cases like rebase (for
    // example git.github_pr_origin -> gerrit. But we can fix this kind of issues in the future
    // if we want to support it (for example with a custom identity using labels).
    String ctxRef = contextRefDefined  && mode != WorkflowMode.ITERATIVE
        ? requestedRevision.contextReference()
        : requestedRevision.asString();
    if (changeIdentity.isEmpty()) {
      return Identity.computeIdentity(
          "ChangeIdentity",
          ctxRef,
          this.name,
          mainConfigFile.getIdentifier(),
          workflowOptions.workflowIdentityUser);
    }
    StringBuilder sb = new StringBuilder();
    for (Token token : changeIdentity) {
      if (token.getType().equals(TokenType.LITERAL)) {
        sb.append(token.getValue());
      } else if (token.getValue().equals(COPYBARA_CONFIG_PATH_IDENTITY_VAR)) {
        sb.append(mainConfigFile.getIdentifier());
      } else if (token.getValue().equals(COPYBARA_WORKFLOW_NAME_IDENTITY_VAR)) {
        sb.append(this.name);
      } else if (token.getValue().equals(COPYBARA_REFERENCE_IDENTITY_VAR)) {
        sb.append(ctxRef);
      } else if (token.getValue().startsWith(COPYBARA_REFERENCE_LABEL_VAR)) {
        String label = token.getValue().substring(COPYBARA_REFERENCE_LABEL_VAR.length());
        String labelValue = transformWork.getLabel(label);
        if (labelValue == null) {
          console.warn(String.format(
              "Couldn't find label '%s'. Using the default identity algorithm", label));
          return Identity.computeIdentity(
              "ChangeIdentity",
              ctxRef,
              this.name,
              mainConfigFile.getIdentifier(),
              workflowOptions.workflowIdentityUser);
        }
        sb.append(labelValue);
      }
    }
    return Identity.hashIdentity(
        MoreObjects.toStringHelper("custom_identity").add("text", sb.toString()),
        workflowOptions.workflowIdentityUser);
  }

  @Override
  public ConfigFile getMainConfigFile() {
    return mainConfigFile;
  }

  public Profiler profiler() {
    return generalOptions.profiler();
  }

  public EventMonitors eventMonitors() {
    return generalOptions.eventMonitors();
  }

  Supplier<ImmutableMap<String, ConfigFile>> getAllConfigFiles() {
    return allConfigFiles;
  }

  public GeneralOptions getGeneralOptions() {
    return generalOptions;
  }

  public JjOptions getJjOptions() {
    return jjOptions;
  }

  public ImmutableList<Action> getAfterMigrationActions() {
    return afterMigrationActions;
  }

  public ImmutableList<Action> getAfterAllMigrationActions() {
    return afterAllMigrationActions;
  }

  ImmutableList<DestinationEffect> runHooks(
      ImmutableList<DestinationEffect> effects,
      ImmutableList<Action> actions,
      LazyResourceLoader<Endpoint> originEndpoint,
      LazyResourceLoader<Endpoint> destinationEndpoint,
      @Nullable Revision resolvedRef)
      throws ValidationException, RepoException {
    SkylarkConsole console = new SkylarkConsole(getConsole());

    List<DestinationEffect> hookDestinationEffects = new ArrayList<>();
    for (Action action : actions) {
      try (ProfilerTask ignored2 = profiler().start(action.getName())) {
        logger.atInfo().log("Running after migration hook: %s", action.getName());
        FinishHookContext context =
            new FinishHookContext(
                action,
                originEndpoint,
                destinationEndpoint,
                ImmutableList.copyOf(effects),
                generalOptions.labels,
                resolvedRef,
                console);
        action.run(context);
        hookDestinationEffects.addAll(context.getNewDestinationEffects());
      }
    }
    return ImmutableList.<DestinationEffect>builder()
        .addAll(effects)
        .addAll(hookDestinationEffects)
        .build();
  }

  ImmutableList<Token> getChangeIdentity() {
    return changeIdentity;
  }

  public boolean isSetRevId() {
    return setRevId;
  }

  boolean isSmartPrune() {
    return smartPrune;
  }

  public boolean isMergeImport() {
    return mergeImport != null;
  }

  public MergeImportConfiguration getMergeImport() {
    return mergeImport;
  }

  public boolean isConsistencyFileMergeImport() {
    return isMergeImport()
        && getMergeImport().useConsistencyFile()
        && getConsistencyFilePath() != null;
  }

  // return whether the consistency file merge behavior has been toggled off
  public boolean disableConsistencyMergeImport() {
    return workflowOptions.disableConsistencyMergeImport;
  }

  @Nullable
  public String getConsistencyFilePath() {
    if (consistencyFileConfig == null) {
      return null;
    }
    return consistencyFileConfig.path();
  }

  @Nullable
  public ConsistencyFileConfiguration getConsistencyFileConfig() {
    return consistencyFileConfig;
  }

  @Nullable
  public AutoPatchfileConfiguration getAutoPatchfileConfiguration() {
    return autoPatchfileConfiguration;
  }

  public boolean isMigrateNoopChanges() {
    return migrateNoopChanges;
  }

  @Nullable
  public String customRevId() {
    return customRevId;
  }

  public Glob getReversibleCheckIgnoreFiles() {
    return reversibleCheckIgnoreFiles;
  }

  @Nullable
  public String getExpectedFixedRef() {
    return expectedFixedRef;
  }

  @Nullable
  public String getPinnedFixedRef() {
    return pinnedFixedRef;
  }

  @Override
  public ImmutableList<StarlarkThread.CallStackEntry> getDefinitionStack() {
    return definitionStack;
  }

  /**
   * Returns the Starlark call stack's captured local variables for each level.
   *
   * <p>These are only filled if the capture-definition-stack-locals option is set on the workflow.
   * The outer list aligns to the definition stack's order. The inner map is a mapping of local
   * variable names to string representations of the variable values, for each level of the stack. A
   * special variable __line_in_parent_file is also added to allow uniquely identifying each level's
   * workflow, even if the same workflow type is used multiple times within the same config.
   */
  public ImmutableList<ImmutableMap<String, String>> getDefinitionStackLocals() {
    return definitionStackLocals;
  }
}
