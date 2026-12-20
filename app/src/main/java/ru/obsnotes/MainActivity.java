package ru.obsnotes;

import android.content.*;
import android.net.Uri;
import android.os.*;
import android.widget.*;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.*;
import java.io.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import ru.obsnotes.ui.*;

/** Navigation and asynchronous orchestration. Markdown rules and all form data live in core. */
public final class MainActivity extends AppCompatActivity {
  private Ui ui;
  private SharedPreferences prefs;
  private EditorRecovery recovery;
  private UsageHistory usage;
  private SectionVisibilityPrefs sectionVisibility;
  private PasswordStore passwords;
  private final Runnable expirePassword = this::schedulePasswordExpiry;

  private void schedulePasswordExpiry() {
    handler.removeCallbacks(expirePassword);
    // The Handler clock pauses in deep sleep. The session uses elapsedRealtime.
    long remaining = passwords.session.remaining();
    if (remaining > 0) handler.postDelayed(expirePassword, remaining);
  }

  private SafVaultStorage storage;
  private VaultRepository repository;
  private DiaryIndex index = new DiaryIndex();
  private final ExecutorService io = Executors.newSingleThreadExecutor();
  private final ExecutorService navigationIo = Executors.newSingleThreadExecutor();
  private Future<?> navigationJob;
  private final ExecutorService availabilityIo = Executors.newSingleThreadExecutor();
  private Future<?> availabilityJob, secondDayJob;
  private final ExecutorService calendarIo = Executors.newSingleThreadExecutor();
  private android.app.Dialog dateCalendar;
  private DayScreen.Controls dayControls;
  private EditorDateRow editorDateRow;
  private final NextDayAvailability nextDays = new NextDayAvailability();
  private final NextDayAvailability secondDays = new NextDayAvailability(2);
  private long navigationVersion;
  private boolean navigationPending = false, polling = false;
  private final ExecutorService relationIo = Executors.newSingleThreadExecutor();
  private java.util.concurrent.atomic.AtomicBoolean relationCancelled;
  private Future<?> relationJob;
  private RelationsScreen relationsScreen;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private String vault = "", path = "", screen = "day", lastError;
  private LocalDate day = LocalDate.now();
  private Markdown template = new Markdown(""), document;
  private DayContentRules contentRules = DayContentRules.EMPTY;
  private EditorState editor;
  private final BlockSelection selection = new BlockSelection();
  private WorkDaily.Note workNote;
  private String workError;

  private record WorkState(WorkDaily.Note note, String error) {}

  private WorkState readWork(VaultStorage selected, LocalDate date) {
    try {
      return new WorkState(WorkDaily.load(selected, date), null);
    } catch (Exception error) {
      return new WorkState(null, "Рабочая заметка недоступна");
    }
  }

  private void setWork(WorkState loaded) {
    workNote = loaded.note();
    workError = loaded.error();
  }

  private record DayViewport(
      String path, int y, boolean controlsCollapsed, DayScreen.Anchor anchor) {}

  private DayViewport editorOrigin;
  private boolean busy = false, connected = false;
  private volatile boolean destroying;
  private boolean foreground = false, conflictPending = false;
  private android.app.Dialog conflictDialog;
  private String sectionQuery = "";
  private final ExecutorService weatherIo = Executors.newSingleThreadExecutor();
  private Future<?> weatherJob;
  private long weatherVersion;
  private boolean weatherLoading;
  private String checklistPath = "", checklistText = "";
  private DailyChecklist.Context checklistContext;
  private final Set<String> expanded = new HashSet<>(Set.of("## Заметки"));
  private final Runnable poll =
      new Runnable() {
        public void run() {
          if (connected
              && screen.equals("day")
              && !busy
              && !polling
              && !navigationPending
              && document != null) {
            checkNextDay();
            refreshQuietly();
          }
          if (screen.equals("editor") && !busy) checkNextDay();
          handler.postDelayed(this, 5000);
        }
      };

  @Override
  public void onCreate(Bundle saved) {
    super.onCreate(saved);
    getDelegate().setLocalNightMode(AppCompatDelegate.MODE_NIGHT_YES);
    androidx.core.view.WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
    ui = new Ui(this);
    prefs = getSharedPreferences("obsnotes", MODE_PRIVATE);
    recovery = new EditorRecovery(prefs);
    usage = new UsageHistory(prefs);
    sectionVisibility = new SectionVisibilityPrefs(prefs);
    passwords = new PasswordStore(prefs);
    vault = prefs.getString("vault", "");
    if (saved != null) {
      day = LocalDate.parse(saved.getString("day", LocalDate.now().toString()));
      screen = saved.getString("screen", "day");
    }
    getOnBackPressedDispatcher()
        .addCallback(
            this,
            new OnBackPressedCallback(true) {
              public void handleOnBackPressed() {
                if (busy) return;
                if (screen.equals("relations")) closeRelations();
                else if (screen.equals("section-visibility")) showSettings();
                else if (!screen.equals("day")) home();
                else {
                  setEnabled(false);
                  getOnBackPressedDispatcher().onBackPressed();
                  setEnabled(true);
                }
              }
            });
    showDay();
    if (!vault.isEmpty()) connect(vault);
  }

  @Override
  protected void onResume() {
    super.onResume();
    schedulePasswordExpiry();
    foreground = true;
    if (conflictPending && editor != null) showConflict();
    handler.postDelayed(poll, 1000);
  }

  @Override
  protected void onPause() {
    foreground = false;
    handler.removeCallbacks(poll);
    if (dateCalendar != null) dateCalendar.dismiss();
    if (editor != null
        && connected
        && screen.equals("editor")
        && !busy
        && (conflictDialog == null || !conflictDialog.isShowing())) {
      if (editor.sensitive || SecretText.has(editor.original)) recovery.save(editor, vault);
      else saveEditor();
    }
    super.onPause();
  }

  @Override
  protected void onSaveInstanceState(Bundle out) {
    if (editor != null && !busy) recovery.save(editor, vault);
    out.putString("day", day.toString());
    out.putString("screen", screen);
    super.onSaveInstanceState(out);
  }

  @Override
  protected void onDestroy() {
    destroying = true;
    cancelWeather();
    passwords.close();
    weatherIo.shutdownNow();
    if (conflictDialog != null) conflictDialog.dismiss();
    handler.removeCallbacksAndMessages(null);
    cancelRelations();
    relationIo.shutdownNow();
    cancelNavigation();
    navigationIo.shutdownNow();
    availabilityIo.shutdownNow();
    if (dateCalendar != null) dateCalendar.dismiss();
    calendarIo.shutdownNow();
    io.shutdown();
    super.onDestroy();
  }

