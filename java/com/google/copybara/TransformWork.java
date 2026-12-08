/*
 * Copyright (C) 2016 Google LLC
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

import static com.google.copybara.exception.ValidationException.checkCondition;
import static java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ImmutableMultimap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.common.flogger.FluentLogger;
import com.google.copybara.authoring.Author;
import com.google.copybara.doc.annotations.DocSignaturePrefix;
import com.google.copybara.doc.annotations.Example;
import com.google.copybara.exception.RepoException;
import com.google.copybara.exception.ValidationException;
import com.google.copybara.jj.JjRepository;
import com.google.copybara.revision.Change;
import com.google.copybara.revision.Changes;
import com.google.copybara.revision.Revision;
import com.google.copybara.treestate.TreeState;
import com.google.copybara.util.Glob;
import com.google.copybara.util.console.Console;
import java.io.IOException;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import javax.annotation.Nullable;
import net.starlark.java.annot.Param;
import net.starlark.java.annot.ParamType;
import net.starlark.java.annot.StarlarkBuiltin;
import net.starlark.java.annot.StarlarkMethod;
import net.starlark.java.eval.Dict;
import net.starlark.java.eval.EvalException;
import net.starlark.java.eval.Sequence;
import net.starlark.java.eval.Starlark;
import net.starlark.java.eval.StarlarkList;
import net.starlark.java.eval.StarlarkValue;

/**
 * Contains information related to an on-going process of repository transformation.
 *
 * <p>This object is passed to the user defined functions in Skylark so that they can personalize
 * the commit message, change the author or in the future run custom transformations.
 */
@SuppressWarnings("unused")
@StarlarkBuiltin(
    name = "TransformWork",
    doc =
        "Data about the set of changes that are being migrated. It includes information about"
            + " changes like: the author to be used for commit, change message, etc. You receive a"
            + " TransformWork object as an argument when defining a <a"
            + " href='#core.dynamic_transform'><code>dynamic transform</code></a>.")