  private interface Work<T> {
    T run() throws Exception;
  }

  private <T> void work(Work<T> job, Consumer<T> done) {
    if (busy) return;
    busy = true;
    ui.busy(true);
    ui.error(null);
    io.execute(
        () -> {
          try {
            T result = job.run();
            runOnUiThread(
                () -> {
                  if (isDestroyed()) return;
                  busy = false;
                  ui.busy(false);
                  updateDateArrows();
                  lastError = null;
                  done.accept(result);
                });
          } catch (Exception error) {
            runOnUiThread(
                () -> {
                  if (isDestroyed()) return;
                  busy = false;
                  ui.busy(false);
                  updateDateArrows();
                  lastError = DayNavigation.message(error);
                  ui.error(lastError);
                  if ((error instanceof VaultRepository.Conflict || DayNavigation.missing(error))
                      && editor != null) {
                    conflictPending = true;
                    if (foreground) showConflict();
                  }
                });
          }
        });
  }

  private record Loaded(
      SafVaultStorage storage,
      VaultRepository repository,
      DiaryIndex index,
      DiaryIndex.Opened opened,
      DayContentRules rules,
      WorkState work,
      VaultRepository.Conflict conflict) {}

  private void connect(String value) {
    if (dateCalendar != null) dateCalendar.dismiss();
    nextDays.clear();
    secondDays.clear();
    passwords.close();
    handler.removeCallbacks(expirePassword);
    cancelWeather();
    checklistContext = null;
    cancelNavigation();
    work(
        () -> {
          SafVaultStorage s = new SafVaultStorage(this, Uri.parse(value));
          s.validate();
          String folder =
              UUID.nameUUIDFromBytes(value.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                  .toString();
          VaultRepository r =
              new VaultRepository(
                  s, new FileJournal(new File(getFilesDir(), "journals/" + folder).toPath()));
          VaultRepository.Conflict conflict = null;
          try {
            r.recover();
          } catch (VaultRepository.Conflict changed) {
            conflict = changed;
          }
          DiaryIndex next = new DiaryIndex();
          return new Loaded(
              s, r, next, next.open(s, day), DayContentRules.load(s), readWork(s, day), conflict);
        },
        loaded -> {
          storage = loaded.storage;
          repository = loaded.repository;
          template = loaded.opened.template();
          contentRules = loaded.rules;
          setWork(loaded.work);
          document = loaded.opened.document();
          path = loaded.opened.path();
          selection.clear();
          vault = value;
          connected = true;
          index = loaded.index;
          prefs.edit().putString("vault", value).apply();
          if (recovery.load(vault) != null) restoreEditor();
          else showDay();
          if (loaded.conflict != null) {
            lastError = loaded.conflict.getMessage();
            ui.error(lastError);
            if (editor != null) {
              conflictPending = true;
              if (foreground) showConflict();
            }
          }
        });
  }

  private void cancelNavigation() {
    navigationVersion++;
    navigationPending = false;
    if (navigationJob != null) navigationJob.cancel(true);
    if (ui != null && !busy) ui.loading(false);
  }

  private void navigateTo(LocalDate requested, boolean refresh) {
    if (busy) return;
    cancelNavigation();
    if (!connected) {
      showDay();
      return;
    }
    if (!refresh && requested.equals(day) && document != null) {
      if (editor != null) recovery.save(editor, vault);
      editor = null;
      lastError = null;
      showDay();
      return;
    }
    if (editor != null) recovery.save(editor, vault);
    long token = navigationVersion;
    String origin = screen;
    EditorState form = editor;
    SafVaultStorage selectedStorage = storage;
    DayNavigation.View current = new DayNavigation.View(day, path, document);
    navigationPending = true;
    ui.loading(true);
    ui.error(null);
    navigationJob =
        navigationIo.submit(
            () -> {
              try {
                DayNavigation.Result result =
                    DayNavigation.open(selectedStorage, current, requested);
                DayContentRules rules =
                    result.opened() ? DayContentRules.load(selectedStorage) : null;
                WorkState requestedWork =
                    result.opened() ? readWork(selectedStorage, requested) : null;
                runOnUiThread(
                    () -> {
                      if (isDestroyed()
                          || token != navigationVersion
                          || storage != selectedStorage
                          || !screen.equals(origin)
                          || editor != form) return;
                      navigationPending = false;
                      ui.loading(false);
                      if (!result.opened()) {
                        lastError = result.error();
                        ui.error(lastError);
                        return;
                      }
                      if (editor != null) recovery.save(editor, vault);
                      editor = null;
                      day = result.view().date();
                      selection.clear();
                      path = result.view().path();
                      document = result.view().document();
                      contentRules = rules;
                      setWork(requestedWork);
                      lastError = null;
                      showDay();
                    });
              } catch (Exception error) {
                runOnUiThread(
                    () -> {
                      if (!isDestroyed() && token == navigationVersion) {
                        navigationPending = false;
                        ui.loading(false);
                        lastError = DayNavigation.message(error);
                        ui.error(lastError);
                      }
                    });
              }
            });
  }

  private void refreshQuietly() {
    if (polling || busy) return;
    polling = true;
    String previous = document.text, requested = path;
    WorkDaily.Note previousWork = workNote;
    LocalDate requestedDay = day;
    SafVaultStorage selectedStorage = storage;
    io.execute(
        () -> {
          try {
            String fresh = selectedStorage.read(requested);
            WorkState freshWork = readWork(selectedStorage, requestedDay);
            Markdown parsed = fresh.equals(previous) ? null : new Markdown(fresh);
            runOnUiThread(
                () -> {
                  if (isDestroyed()) return;
                  polling = false;
                  if (storage == selectedStorage
                      && screen.equals("day")
                      && path.equals(requested)
                      && document != null
                      && document.text.equals(previous)
                      && (!fresh.equals(previous)
                          || !Objects.equals(
                              previousWork == null ? null : previousWork.document().text,
                              freshWork.note() == null ? null : freshWork.note().document().text)
                          || !Objects.equals(workError, freshWork.error()))) {
                    if (parsed != null) document = parsed;
                    setWork(freshWork);
                    showDayKeepingPosition();
                  }
                });
          } catch (Exception error) {
            runOnUiThread(
                () -> {
                  if (isDestroyed()) return;
                  polling = false;
                  if (storage == selectedStorage && screen.equals("day") && path.equals(requested))
                    ui.error(DayNavigation.message(error));
                });
          }
        });
  }

  private void showDay() {
    releaseRelationsScreen();
    editorDateRow = null;
    screen = "day";
    dayControls =
        DayScreen.show(
            ui,
            day,
            document,
            template,
            workNote,
            path,
            selection,
            contentRules,
            hiddenSections(document),
            connected,
            nextDayIsAvailable(),
            expanded,
            sectionQuery,
            new DayScreen.Actions() {
              public void select(DayContentRules.Item item) {
                if (busy) return;
                String sourcePath = item.path().isEmpty() ? path : item.path();
                Markdown source = sourcePath.equals(path) ? document : workNote.document();
                selection.toggle(sourcePath, source, item.original());
              }

              public void editSelection() {
                startBatch();
              }

              public void selectionReset() {
                selection.clear();
              }

              public void reorder(Markdown.Block from, Markdown.Block to, String sourcePath) {
                reorderBlocks(from, to, sourcePath);
              }

              public void settings() {
                if (!busy) showSettings();
              }

              public void pickVault() {
                chooseVault();
              }

              public void navigate(int delta) {
                if (!busy && (delta <= 0 || nextDayIsAvailable())) {
                  navigateTo(day.plusDays(delta), false);
                }
              }

              public void chooseDate() {
                showDateCalendar();
              }

              public void add(String heading) {
                if (!busy) startEditor(null, heading);
              }

              public void edit(Markdown.Block block) {
                if (!busy) startEditor(block, block.section().heading());
              }

              public void edit(Markdown.Block block, String sourcePath) {
                if (!busy)
                  startEditor(
                      block, sourcePath.isEmpty() ? block.section().heading() : WorkDaily.ROUTE);
              }

              public void refresh() {
                if (busy) return;
                checklistContext = null;
                navigateTo(LocalDate.now(), true);
              }

              public void searchChanged(String value) {
                sectionQuery = value;
              }

              public void delete(Markdown.Block block, boolean projection) {
                deleteBlock(block, projection);
              }

              public void delete(Markdown.Block block, boolean projection, String sourcePath) {
                deleteBlock(block, projection, sourcePath);
              }

              public void toggle(DiaryTasks.Task task) {
                toggleTask(task);
              }

              public void appendTask(DiaryTasks.Task task) {
                if (busy || document == null) return;
                cancelWeather();
                cancelNavigation();
                try {
                  editor = EditorState.editTask(path, document, template, task);
                  recovery.save(editor, vault);
                  showEditor();
                } catch (IllegalArgumentException error) {
                  ui.error(error.getMessage());
                }
              }

              public void weather() {
                startWeather();
              }

              public void checklist(
                  Consumer<List<DailyChecklist.Row>> loaded, Consumer<String> failed) {
                loadChecklist(loaded, failed);
              }
            });
    if (lastError != null) ui.error(lastError);
    else if (workError != null) ui.error(workError);
    checkNextDay();
  }

  private void showDateCalendar() {
    if (busy || !connected || dateCalendar != null && dateCalendar.isShowing()) return;
    SafVaultStorage selectedStorage = storage;
    DayContentRules rules = contentRules;
    CalendarDays.Day current =
        document == null ? null : new CalendarDays.Day(day, CalendarDays.assess(document, rules));
    dateCalendar =
        DayCalendarDialog.show(
            ui,
            day,
            current,
            (month, known, loaded, failed) -> {
              var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
              Future<?> job =
                  calendarIo.submit(
                      () -> {
                        try {
                          CalendarDays.load(
                              selectedStorage,
                              month,
                              rules,
                              known,
                              () -> cancelled.get() || Thread.currentThread().isInterrupted(),
                              entry ->
                                  runOnUiThread(
                                      () -> {
                                        if (!isDestroyed() && !cancelled.get())
                                          loaded.accept(entry);
                                      }));
                        } catch (Exception error) {
                          if (!cancelled.get())
                            runOnUiThread(
                                () -> {
                                  if (!isDestroyed() && !cancelled.get())
                                    failed.accept(DayNavigation.message(error));
                                });
                        }
                      });
              return () -> {
                cancelled.set(true);
                job.cancel(true);
              };
            },
            selected -> navigateTo(selected, false));
  }

  private boolean nextDayIsAvailable() {
    return connected && nextDays.available(vault, day);
  }

  private void updateDateArrows() {
    if (screen.equals("day") && dayControls != null)
      Ui.setArrowEnabled(dayControls.next(), !busy && nextDayIsAvailable());
    else if (screen.equals("editor") && editorDateRow != null)
      editorDateRow.setForwardEnabled(
          !busy && nextDays.available(vault, editorDateRow.selected()),
          !busy && secondDays.available(vault, editorDateRow.selected()));
  }

  private void checkNextDay() {
    if (!connected) return;
    boolean editing = screen.equals("editor") && editorDateRow != null;
    if (!editing && !screen.equals("day")) return;
    LocalDate reference = editing ? editorDateRow.selected() : day;
    availabilityJob = probeDay(nextDays, reference, availabilityJob);
    if (editing) secondDayJob = probeDay(secondDays, reference, secondDayJob);
    updateDateArrows();
  }

  private Future<?> probeDay(NextDayAvailability cache, LocalDate reference, Future<?> previous) {
    var request = cache.request(vault, reference, SystemClock.elapsedRealtime());
    if (request == null) return previous;
    if (previous != null) previous.cancel(true);
    SafVaultStorage selectedStorage = storage;
    return availabilityIo.submit(
        () -> {
          boolean available;
          try {
            available = request.exists(selectedStorage);
          } catch (Exception error) {
            // A failed background probe never blocks navigation or changes the displayed note.
            available = false;
          }
          boolean result = available;
          runOnUiThread(
              () -> {
                if (isDestroyed() || storage != selectedStorage) return;
                if (cache.complete(request, result, SystemClock.elapsedRealtime()))
                  updateDateArrows();
              });
        });
  }

  private DayViewport dayViewport() {
    int y = ui.scroll.getScrollY();
    var anchor = dayControls == null || y == 0 ? null : dayControls.anchor(ui, y);
    return new DayViewport(path, y, ui.controlsCollapsed(), anchor);
  }

  private void showDayKeepingPosition() {
    showDayAt(dayViewport());
  }

  private void showDayAt(DayViewport origin) {
    showDay();
    if (origin == null || !origin.path().equals(path)) return;
    if (origin.controlsCollapsed()) ui.collapseControls();
    var scroll = ui.scroll;
    var controls = dayControls;
    ui.afterLayout(
        scroll,
        () -> {
          int y =
              controls == null ? origin.y() : controls.restoredY(ui, origin.anchor(), origin.y());
          scroll.scrollTo(0, y);
        });
  }

  private void home() {
    if (editor != null) {
      saveEditor();
      return;
    }
    cancelNavigation();
    if (editor != null) recovery.save(editor, vault);
    editor = null;
    showDay();
    if (connected && document != null && !polling) refreshQuietly();
  }

  private void startBatch() {
    if (busy || document == null) return;
    cancelWeather();
    cancelNavigation();
    try {
      Map<String, Markdown> sources = new LinkedHashMap<>();
      sources.put(path, document);
      if (workNote != null) sources.put(workNote.path(), workNote.document());
      editor =
          EditorBatch.create(path, document, template, workNote, selection.ordered(path, sources));
      selection.clear();
      recovery.save(editor, vault);
      showEditor();
    } catch (IllegalArgumentException error) {
      ui.error(error.getMessage());
    }
  }

  private void reorderBlocks(Markdown.Block from, Markdown.Block to, String sourcePath) {
    if (busy || document == null) return;
    String physicalPath = sourcePath.isEmpty() ? path : sourcePath;
    Markdown before = physicalPath.equals(path) ? document : workNote.document();
    BlockOrder.Result[] result = new BlockOrder.Result[1];
    applyDayChange(
        physicalPath,
        before,
        () -> {
          result[0] = BlockOrder.move(before, from, to);
          return result[0].document();
        },
        after -> selection.reordered(physicalPath, before, after, result[0].positions()));
  }

  private void startEditor(Markdown.Block block, String heading) {
    cancelWeather();
    cancelNavigation();
    if (document == null) return;
    try {
      if (heading.equals(WorkDaily.ROOT) || heading.equals(WorkDaily.ROUTE)) {
        editor = WorkDaily.editor(path, document, workNote, block, template);
      } else {
        editor =
            block == null
                ? EditorState.newNote(path, document, template, heading)
                : EditorState.editing(path, document, template, block);
        WorkDaily.snapshot(editor, workNote);
      }
    } catch (IllegalArgumentException error) {
      ui.error(error.getMessage());
      return;
    }
    recovery.save(editor, vault);
    showEditor();
  }

  private void restoreEditor() {
    cancelWeather();
    cancelNavigation();
    editor = recovery.load(vault);
    if (editor != null) showEditor();
  }

  private void showEditor() {
    if (screen.equals("day")) {
      editorOrigin = dayViewport();
      dayControls = null;
    }
    releaseRelationsScreen();
    cancelNavigation();
    editor.initializeRoutes(template);
    editor.enableParts(template);
    if (editor.parts != null)
      for (var part : editor.parts.parts) part.form().initializeRoutes(template);
    screen = "editor";
    EditorScreen.show(
        ui,
        editor,
        template,
        prefs.getString("weatherCity", "vidnoe"),
        new EditorScreen.Actions() {
          public void back() {
            if (!busy) home();
          }

          public void save() {
            saveEditor();
          }

          public void changed() {
            recovery.save(editor, vault);
          }

          public void part(int index) {
            if (editor.parts != null) editor.parts.selected = index;
          }

          public void sections() {
            pickTarget();
          }

          public void routesChanged() {
            recovery.save(editor, vault);
            showEditor();
          }

          public void valueTarget() {
            pickRouteReplacement(0, true);
          }

          public void replaceRoute(int index) {
            pickRouteReplacement(index);
          }

          public void replaceTag(EditorState.TagChip tag) {
            pickTagReplacement(tag);
          }

          public void dateChanged(EditorDateRow row) {
            editorDateRow = row;
            checkNextDay();
          }

          public void destination() {
            pickDestination();
          }

          public void destination(int days) {
            if (editor != null) {
              var form = editor.activePart();
              chooseEditorDay(
                  editor, form.partId, RelativeDates.shortcut(form.destinationPath, days));
            }
          }

          public void tags(boolean oneLine, boolean person, int cursor) {
            pickTags(oneLine, person, cursor);
          }

          public void root() {
            if (!busy) {
              try {
                if (editor.parts != null) editor.parts.makeRoot(editor.parts.selected);
                else {
                  editor.restoreRootMetadata();
                  editor.text = Events.root(editor.text);
                }
                recovery.save(editor, vault);
                showEditor();
              } catch (IllegalArgumentException e) {
                ui.error(e.getMessage());
              }
            }
          }

          public void link() {
            pickRoot(null);
          }

          public void editLink(String key) {
            pickRoot(key);
          }

          public void deleteRoot() {
            if (busy) return;
            try {
              if (editor.parts != null) editor.parts.deleteRoot(editor.parts.selected);
              else editor.deleteRootMetadata();
              recovery.save(editor, vault);
              showEditor();
            } catch (IllegalArgumentException error) {
              ui.error(error.getMessage());
            }
          }

          public void related() {
            showRelations();
          }

          public void secret(int start, int end) {
            toggleSecret(start, end);
          }

          public void weatherLocation() {
            chooseWeatherLocation();
          }

          public void fetchWeather() {
            loadWeather();
          }
        });
    ui.loading(weatherLoading);
  }

  private void pickTarget() {
    if (busy) return;
    EditorState form = editor.activePart();
    var catalog = form.routingCatalog(template);
    List<Routing.Choice> choices = routeChoices(catalog);
    SearchPicker.show(
        ui,
        "Разделы",
        choices,
        catalog::pickerLabel,
        true,
        form.pickerRoutes(),
        choicesToCheck -> validatePartRoutes(form, choicesToCheck),
        catalog::searchLabel,
        selected -> {
          try {
            form.applyRoutes(selected, catalog);
            recovery.save(editor, vault);
            showEditor();
          } catch (IllegalArgumentException error) {
            ui.error(error.getMessage());
          }
        });
  }

  private String validatePartRoutes(EditorState form, List<Routing.Choice> choices) {
    return editor.parts == null
        ? form.validateRoutes(choices)
        : editor.parts.validateRoutes(form, choices);
  }

  private List<Routing.Choice> routeChoices(Routing.Catalog catalog) {
    return routeChoices(catalog, false);
  }

  private List<Routing.Choice> routeChoices(Routing.Catalog catalog, boolean detach) {
    EditorState form = editor.activePart();
    var visibility = hiddenFor(form);
    return usage
        .load(vault)
        .rankedRoutes(
            catalog.choices.stream()
                .filter(c -> !visibility.hidden(c.target().heading()))
                .filter(
                    c ->
                        detach
                            || !form.editFields && !form.valueBound()
                            || c.target().kind() == Markdown.Kind.SECTION)
                .filter(
                    c ->
                        form.fresh
                            || !form.sourcePath.equals(form.destinationPath)
                            || c.target().kind() == Markdown.Kind.SECTION
                            || c.target().line() < form.start
                            || c.target().line() >= form.end)
                .collect(java.util.stream.Collectors.toList()));
  }

  private void pickRouteReplacement(int index) {
    pickRouteReplacement(index, false);
  }

  private void pickRouteReplacement(int index, boolean detach) {
    if (busy) return;
    EditorState form = editor.activePart();
    var catalog = form.routingCatalog(template);
    var current = form.routes.isEmpty() ? catalog.resolve(form.target()) : form.routes.get(index);
    var choices =
        routeChoices(catalog, detach).stream()
            .filter(c -> c.equals(current) || !form.routes.contains(c))
            .filter(
                c ->
                    index == 0
                        || c.target().kind() == Markdown.Kind.SECTION && !c.crossId().isEmpty())
            .collect(java.util.stream.Collectors.toList());
    SearchPicker.show(
        ui,
        detach ? "Назначение значения" : index == 0 ? "Основной раздел" : "Дополнительный раздел",
        choices,
        catalog::pickerLabel,
        false,
        List.of(current),
        selected -> {
          EditorState candidate = form.copy();
          if (detach) candidate.removeValueTarget();
          return validatePartRoutes(candidate, candidate.replacingRoute(index, selected.get(0)));
        },
        catalog::searchLabel,
        selected -> {
          if (detach) form.removeValueTarget();
          form.replaceRoute(index, selected.get(0), catalog);
          recovery.save(editor, vault);
          showEditor();
        });
  }

  private void pickTagReplacement(EditorState.TagChip tag) {
    if (busy) return;
    EditorState form = editor.activePart();
    var catalog = form.routingCatalog(template);
    var options = TagChoices.of(template, tag.person(), tag.id());
    SearchPicker.show(
        ui,
        "Заменить метку",
        usage
            .load(vault)
            .ranked(
                hiddenFor(form).offered(options.items(), CrossReferences.Destination::heading),
                CrossReferences.Destination::heading),
        d -> d.id() + " · " + d.title(),
        !tag.person(),
        options.selected(),
        ignored -> null,
        true,
        catalog::tagSearchLabel,
        selected -> {
          try {
            form.editTagChip(
                tag,
                selected.stream()
                    .map(CrossReferences.Destination::id)
                    .collect(java.util.stream.Collectors.toList()),
                catalog);
            recovery.save(editor, vault);
            showEditor();
          } catch (IllegalArgumentException error) {
            ui.error(error.getMessage());
          }
        });
  }

  private record EditorDay(DiaryIndex.Day day, WorkState work) {}

  private void pickDestination() {
    if (busy) return;
    stopWeatherInEditor();
    EditorState owner = editor;
    EditorState part = owner.activePart();
    LocalDate selectedDay = RelativeDates.date(part.destinationPath);
    SafVaultStorage chosenStorage = storage;
    PastDayPicker.show(
        ui,
        selectedDay,
        (from, loaded, failed) ->
            io.execute(
                () -> {
                  try {
                    PastDays.Page page = PastDays.load(chosenStorage, from);
                    runOnUiThread(
                        () -> {
                          if (!isDestroyed()) loaded.accept(page);
                        });
                  } catch (Exception error) {
                    runOnUiThread(
                        () -> {
                          if (!isDestroyed())
                            failed.accept(
                                error.getMessage() == null
                                    ? "Не удалось загрузить дни"
                                    : error.getMessage());
                        });
                  }
                }),
        selected -> chooseEditorDay(owner, part.partId, selected.date()));
  }

  private void chooseEditorDay(EditorState owner, String partId, LocalDate date) {
    if (busy || editor != owner) return;
    stopWeatherInEditor();
    EditorState part =
        owner.parts == null
            ? owner
            : owner.parts.parts.stream()
                .map(EditorParts.Part::form)
                .filter(form -> form.partId.equals(partId))
                .findFirst()
                .orElse(null);
    if (part == null || RelativeDates.date(part.destinationPath).equals(date)) return;
    SafVaultStorage chosenStorage = storage;
    DiaryIndex chosenIndex = index;
    work(
        () -> {
          try {
            var loadedDay = chosenIndex.day(chosenStorage, date);
            return new EditorDay(loadedDay, readWork(chosenStorage, date));
          } catch (IOException error) {
            if (DayNavigation.missing(error)) return null;
            throw error;
          }
        },
        loaded -> {
          if (editor != owner) return;
          if (loaded == null) {
            lastError = DayNavigation.NOT_FOUND;
            ui.error(lastError);
            return;
          }
          try {
            WorkDaily.requireTarget(part, loaded.work().note());
          } catch (IllegalArgumentException missing) {
            ui.error(missing.getMessage());
            return;
          }
          part.chooseDay(loaded.day().path(), loaded.day().document().text);
          WorkDaily.snapshot(part, loaded.work().note());
          recovery.save(owner, vault);
          showEditor();
        });
  }

  private void pickTags(boolean oneLine, boolean person, int cursor) {
    if (busy || WorkDaily.selected(editor.activePart())) return;
    EditorState form = editor.activePart();
    var catalog = form.routingCatalog(template);
    SearchPicker.show(
        ui,
        oneLine ? "Показать строку в разделах" : "Показать блок в разделах",
        usage
            .load(vault)
            .ranked(
                hiddenFor(form)
                    .offered(
                        CrossReferences.selectable(template, person),
                        CrossReferences.Destination::heading),
                CrossReferences.Destination::heading),
        d -> d.id() + " · " + d.title(),
        true,
        List.of(),
        ignored -> null,
        catalog::tagSearchLabel,
        selected -> {
          form.addTags(
              cursor,
              selected.stream()
                  .map(CrossReferences.Destination::id)
                  .collect(java.util.stream.Collectors.toList()),
              oneLine,
              person);
          recovery.save(editor, vault);
          showEditor();
        });
  }

  private void pickRoot(String replacing) {
    if (busy) return;
    EditorState owner = editor;
    EditorState form = owner.activePart();
    int part = owner.parts == null ? -1 : owner.parts.selected;
    work(
        () ->
            LinkTarget.choices(
                owner, part, replacing, index.roots(storage, form, contentRules), contentRules),
        list ->
            SearchPicker.show(
                ui,
                replacing == null ? "Добавить связь" : "Изменить связь",
                list,
                LinkTarget::label,
                false,
                List.of(),
                ignored -> null,
                LinkTarget::searchText,
                selected -> {
                  var target = selected.get(0);
                  if (target.root() == null) {
                    applyLink(() -> owner.parts.addInternal(part, target.part(), replacing));
                    return;
                  }
                  var root = target.root();
                  work(
                      () -> index.rootSnapshot(storage, form, root),
                      snapshot ->
                          applyLink(
                              () -> {
                                if (owner.parts != null)
                                  owner.parts.addExternal(part, root, snapshot, replacing);
                                else
                                  form.addRootLink(
                                      root,
                                      snapshot,
                                      replacing == null
                                          ? null
                                          : Integer.parseInt(replacing.substring(4)));
                              }));
                }));
  }

  private void applyLink(Runnable change) {
    try {
      change.run();
      recovery.save(editor, vault);
      showEditor();
    } catch (IllegalArgumentException error) {
      ui.error(error.getMessage());
    }
  }

  private void cancelRelations() {
    if (relationCancelled != null) relationCancelled.set(true);
    if (relationJob != null) relationJob.cancel(true);
    relationCancelled = null;
    relationJob = null;
  }

  private void releaseRelationsScreen() {
    if (relationsScreen == null) return;
    cancelRelations();
    relationsScreen = null;
  }

  private void closeRelations() {
    if (busy) return;
    if (editor != null) showEditor();
    else home();
  }

  private void showRelations() {
    if (busy || editor == null) return;
    var part = editor.activePart();
    if (!Events.hasRelations(part.sourcePath, part.original)) {
      boolean pending =
          editor.parts != null
              && (editor.parts.isRoot(editor.parts.selected)
                  || !editor.parts.references(editor.parts.selected).isEmpty());
      Toast.makeText(
              this,
              pending ? "Сохраните связь, чтобы её открыть" : "У блока нет связей",
              Toast.LENGTH_SHORT)
          .show();
      return;
    }
    stopWeatherInEditor();
    cancelNavigation();
    var seed =
        new RelationTree.Seed(part.sourcePath, part.sourceSnapshot, part.start, part.original);
    editorDateRow = null;
    screen = "relations";
    var target = new RelationsScreen(ui, seed.key(), this::closeRelations, this::editRelated);
    relationsScreen = target;
    var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
    relationCancelled = cancelled;
    SafVaultStorage selectedStorage = storage;
    LocalDate sourceDay = day;
    relationJob =
        relationIo.submit(
            () -> {
              try {
                RelationTree.run(
                    selectedStorage,
                    seed,
                    sourceDay,
                    () -> cancelled.get() || Thread.currentThread().isInterrupted(),
                    result ->
                        runOnUiThread(
                            () -> {
                              if (!isDestroyed() && !cancelled.get()) target.update(result);
                            }));
              } catch (Exception error) {
                if (!cancelled.get())
                  runOnUiThread(
                      () -> {
                        if (!isDestroyed() && !cancelled.get())
                          target.failed(DayNavigation.message(error));
                      });
              }
            });
  }

  private record RelatedEditor(
      LocalDate day, Markdown note, Markdown.Block block, WorkState work) {}

  private void editRelated(RelationSearch.Related selected) {
    if (busy || relationsScreen == null) return;
    LocalDate selectedDay;
    try {
      selectedDay = RelativeDates.date(selected.path());
      if (!DiaryLayout.path(selectedDay).equals(selected.path()))
        throw new IllegalArgumentException();
    } catch (DateTimeException | IndexOutOfBoundsException | IllegalArgumentException invalid) {
      ui.error("Для редактирования откройте дневную заметку");
      return;
    }
    if (resumeRelated(selected)) return;
    Runnable open = () -> openRelated(selected, selectedDay);
    if (editor == null) open.run();
    else saveEditor(open);
  }

  private boolean resumeRelated(RelationSearch.Related selected) {
    if (editor == null || editor.parts == null) return false;
    for (int i = 0; i < editor.parts.parts.size(); i++) {
      var part = editor.parts.parts.get(i).form();
      if (!part.sourcePath.equals(selected.path())
          || part.start != selected.block().start()
          || !part.original.equals(selected.block().text())) continue;
      editor.parts.selectEnd(i);
      showEditor();
      return true;
    }
    return false;
  }

  private void openRelated(RelationSearch.Related selected, LocalDate selectedDay) {
    SafVaultStorage selectedStorage = storage;
    work(
        () -> {
          Markdown note = new Markdown(selectedStorage.read(selected.path()));
          Markdown.Block block =
              RelationSearch.currentBlock(note, selected)
                  .orElseThrow(() -> new IOException("Текстовый блок изменился"));
          return new RelatedEditor(
              selectedDay, note, block, readWork(selectedStorage, selectedDay));
        },
        opened -> {
          releaseRelationsScreen();
          day = opened.day();
          path = selected.path();
          document = opened.note();
          setWork(opened.work());
          checklistContext = null;
          selection.clear();
          sectionQuery = "";
          expanded.add(opened.block().section().heading());
          startEditor(opened.block(), opened.block().section().heading());
        });
  }

  private void saveEditor() {
    saveEditor(null);
  }

  private void showConflict() {
    if (editor == null || isDestroyed() || conflictDialog != null && conflictDialog.isShowing())
      return;
    conflictPending = false;
    conflictDialog =
        ConflictDialog.show(ui, !editor.conflictCopyText().isBlank(), this::resolveConflict);
  }

  private record ResolvedConflict(ConflictResolution.Opened opened, WorkState work) {}

  private void resolveConflict(boolean copy) {
    if (busy || editor == null) return;
    cancelWeather();
    EditorState form = editor;
    String selectedVault = vault;
    work(
        () -> {
          var result =
              ConflictResolution.resolve(
                  repository, storage, form, template, copy, LocalDateTime.now());
          recovery.clear(selectedVault);
          return new ResolvedConflict(result, readWork(storage, WorkDaily.date(result.path())));
        },
        result -> {
          editor = null;
          conflictPending = false;
          path = result.opened().path();
          day = LocalDate.parse(DiaryLayout.fileName(path).substring(0, 10));
          document = result.opened().document();
          setWork(result.work());
          finishEditorExit(null);
        });
  }

  private void saveEditor(Runnable after) {
    if (busy || editor == null) return;
    stopWeatherInEditor();
    cancelNavigation();
    if (editor.parts != null) editor.parts.sync();
    EditorState form = editor;
    EditorState opened = form.activePart();
    if (EditorRevision.unchanged(form, template)) {
      recovery.clear(vault);
      editor = null;
      conflictPending = false;
      lastError = null;
      finishEditorExit(after);
      return;
    }
    recovery.save(editor, vault);
    String selectedVault = vault;
    SafVaultStorage selectedStorage = storage;
    Markdown selectedTemplate = template;
    VaultRepository selectedRepository = repository;
    work(
        () -> {
          LocalDate targetDay =
              LocalDate.parse(DiaryLayout.fileName(opened.destinationPath).substring(0, 10));
          var changes =
              selectedRepository.planEditor(
                  form,
                  new Markdown(form.sourceSnapshot),
                  new Markdown(form.destinationSnapshot),
                  selectedTemplate,
                  targetDay,
                  LocalDateTime.now(),
                  CleanupRules.load(selectedStorage));
          var uses = SectionUsage.planned(form, selectedTemplate, changes);
          selectedRepository.commit(changes);
          usage.record(selectedVault, uses);
          recovery.clear(selectedVault);
          return changes;
        },
        changes -> {
          editor = null;
          if (!changes.isEmpty()) {
            if (!path.equals(opened.destinationPath)) checklistContext = null;
            path = opened.destinationPath;
            day = WorkDaily.date(path);
            var dailyChange =
                changes.stream().filter(c -> c.path().equals(path)).findFirst().orElse(null);
            document =
                new Markdown(
                    dailyChange == null ? opened.destinationSnapshot : dailyChange.after());
            String selectedWork = WorkDaily.path(day);
            var workChange =
                changes.stream()
                    .filter(c -> c.path().equals(selectedWork))
                    .findFirst()
                    .orElse(null);
            String workText = workChange != null ? workChange.after() : opened.workSnapshot;
            workNote =
                workText == null ? null : new WorkDaily.Note(selectedWork, new Markdown(workText));
            workError = null;
          }
          finishEditorExit(after);
        });
  }

  private void finishEditorExit(Runnable after) {
    DayViewport origin = editorOrigin;
    editorOrigin = null;
    if (after != null) after.run();
    else showDayAt(origin);
  }

  private void applyDayChange(String selectedPath, Markdown before, Work<Markdown> update) {
    applyDayChange(selectedPath, before, update, after -> {});
  }

  private void applyDayChange(
      String selectedPath, Markdown before, Work<Markdown> update, Consumer<Markdown> onApplied) {
    if (busy) return;
    VaultRepository selectedRepository = repository;
    work(
        () -> {
          Markdown after = update.run();
          selectedRepository.commit(DayEdits.change(selectedPath, before, after));
          return after;
        },
        after -> {
          if (path.equals(selectedPath)) document = after;
          else if (workNote != null && workNote.path().equals(selectedPath))
            workNote = new WorkDaily.Note(selectedPath, after);
          checklistContext = null;
          onApplied.accept(after);
          showDayKeepingPosition();
        });
  }

  private void deleteBlock(Markdown.Block block, boolean projection) {
    deleteBlock(block, projection, "");
  }

  private void deleteBlock(Markdown.Block block, boolean projection, String sourcePath) {
    if (busy || document == null) return;
    if (!sourcePath.isEmpty() && (workNote == null || !workNote.path().equals(sourcePath))) {
      ui.error("Рабочая заметка не найдена");
      return;
    }
    Markdown before = sourcePath.isEmpty() ? document : workNote.document();
    String selectedPath = sourcePath.isEmpty() ? path : sourcePath;
    SafVaultStorage selectedStorage = storage;
    String message =
        (projection
                ? "Удалится оригинал из раздела «"
                    + block.section().title()
                    + "» и его отображения.\n\n"
                : "")
            + CrossReferences.clean(block.text());
    if (message.length() > 220) message = message.substring(0, 220) + "…";
    if (!Events.rootId(block.text()).isEmpty())
      message += "\n\nСвязи с этим корнем перестанут открываться.";
    new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
        .setTitle("Удалить запись?")
        .setMessage(message)
        .setNegativeButton("Отмена", null)
        .setPositiveButton(
            "Удалить",
            (d, w) -> {
              applyDayChange(
                  selectedPath,
                  before,
                  () -> DayEdits.delete(before, block, CleanupRules.load(selectedStorage)));
            })
        .show();
  }

  private void toggleTask(DiaryTasks.Task task) {
    if (busy || document == null) return;
    Markdown before = document;
    LocalDate selectedDay = day;
    applyDayChange(path, before, () -> DiaryTasks.toggle(before, task, selectedDay));
  }

  private void loadChecklist(Consumer<List<DailyChecklist.Row>> loaded, Consumer<String> failed) {
    Markdown snapshot = document;
    String selectedPath = path;
    LocalDate selectedDay = day;
    SafVaultStorage selectedStorage = storage;
    if (checklistContext != null && checklistPath.equals(path)) {
      // Keep the table height stable during refresh; recompute facts from the new document now.
      loaded.accept(DailyChecklist.rows(snapshot, checklistContext, contentRules));
      if (checklistText.equals(snapshot.text)) return;
    }
    io.execute(
        () -> {
          try {
            var context = DailyChecklist.load(selectedStorage, selectedPath, selectedDay);
            runOnUiThread(
                () -> {
                  if (!isDestroyed()
                      && screen.equals("day")
                      && path.equals(selectedPath)
                      && document == snapshot) {
                    checklistContext = context;
                    checklistPath = selectedPath;
                    checklistText = snapshot.text;
                    loaded.accept(DailyChecklist.rows(snapshot, context, contentRules));
                  }
                });
          } catch (Exception error) {
            runOnUiThread(
                () -> {
                  if (!isDestroyed() && screen.equals("day") && path.equals(selectedPath))
                    failed.accept("Не удалось загрузить чеклист");
                });
          }
        });
  }

  private void startWeather() {
    if (busy || document == null) return;
    cancelWeather();
    cancelNavigation();
    try {
      editor = EditorState.weather(path, document);
      recovery.save(editor, vault);
      showEditor();
    } catch (IllegalArgumentException error) {
      ui.error(error.getMessage());
    }
  }

  private void cancelWeather() {
    weatherVersion++;
    weatherLoading = false;
    if (weatherJob != null) weatherJob.cancel(true);
  }

  private void stopWeatherInEditor() {
    cancelWeather();
    ui.loading(false);
  }

  private void chooseWeatherLocation() {
    if (busy) return;
    stopWeatherInEditor();
    WeatherLocationPicker.show(
        ui,
        prefs.getString("weatherCity", "vidnoe"),
        city -> {
          prefs.edit().putString("weatherCity", city).apply();
          showEditor();
        });
  }

  private void loadWeather() {
    if (busy || editor == null || weatherLoading) return;
    EditorState form = editor;
    String city = prefs.getString("weatherCity", "vidnoe");
    LocalDate date = LocalDate.parse(DiaryLayout.fileName(form.destinationPath).substring(0, 10));
    long token = ++weatherVersion;
    weatherLoading = true;
    ui.error(null);
    ui.loading(true);
    weatherJob =
        weatherIo.submit(
            () -> {
              try {
                var summary = WeatherSummary.fetch(city, date, ZoneId.systemDefault());
                runOnUiThread(() -> finishWeather(token, form, summary, null));
              } catch (Exception error) {
                runOnUiThread(
                    () ->
                        finishWeather(
                            token,
                            form,
                            null,
                            error.getMessage() == null
                                ? "Не удалось получить погоду"
                                : error.getMessage()));
              }
            });
  }

  private void finishWeather(long token, EditorState form, WeatherSummary summary, String error) {
    if (isDestroyed() || token != weatherVersion || editor != form) return;
    if (busy) {
      handler.postDelayed(() -> finishWeather(token, form, summary, error), 100);
      return;
    }
    weatherLoading = false;
    ui.loading(false);
    if (summary != null) {
      String before = editor.editableText();
      editor.addWeather(summary);
      if (!editor.editableText().equals(before)) {
        recovery.save(editor, vault);
        showEditor();
      }
    }
    if (error != null) ui.error(error);
  }

  private void changePassword(int operation) {
    if (busy) return;
    String selectedVault = vault;
    PasswordDialogs.settings(
        ui,
        operation,
        (first, second) ->
            work(
                () -> {
                  if (operation == 0) passwords.create(selectedVault, first, second);
                  else if (operation == 1 || operation == 2)
                    passwords.change(selectedVault, first, second, operation == 1);
                  else passwords.delete(selectedVault, first);
                  return true;
                },
                ok -> {
                  handler.removeCallbacks(expirePassword);
                  showSettings();
                }));
  }

  private void toggleSecret(int start, int end) {
    if (busy || editor == null) return;
    if (!passwords.exists(vault)) {
      ui.error("Сначала создайте пароль в настройках");
      return;
    }
    EditorState owner = editor;
    int part = owner.parts == null ? -1 : owner.parts.selected;
    String selectedVault = vault;
    Runnable apply =
        () ->
            work(
                () -> {
                  boolean used =
                      passwords.session.usePassword(
                          password -> {
                            if (owner.parts != null)
                              owner.parts.toggleSecret(part, start, end, password);
                            else owner.toggleSecret(password, template);
                          });
                  if (!used) throw new IllegalArgumentException("Введите пинкод снова");
                  recovery.save(owner, selectedVault);
                  return true;
                },
                ok -> {
                  if (editor == owner) showEditor();
                });
    if (passwords.session.isUnlocked()) {
      apply.run();
      return;
    }
    PasswordDialogs.unlock(
        ui,
        unlockPassword ->
            work(
                () -> {
                  passwords.unlock(selectedVault, unlockPassword);
                  if (destroying || isDestroyed()) passwords.close();
                  return true;
                },
                ok -> {
                  schedulePasswordExpiry();
                  if (editor == owner && vault.equals(selectedVault)) apply.run();
                }));
  }

  private HiddenSections hiddenSections(Markdown source) {
    return hiddenSections(source, workNote != null);
  }

  private HiddenSections hiddenSections(Markdown source, boolean withWork) {
    Markdown visibleTemplate =
        withWork
            ? new Markdown(template.text + "\n\n" + WorkDaily.ROOT + "\n" + WorkDaily.ROUTE + "\n")
            : template;
    return new HiddenSections(
        source == null ? new Markdown("") : source, visibleTemplate, sectionVisibility.load(vault));
  }

  private HiddenSections hiddenFor(EditorState form) {
    Markdown source =
        document != null && form.destinationSnapshot.equals(document.text)
            ? document
            : new Markdown(form.destinationSnapshot);
    return hiddenSections(source, form.workSnapshot != null);
  }

  private void showHiddenSections() {
    if (busy) return;
    screen = "section-visibility";
    var source = document == null ? new Markdown("") : document;
    String selectedVault = vault;
    SectionVisibilityScreen.show(
        ui,
        hiddenSections(source),
        new Routing.Catalog(source, template),
        this::showSettings,
        visibility -> sectionVisibility.save(selectedVault, visibility.explicit()));
  }

  private void showSettings() {
    cancelNavigation();
    screen = "settings";
    String folder =
        vault.isEmpty()
            ? ""
            : android.provider.DocumentsContract.getTreeDocumentId(Uri.parse(vault));
    SettingsScreen.show(
        ui,
        folder,
        repository != null,
        passwords.exists(vault),
        (int)
            hiddenSections(document).entries().stream()
                .filter(HiddenSections.Entry::hidden)
                .count(),
        new SettingsScreen.Actions() {
          public void back() {
            home();
          }

          public void chooseVault() {
            MainActivity.this.chooseVault();
          }

          public void recover() {
            work(
                () -> {
                  repository.recover();
                  return true;
                },
                ok -> home());
          }

          public void password(int operation) {
            changePassword(operation);
          }

          public void sections() {
            showHiddenSections();
          }

          public void keepFiles() {
            work(
                () -> {
                  repository.keepCurrentFiles();
                  return true;
                },
                ok -> home());
          }
        });
    if (lastError != null) ui.error(lastError);
    else if (workError != null) ui.error(workError);
  }

  private void chooseVault() {
    if (busy) return;
    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
    intent.addFlags(
        Intent.FLAG_GRANT_READ_URI_PERMISSION
            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
    startActivityForResult(intent, 10);
  }

  @Override
  public void onActivityResult(int request, int result, Intent data) {
    super.onActivityResult(request, result, data);
    if (request != 10 || result != RESULT_OK || data == null || data.getData() == null) return;
    Uri uri = data.getData();
    int flags =
        data.getFlags()
            & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
    try {
      if (flags != (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
        throw new SecurityException("Нужно разрешить чтение и запись");
      getContentResolver()
          .takePersistableUriPermission(
              uri, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
      connect(uri.toString());
    } catch (SecurityException e) {
      ui.error(e.getMessage());
    }
  }
}