@DocSignaturePrefix("ctx")
public final class TransformWork extends CheckoutFileSystem
    implements SkylarkContext<TransformWork>, StarlarkValue {

  private static final FluentLogger logger = FluentLogger.forEnclosingClass();

  static final String COPYBARA_CONTEXT_REFERENCE_LABEL = "COPYBARA_CONTEXT_REFERENCE";
  // This is an alias which got usage by being supported for some fields.
  // TODO (hsudhof) remove usage and port other code that implements labels without TransformWork
  static final String CONTEXT_REFERENCE_LABEL = "CONTEXT_REFERENCE";

  static final String COPYBARA_LAST_REV = "COPYBARA_LAST_REV";
  static final String COPYBARA_CURRENT_REV = "COPYBARA_CURRENT_REV";
  static final String COPYBARA_CURRENT_REV_DATE_TIME = "COPYBARA_CURRENT_REV_DATE_TIME";
  static final String COPYBARA_CURRENT_MESSAGE = "COPYBARA_CURRENT_MESSAGE";
  static final String COPYBARA_AUTHOR = "COPYBARA_AUTHOR";
  static final String COPYBARA_CURRENT_MESSAGE_TITLE = "COPYBARA_CURRENT_MESSAGE_TITLE";

  static final String COPYBARA_CONFIG_PATH_LABEL = "COPYBARA_CONFIG_PATH";

  static final String COPYBARA_WORKFLOW_NAME_LABEL = "COPYBARA_WORKFLOW_NAME";

  private Metadata metadata;
  private final Changes changes;
  private final Console console;
  private final MigrationInfo migrationInfo;
  private final Revision resolvedReference;
  private final TreeState treeState;
  private final boolean insideExplicitTransform;
  @Nullable
  private final Revision lastRev;
  @Nullable
  private final Revision currentRev;
  private final Dict<?, ?> skylarkTransformParams;
  private final LazyResourceLoader<Endpoint> originApi;
  private final LazyResourceLoader<Endpoint> destinationApi;
  private final ResourceSupplier<DestinationReader> destinationReader;
  @Nullable private final DestinationInfo destinationInfo;
  @Nullable private final LazyResourceLoader<JjRepository> jjRepo;
  @Nullable private final Glob destinationFiles;
  private final boolean primaryPass;
  private final String mode;

  public TransformWork(
      Path checkoutDir,
      Metadata metadata,
      Changes changes,
      Console console,
      MigrationInfo migrationInfo,
      Revision resolvedReference,
      LazyResourceLoader<Endpoint> originApi,
      LazyResourceLoader<Endpoint> destinationApi,
      ResourceSupplier<DestinationReader> destinationReader,
      String mode) {
    this(
        checkoutDir,
        metadata,
        changes,
        console,
        migrationInfo,
        resolvedReference,
        new TreeState(checkoutDir),
        /* insideExplicitTransform= */ false,
        /* lastRev= */ null,
        /* currentRev= */ null,
        Dict.empty(),
        originApi,
        destinationApi,
        destinationReader,
        /* destinationInfo= */ null,
        /* jjRepo= */ null,
        /* destinationFiles= */ null,
        /* primaryPass= */ true,
        mode);
  }

  private TransformWork(
      Path checkoutDir,
      Metadata metadata,
      Changes changes,
      Console console,
      MigrationInfo migrationInfo,
      Revision resolvedReference,
      TreeState treeState,
      boolean insideExplicitTransform,
      @Nullable Revision lastRev,
      @Nullable Revision currentRev,
      Dict<?, ?> skylarkTransformParams,
      LazyResourceLoader<Endpoint> originApi,
      LazyResourceLoader<Endpoint> destinationApi,
      ResourceSupplier<DestinationReader> destinationReader,
      @Nullable DestinationInfo destinationInfo,
      @Nullable LazyResourceLoader<JjRepository> jjRepo,
      @Nullable Glob destinationFiles,
      boolean primaryPass,
      String mode) {
    super(checkoutDir);
    this.metadata = Preconditions.checkNotNull(metadata);
    this.changes = changes;
    this.console = console;
    this.migrationInfo = migrationInfo;
    this.resolvedReference = Preconditions.checkNotNull(resolvedReference);
    this.treeState = treeState;
    this.insideExplicitTransform = insideExplicitTransform;
    this.lastRev = lastRev;
    this.currentRev = currentRev;
    this.skylarkTransformParams = skylarkTransformParams;
    this.originApi = Preconditions.checkNotNull(originApi);
    this.destinationApi = Preconditions.checkNotNull(destinationApi);
    this.destinationReader = Preconditions.checkNotNull(destinationReader);
    this.destinationInfo = destinationInfo;
    this.jjRepo = jjRepo;
    this.destinationFiles = destinationFiles;
    this.primaryPass = primaryPass;
    this.mode = mode;
  }

  /**
   * A description of the migrated changes to include in the destination's change description. The
   * destination may add more boilerplate text or metadata.
   */
  @StarlarkMethod(name = "message", doc = "Message to be used in the change", structField = true)
  public String getMessage() {
    return metadata.message();
  }

  /** The workflow mode. */
  @StarlarkMethod(name = "mode", doc = "The workflow mode", structField = true)
  public String getMode() {
    return this.mode;
  }

  @StarlarkMethod(name = "author", doc = "Author to be used in the change", structField = true)
  public Author getAuthor() {
    return metadata.author();
  }

  @StarlarkMethod(
      name = "params",
      doc = "Parameters for the function if created with core.dynamic_transform",
      structField = true)
  public Dict<?, ?> getParams() {
    return skylarkTransformParams;
  }

  @StarlarkMethod(
      name = "set_message",
      doc = "Update the message to be used in the change",
      parameters = {@Param(name = "message")})
  public void setMessage(String message) {
    this.metadata = this.metadata.withMessage(message);
  }

  public Metadata getMetadata() {
    return metadata;
  }

  public void addHiddenLabels(Dict<String, String> hiddenLabels) {
    this.metadata = metadata.withHiddenLabels(ImmutableListMultimap.copyOf(hiddenLabels.entrySet()));
  }

  public void addHiddenLabels(ImmutableMultimap<String, String> hiddenLabels) {
    this.metadata = metadata.withHiddenLabels(hiddenLabels);
  }

  @StarlarkMethod(
      name = "run",
      doc =
          "Run a glob or a transform. For example:<br>"
              + "<code>files = ctx.run(glob(['**.java']))</code><br>or<br>"
              + "<code>ctx.run(core.move(\"foo\", \"bar\"))</code><br>or<br>",
      parameters = {
        @Param(
            name = "runnable",
            doc =
                "When `runnable` is a `glob`, returns a list of files in the workdir which it"
                    + " matches.</br></br>When `runnable` is a `transformation`, runs it in the"
                    + " workdir.",
            allowedTypes = {
              @ParamType(type = Glob.class),
              @ParamType(type = Transformation.class),
            }),
      })
  public Object run(Object runnable)
      throws EvalException, IOException, ValidationException, RepoException {
    if (runnable instanceof Glob) {
      return list((Glob) runnable);
    } else if (runnable instanceof Transformation) {
      // Can never trust the cache when inside a dynamic transform. This makes the cache
      // more-or-less useless here.
      this.treeState.clearCache();
      return ((Transformation) runnable).transform(this);
    }

    throw Starlark.errorf(
        "Only globs or transforms can be run, but '%s' is of type %s",
        runnable, runnable.getClass());
  }

  @StarlarkMethod(name = "success", doc = "The status returned by a successful Transformation")
  @Example(
      title = "Define a dynamic transformation",
      before = "Create a custom transformation which is successful.",
      code = "def my_transform(ctx):\n" + "  # do some stuff\n" + "  return ctx.success()",
      after = "For compatibility reasons, returning nothing is the same as returning success.")
  public TransformationStatus success() {
    return TransformationStatus.success();
  }

  @StarlarkMethod(
      name = "noop",
      doc = "The status returned by a no-op Transformation",
      parameters = {@Param(name = "message")})
  @Example(
      title = "Define a dynamic transformation",
      before = "Create a custom transformation which fails.",
      code =
          "def my_transform(ctx):\n"
              + "  # do some stuff\n"
              + "  return ctx.noop('Error! The transform didn\\'t do anything.')")
  public TransformationStatus noop(String message) {
    return TransformationStatus.noop(message);
  }

  @StarlarkMethod(
      name = "add_label",
      doc = "Add a label to the end of the description",
      parameters = {
        @Param(name = "label", doc = "The label to add"),
        @Param(name = "value", doc = "The new value for the label"),
        @Param(
            name = "separator",
            doc = "The separator to use for the label",
            defaultValue = "\"=\""),
        @Param(
            name = "hidden",
            doc = "Don't show the label in the message but only keep it internally",
            named = true,
            positional = false,
            defaultValue = "False"),
      })
  public void addLabel(String label, String value, String separator, boolean hidden)
      throws ValidationException {
    if (hidden) {
      addHiddenLabels(ImmutableListMultimap.of(label, value));
    } else {
      setMessage(ChangeMessage.parseMessage(getMessage())
          .withLabel(label, separator, value)
          .toString());
    }
  }

  @StarlarkMethod(
      name = "add_or_replace_label",
      doc = "Replace an existing label or add it to the end of the description",
      parameters = {
        @Param(name = "label", doc = "The label to add/replace"),
        @Param(name = "value", doc = "The new value for the label"),
        @Param(
            name = "separator",
            doc = "The separator to use for the label",
            defaultValue = "\"=\""),
      })
  public void addOrReplaceLabel(String label, String value, String separator)
      throws ValidationException {
    setMessage(ChangeMessage.parseMessage(getMessage())
        .withNewOrReplacedLabel(label, separator, value)
        .toString());
  }

  @StarlarkMethod(
      name = "add_text_before_labels",
      doc = "Add a text to the description before the labels paragraph",
      parameters = {@Param(name = "text")})
  public void addTextBeforeLabels(String text) {
    ChangeMessage message = ChangeMessage.parseMessage(getMessage());
    message = message.withText(message.getText() + '\n' + text);
    setMessage(message.toString());
  }

  @StarlarkMethod(
      name = "replace_label",
      doc = "Replace a label if it exist in the message",
      parameters = {
        @Param(name = "label", doc = "The label to replace"),
        @Param(name = "value", doc = "The new value for the label"),
        @Param(
            name = "separator",
            doc = "The separator to use for the label",
            defaultValue = "\"=\""),
        @Param(
            name = "whole_message",
            doc =
                "By default Copybara only looks in the last paragraph for labels to replace. If"
                    + " True, replace labels in the entire message.",
            defaultValue = "False"),
      })
  public void replaceLabel(String labelName, String value, String separator, Boolean wholeMessage)
      throws ValidationException {
    setMessage(parseMessage(wholeMessage)
        .withReplacedLabel(labelName, separator, value)
        .toString());
  }

  @StarlarkMethod(
      name = "remove_label",
      doc = "Remove a label from the message if present",
      parameters = {
        @Param(name = "label", doc = "The label to delete"),
        @Param(
            name = "whole_message",
            doc =
                "By default Copybara only looks in the last paragraph for labels to replace. If"
                    + " True, replace labels in the entire message.",
            defaultValue = "False"),
      })
  public void removeLabel(String label, Boolean wholeMessage) throws ValidationException {
    String newMessage = parseMessage(wholeMessage).withRemovedLabelByName(label).toString();
    setMessage(newMessage);
  }

  public void removeLabelWithValue(String label, String value, Boolean wholeMessage)
      throws ValidationException {
    setMessage(parseMessage(wholeMessage).withRemovedLabelByNameAndValue(label, value).toString());
  }

  @StarlarkMethod(
      name = "now_as_string",
      doc = "Get current date as a string",
      parameters = {
        @Param(
            name = "format",
            doc =
                "The format to use. See:"
                    + " https://docs.oracle.com/javase/8/docs/api/java/time/format/DateTimeFormatter.html"
                    + " for details.",
            defaultValue = "\"yyyy-MM-dd\""),
        @Param(
            name = "zone",
            doc =
                "The timezone id to use. See"
                    + " https://docs.oracle.com/javase/8/docs/api/java/time/ZoneId.html. By"
                    + " default UTC ",
            defaultValue = "\"UTC\"")
      })
  public String formatDate(String format, String zone) {
    return DateTimeFormatter.ofPattern(format).format(ZonedDateTime.now(ZoneId.of(zone)));
  }

  private ChangeMessage parseMessage(boolean wholeMessage) {
    return wholeMessage
        ? ChangeMessage.parseAllAsLabels(getMessage())
        : ChangeMessage.parseMessage(getMessage());
  }

  private static final String FIND_LABEL_DETAILS =
      "First it looks at the generated message (that is, labels that might have been added by"
          + " previous transformations), then it looks in all the commit messages being imported"
          + " and finally in the resolved reference passed in the CLI.";

  @StarlarkMethod(
      name = "find_label",
      doc =
          "Tries to find a label. "
              + FIND_LABEL_DETAILS
              + " Returns the first such label value found this way.",
      parameters = {@Param(name = "label", doc = "The label to find")},
      allowReturnNones = true)
  @Nullable
  public String getLabel(String label) {
    Sequence<String> labelValues = findLabelValues(label, /* all= */ false);
    return labelValues.isEmpty() ? null : Iterables.getLast(labelValues);
  }

  @StarlarkMethod(
      name = "find_all_labels",
      doc = "Tries to find all the values for a label. " + FIND_LABEL_DETAILS,
      parameters = {@Param(name = "label", doc = "The label to find")})
  public Sequence<String> getAllLabels(String label) {
    return findLabelValues(label, /*all=*/true);
  }

  @StarlarkMethod(
      name = "origin_api",
      doc =
          "Returns an api handle for the origin repository. Methods available depend on the origin "
              + "type. Use with extreme caution, as external calls can make workflow "
              + "non-deterministic and possibly irreversible. Can have side effects in dry-run"
              + "mode.")
  public Endpoint getOriginApi() throws ValidationException, RepoException {
    return originApi.load(console);
  }

  @StarlarkMethod(
      name = "destination_api",
      doc =
          "Returns an api handle for the destination repository. Methods available depend on the "
              + "destination type. Use with extreme caution, as external calls can make workflow "
              + "non-deterministic and possibly irreversible. Can have side effects in dry-run"
              + "mode.")
  public Endpoint getDestinationApi() throws ValidationException, RepoException {
    return destinationApi.load(console);
  }

  @StarlarkMethod(
      name = "destination_reader",
      doc =
          "Returns a handle to read files from the destination, if supported by the destination.")
  public DestinationReader getDestinationReader() throws ValidationException, RepoException {
    return destinationReader.get();
  }

  @StarlarkMethod(
      name = "destination_info",
      doc =
          "Returns an object to store additional configuration and data for the destination."
              + " An object is only returned if supported by the destination.",
      allowReturnNones = true)
  @Nullable
  public DestinationInfo getDestinationInfo() {
    return destinationInfo;
  }

  private Sequence<String> findLabelValues(String label, boolean all) {
    Map<String, ImmutableList<String>> coreLabels = getCoreLabels();
    if (coreLabels.containsKey(label)) {
      return StarlarkList.immutableCopyOf(coreLabels.get(label));
    }
    ArrayList<String> result = new ArrayList<>();
    ImmutableList<LabelFinder> msgLabel = getLabelInMessage(label);
    if (!msgLabel.isEmpty()) {
      result.addAll(Lists.transform(msgLabel, LabelFinder::getValue));
      if (!all) {
        return StarlarkList.immutableCopyOf(result);
      }
    }
    ImmutableSet<String> values = metadata.hiddenLabels().get(label);
    if (!values.isEmpty()) {
      if (!all) {
        return StarlarkList.immutableCopyOf(ImmutableList.of(Iterables.getLast(values)));
      } else {
        result.addAll(values);
      }
    }

    // Try to find the label in the current changes migrated. We prioritize current
    // changes over resolvedReference. Since in iterative mode this would be more
    // specific to the current migration.
    Sequence<? extends Change<?>> currentChanges = changes.getCurrent();
    for (Change<?> change : currentChanges) {
      Sequence<String> val = change.getLabelsAllForSkylark().get(label);
      if (val != null) {
        result.addAll(val);
        if (!all) {
          return StarlarkList.immutableCopyOf(result);
        }
      }
      ImmutableList<String> revVal = change.getRevision().associatedLabel(label);
      if (!revVal.isEmpty()) {
        result.addAll(revVal);
        if (!all) {
          return StarlarkList.immutableCopyOf(result);
        }
      }
    }

    if (currentChanges.isEmpty() && currentRev != null) {
      // Find the label in the current revision.
      // We can get here if --same-version is used, as currentChanges will be empty.
      ImmutableList<String> currentRevLabel = currentRev.associatedLabels().get(label);
      if (!currentRevLabel.isEmpty()) {
        result.addAll(currentRevLabel);
        if (!all) {
          return StarlarkList.immutableCopyOf(result);
        }
      }
    }

    // Try to find the label in the resolved reference
    ImmutableList<String> resolvedRefLabel = resolvedReference.associatedLabels().get(label);
    if (result.addAll(resolvedRefLabel) && !all) {
      return StarlarkList.immutableCopyOf(result);
    }

    return StarlarkList.immutableCopyOf(result);
  }

  /**
   * Search for a label in the current message. We are less strict and look in the whole message.
   */
  private ImmutableList<LabelFinder> getLabelInMessage(String name) {
    return parseMessage(/*wholeMessage= */true).getLabels().stream()
        .filter(label -> label.isLabel(name)).collect(ImmutableList.toImmutableList());
  }

  @StarlarkMethod(
      name = "set_author",
      doc = "Update the author to be used in the change",
      parameters = {@Param(name = "author")})
  public void setAuthor(Author author) {
    this.metadata = this.metadata.withAuthor(author);
  }

  @StarlarkMethod(name = "changes", doc = "List of changes that will be migrated",
      structField = true)
  public Changes getChanges() {
    return changes;
  }

  @StarlarkMethod(name = "console", doc = "Get an instance of the console to report errors or"
      + " warnings", structField = true)
  public Console getConsole() {
    return console;
  }

  @StarlarkMethod(
      name = "fill_template",
      doc = "Replaces variables in templates with the values from this revision.",
      parameters = {
        @Param(name = "template", doc = "The template to use", named = true),
      })
  @Example(
      title = "Use the SHA1 in a string",
      before = "Create a custom transformation which is successful.",
      code = "filled_template = ctx.fill_template('Current Revision: ${GIT_SHORT_SHA1}')",
      after = "filled_template will contain (for example) 'Current Revision: abcdef12'")
  public String filLTemplate(String template) throws ValidationException {
    return LabelFinder.mapLabels(this::getAllLabels, template);
  }

  public MigrationInfo getMigrationInfo() {
    return migrationInfo;
  }

  public Revision getResolvedReference() {
    return resolvedReference;
  }

  public Revision getCurrentRev() {
    return currentRev;
  }

  /** Returns the origin revision of the previous migration, or {@code null} if there is none. */
  @Nullable
  public Revision getLastRev() {
    return lastRev;
  }

  public boolean isInsideExplicitTransform() {
    return insideExplicitTransform;
  }

  /**
   * Create a clone of the transform work but use a different console.
   */
  public TransformWork withConsole(Console newConsole) {
    return new TransformWork(
        getCheckoutDir(),
        metadata,
        changes,
        Preconditions.checkNotNull(newConsole),
        migrationInfo,
        resolvedReference,
        treeState,
        insideExplicitTransform,
        lastRev,
        currentRev,
        skylarkTransformParams,
        originApi,
        destinationApi,
        destinationReader,
        destinationInfo,
        jjRepo,
        destinationFiles,
        primaryPass,
        mode);
  }

  /**
   * Clear the TreeState cache, unless we can confirm that it is up-to-date.
   */
  public void validateTreeStateCache() {
    treeState.maybeClearCache();
  }

  @Override
  public TransformWork withParams(Dict<?, ?> params) {
    Preconditions.checkNotNull(params);
    return new TransformWork(
        getCheckoutDir(),
        metadata,
        changes,
        console,
        migrationInfo,
        resolvedReference,
        treeState,
        insideExplicitTransform,
        lastRev,
        currentRev,
        params,
        originApi,
        destinationApi,
        destinationReader,
        destinationInfo,
        jjRepo,
        destinationFiles,
        primaryPass,
        mode);
  }

  @VisibleForTesting
  public TransformWork withChanges(Changes changes) {
    Preconditions.checkNotNull(changes);
    return new TransformWork(
        getCheckoutDir(),
        metadata,
        changes,
        console,
        migrationInfo,
        resolvedReference,
        treeState,
        insideExplicitTransform,
        lastRev,
        currentRev,
        skylarkTransformParams,
        originApi,
        destinationApi,
        destinationReader,
        destinationInfo,
        jjRepo,
        destinationFiles,
        primaryPass,
        mode);
  }

  @VisibleForTesting
  public TransformWork withLastRev(@Nullable Revision previousRef) {
    return new TransformWork(
        getCheckoutDir(),
        metadata,
        changes,
        console,
        migrationInfo,
        resolvedReference,
        treeState,
        insideExplicitTransform,
        previousRef,
        currentRev,
        skylarkTransformParams,
        originApi,
        destinationApi,
        destinationReader,
        destinationInfo,
        jjRepo,
        destinationFiles,
        primaryPass,
        mode);
  }

  @VisibleForTesting
  public TransformWork withResolvedReference(Revision resolvedReference) {
    Preconditions.checkNotNull(resolvedReference);
    return new TransformWork(
        getCheckoutDir(),
        metadata,
        changes,
        console,
        migrationInfo,
        resolvedReference,
        treeState,
        insideExplicitTransform,
        lastRev,
        currentRev,
        skylarkTransformParams,
        originApi,
        destinationApi,
        destinationReader,
        destinationInfo,
        jjRepo,
        destinationFiles,
        primaryPass,
        mode);
  }

  public TransformWork insideExplicitTransform() {
    Preconditions.checkNotNull(resolvedReference);
    return new TransformWork(
        getCheckoutDir(),
        metadata,
        changes,
        console,
        migrationInfo,
        resolvedReference,
        treeState,
        /* insideExplicitTransform= */ true,
        lastRev,
        currentRev,
        skylarkTransformParams,
        originApi,
        destinationApi,
        destinationReader,
        destinationInfo,
        jjRepo,
        destinationFiles,
        primaryPass,
        mode);
  }

  public TransformWork withCurrentRev(Revision currentRev) {
    Preconditions.checkNotNull(currentRev);
    return new TransformWork(
        getCheckoutDir(),
        metadata,
        changes,
        console,
        migrationInfo,
        resolvedReference,
        treeState,
        insideExplicitTransform,
        lastRev,
        currentRev,
        skylarkTransformParams,
        originApi,
        destinationApi,
        destinationReader,
        destinationInfo,
        jjRepo,
        destinationFiles,
        primaryPass,
        mode);
  }

  public TransformWork withDestinationInfo(@Nullable DestinationInfo newDestinationInfo) {
    return new TransformWork(
        getCheckoutDir(),
        metadata,
        changes,
        console,
        migrationInfo,
        resolvedReference,
        treeState,
        insideExplicitTransform,
        lastRev,
        currentRev,
        skylarkTransformParams,
        originApi,
        destinationApi,
        destinationReader,
        newDestinationInfo,
        jjRepo,
        destinationFiles,
        primaryPass,
        mode);
  }

  /**
   * Creates a clone of this transform work that loads its {@link JjRepository} from {@code
   * jjRepoLoader}.
   *
   * <p>{@code jjRepoLoader} should be memoized (see {@link LazyResourceLoader#memoized}); it is
   * invoked on every call to {@link #getJjRepository()}.
   */
  public TransformWork withJjRepository(LazyResourceLoader<JjRepository> jjRepoLoader) {
    Preconditions.checkNotNull(jjRepoLoader);
    return new TransformWork(
        getCheckoutDir(),
        metadata,
        changes,
        console,
        migrationInfo,
        resolvedReference,
        treeState,
        insideExplicitTransform,
        lastRev,
        currentRev,
        skylarkTransformParams,
        originApi,
        destinationApi,
        destinationReader,
        destinationInfo,
        jjRepoLoader,
        destinationFiles,
        primaryPass,
        mode);
  }

  /**
   * Returns the workflow's {@link JjRepository}.
   *
   * @throws ValidationException if no JJ repository loader was configured for this work context
   * @throws RepoException if loading the repository fails
   */
  public JjRepository getJjRepository() throws RepoException, ValidationException {
    checkCondition(jjRepo != null, "jj repository is not available in this context.");
    return jjRepo.load(console);
  }

  /**
   * Creates a clone of this transform work that exposes the workflow's {@code destination_files}
   * glob to transformations that need to read the matching destination baseline files.
   */
  public TransformWork withDestinationFiles(Glob destinationFiles) {
    Preconditions.checkNotNull(destinationFiles);
    return new TransformWork(
        getCheckoutDir(),
        metadata,
        changes,
        console,
        migrationInfo,
        resolvedReference,
        treeState,
        insideExplicitTransform,
        lastRev,
        currentRev,
        skylarkTransformParams,
        originApi,
        destinationApi,
        destinationReader,
        destinationInfo,
        jjRepo,
        destinationFiles,
        primaryPass,
        mode);
  }

  /**
   * Returns the workflow's {@code destination_files} glob.
   *
   * @throws ValidationException if the destination files were not configured for this work context
   */
  public Glob getDestinationFiles() throws ValidationException {
    checkCondition(
        destinationFiles != null, "destination_files are not available in this context.");
    return destinationFiles;
  }

  /**
   * Creates a clone of this transform work marked as either the primary migration pass or a
   * secondary pass (such as a baseline pass for smart_prune, merge_import, or regenerate).
   */
  public TransformWork withPrimaryPass(boolean primaryPass) {
    return new TransformWork(
        getCheckoutDir(),
        metadata,
        changes,
        console,
        migrationInfo,
        resolvedReference,
        treeState,
        insideExplicitTransform,
        lastRev,
        currentRev,
        skylarkTransformParams,
        originApi,
        destinationApi,
        destinationReader,
        destinationInfo,
        jjRepo,
        destinationFiles,
        primaryPass,
        mode);
  }

  /**
   * Returns {@code true} if this is the workflow's primary transformation pass, or {@code false}
   * if it is a secondary pass on a baseline checkout.
   */
  public boolean isPrimaryPass() {
    return primaryPass;
  }

  /**
   * Update mutable state from another worker data.
   */
  public void updateFrom(TransformWork skylarkWork) {
    metadata = skylarkWork.metadata;
  }

  public TreeState getTreeState() {
    return treeState;
  }

  /**
   * Return the map of internal core labels.
   *
   * <p/> We use a Map instead of Multimap so that we can differentiate the label exists but
   * we don't have a value.
   */
  private Map<String, ImmutableList<String>> getCoreLabels() {
    Map<String, ImmutableList<String>> labels = new HashMap<>();
    // if there isn't a human readable ref, just go back to the (unoften) non-readable ref
    String ctxRef =
        !Strings.isNullOrEmpty(resolvedReference.contextReference())
            ? resolvedReference.contextReference()
            : resolvedReference.fixedReference();
    labels.put(COPYBARA_CONTEXT_REFERENCE_LABEL, ctxRef == null
        ? ImmutableList.of()
        : ImmutableList.of(ctxRef));
    // Alias to capture a parallel development
    labels.put(CONTEXT_REFERENCE_LABEL, labels.get(COPYBARA_CONTEXT_REFERENCE_LABEL));

    labels.put(COPYBARA_LAST_REV, lastRev == null
        ? ImmutableList.of()
        // Skip anything after space in the revision, since we might include metadata like
        // snapshot number, etc. that is subject to change.
        : ImmutableList.of(lastRev.asString().replaceAll(" .*", "")));

    labels.put(COPYBARA_CURRENT_REV, currentRev == null
        ? ImmutableList.of()
        // Skip anything after space in the revision, since we might include metadata like
        // snapshot number, etc. that is subject to change.
        : ImmutableList.of(
            currentRev.asString().replaceAll(" .*", "")));

    setDateForCurrentRev(labels);

    labels.put(COPYBARA_CURRENT_MESSAGE, ImmutableList.of(getMessage()));
    labels.put(COPYBARA_AUTHOR, ImmutableList.of(getAuthor().getName(), getAuthor().getEmail()));
    labels.put(COPYBARA_CURRENT_MESSAGE_TITLE,
        ImmutableList.of(Change.extractFirstLine(metadata.message())));
    return labels;
  }

  private void setDateForCurrentRev(Map<String, ImmutableList<String>> labels) {
    if (currentRev == null) {
      labels.put(COPYBARA_CURRENT_REV_DATE_TIME, ImmutableList.of());
      return;
    }
    ZonedDateTime time = null;
    try {
      time = currentRev.readTimestamp();
    } catch (RepoException e) {
      console
          .warn("Cannot access date for change " + currentRev.asString() + ": " + e.getMessage());
      logger.atWarning().withCause(e).log(
          "Cannot access readTimestamp for revision: %s", currentRev);
    }
    labels.put(
        COPYBARA_CURRENT_REV_DATE_TIME,
        time != null ? ImmutableList.of(ISO_OFFSET_DATE_TIME.format(time)) : ImmutableList.of());
  }

  @Override
  public void onFinish(Object result, SkylarkContext<TransformWork> context)
      throws ValidationException {
    checkCondition(
        result == null || result.equals(Starlark.NONE),
        "Transform work cannot return any result but returned: %s",
        result);
  }

  public interface ResourceSupplier<T> {

    T get() throws ValidationException, RepoException;
  }
}
