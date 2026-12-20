package ru.obsnotes.ui;

import android.widget.*;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import java.util.*;
import ru.obsnotes.*;

/** All metadata stays visible; common controls act on the paragraph at the caret. */
final class EditorPartsScreen {
  private EditorPartsScreen() {}

  /** One text field, with every paragraph's routing controls visible at the same time. */
  static void show(
      Ui ui,
      EditorState owner,
      Markdown template,
      String weatherCity,
      EditorScreen.Actions actions) {
    EditorState first = owner.parts.parts.get(0).form();
    boolean values = owner.parts.parts.stream().anyMatch(part -> part.form().valueBound());
    ui.page(
        !first.taskShell.isEmpty()
            ? new TaskValue(first.taskShell, "").label()
            : owner.taskAppend
                ? "Дополнение к задаче"
                : owner.fieldCount() == 1
                    ? owner.fieldName(0)
                    : owner.fieldCount() > 1
                        ? "Поля"
                        : owner.fresh ? "Новая заметка" : "Текстовый блок",
        actions::back);
    ui.action(ui.bar, ru.obsnotes.R.drawable.ic_save, "Сохранить", actions::save);
    EditText input =
        ui.field(
            ui.body,
            owner.taskAppend ? "Дополнение" : values ? "Значение" : "Текст",
            owner.editableText(),
            true,
            null);
    SecretInput.protect(input);
    ((CursorEditText) input)
        .watchTap(
            at -> {
              if (SecretInput.marker(input.getText(), at)) {
                owner.cursor = at;
                actions.part(owner.parts.selectAt(at));
                actions.secret(at, at);
              }
            });
    var lock =
        ui.icon(
            ru.obsnotes.R.drawable.ic_unlock,
            "Зашифровать часть",
            () -> {
              owner.cursor = Math.max(0, input.getSelectionStart());
              actions.part(owner.parts.selectAt(owner.cursor));
              actions.secret(owner.cursor, Math.max(0, input.getSelectionEnd()));
            });

    lock.setIconTint(android.content.res.ColorStateList.valueOf(LineColors.SECRET));

    Runnable updateLock =
        () -> {
          int index = owner.parts.partAt(Math.max(0, input.getSelectionStart()));
          var part = owner.parts.parts.get(index);
          int start = Math.min(input.getSelectionStart(), input.getSelectionEnd());
          int end = Math.max(input.getSelectionStart(), input.getSelectionEnd());
          boolean locked = SecretInput.decrypts(owner.parts.value, part, start, end);
          if (!Boolean.valueOf(locked).equals(lock.getTag())) {
            lock.setTag(locked);
            lock.setIconResource(
                locked ? ru.obsnotes.R.drawable.ic_lock : ru.obsnotes.R.drawable.ic_unlock);
            lock.setContentDescription(locked ? "Расшифровать часть" : "Зашифровать часть");
          }
        };
    var dateRow = new EditorDateRow(ui, owner.activePart(), actions);
    LinearLayout panels = ui.column();
    ui.body.addView(panels);
    List<LinearLayout> cards = new ArrayList<>();
    List<android.view.View> noteTools = new ArrayList<>();
    Runnable[] render = new Runnable[1];
    Runnable updateActive =
        () -> {
          updateLock.run();
          int at = owner.parts.selectAt(Math.max(0, input.getSelectionStart()));
          var activePart = owner.parts.parts.get(at).form();
          dateRow.update(activePart);
          boolean simple = WorkDaily.selected(activePart);
          for (var control : noteTools)
            control.setVisibility(simple ? android.view.View.GONE : android.view.View.VISIBLE);
          for (int i = 0; i < cards.size(); i++) {
            boolean active = i == at;
            LinearLayout card = cards.get(i);
            if (card.isSelected() != active) {
              card.setSelected(active);
              var background = ui.background(Ui.CARD, 14);
              if (active) background.setStroke(ui.dp(1), Ui.INK);
              card.setBackground(background);
            }
          }
        };
    EditorPanels[] shown = {null};
    Runnable refresh =
        () -> {
          highlightParts(input, owner);
          var next = EditorPanels.of(owner);
          if (next.equals(shown[0])) {
            updateActive.run();
            return;
          }
          shown[0] = next;
          panels.removeAllViews();
          cards.clear();
          if (!owner.parts.error.isEmpty()) panels.addView(ui.text(owner.parts.error, 12, Ui.RED));
          boolean showDates = next.showDates(owner.destinationPath);
          int colorOffset = 0;
          for (int i = 0; i < owner.parts.parts.size(); i++) {
            int index = i;
            var part = owner.parts.parts.get(i);
            EditorState form = part.form();
            Runnable select =
                () -> {
                  owner.cursor = Math.max(0, input.getSelectionStart());
                  var currentPart = owner.parts.parts.get(index);
                  var current = currentPart.form();
                  current.cursor =
                      Math.max(
                          0,
                          Math.min(
                              current.editableText().length(), owner.cursor - currentPart.start()));
                  actions.part(index);
                };
            EditorScreen.Actions scoped =
                new PartActions(actions, select, () -> render[0].run(), !form.valueBound());
            LinearLayout card = ui.card(panels);
            card.setMinimumHeight(ui.dp(48));
            cards.add(card);
            card.setContentDescription("Назначения части " + (i + 1));
            card.setOnClickListener(
                v -> {
                  ui.focusInput(input);
                  int caret = owner.parts.selectEnd(index);
                  actions.part(index);
                  if (input.getSelectionStart() == caret && input.getSelectionEnd() == caret)
                    updateActive.run();
                  else input.setSelection(caret);
                  input.post(
                      () -> {
                        if (input.isAttachedToWindow()
                            && input.hasFocus()
                            && owner.parts.selected == index
                            && input.getSelectionStart() == caret
                            && input.getSelectionEnd() == caret) input.bringPointIntoView(caret);
                      });
                });
            ChipGroup chips = new ChipGroup(ui.activity);
            chips.setChipSpacingHorizontal(ui.dp(4));
            chips.setChipSpacingVertical(0);
            card.addView(chips);
            EditorScreen.metadata(
                ui,
                form,
                form.routingCatalog(template),
                chips,
                scoped,
                List.of(),
                colorOffset,
                false,
                () -> owner.parts.parts.get(index).form());
            if (showDates) {
              Chip date =
                  EditorScreen.chip(ui, RelativeDates.buttonLabel(form.destinationPath), Ui.INK);
              date.setContentDescription("Дата части " + (i + 1));
              date.setCloseIconVisible(false);
              date.setOnClickListener(
                  v -> {
                    input.setSelection(owner.parts.selectEnd(index));
                    actions.destination();
                  });
              chips.addView(date, 0);
            }
            if (form.valueBound()) {
              boolean task = !form.taskShell.isEmpty();
              Chip key =
                  task
                      ? EditorScreen.taskChip(ui, form.valueLabel(), Ui.INK)
                      : EditorScreen.chip(ui, form.valueLabel(), Ui.INK);
              if (!task) key.setContentDescription("Dataview-ключ " + form.valueLabel());
              key.setOnClickListener(v -> scoped.valueTarget());
              key.setCloseIconContentDescription(
                  "Удалить назначение: " + (task ? "Задача: " : "") + form.valueLabel());
              key.setOnCloseIconClickListener(
                  v -> {
                    owner.parts.parts.get(index).form().removeValueTarget();
                    scoped.routesChanged();
                  });
              chips.addView(key, 0);
            }
            colorOffset += LineMarks.of(form.editableText(), form.tags()).size();
            var refs =
                WorkDaily.selected(form) ? List.<EventLink>of() : owner.parts.references(index);
            for (int n = 0; n < refs.size(); n++) {
              var ref = refs.get(n);
              Chip relation = EditorScreen.chip(ui, owner.parts.referenceLabel(ref), Ui.MUTED);
              relation.setContentDescription("Связь части " + (index + 1) + ", " + (n + 1));
              relation.setChipIcon(
                  androidx.appcompat.content.res.AppCompatResources.getDrawable(
                      ui.activity, ru.obsnotes.R.drawable.ic_link));
              relation.setChipIconTint(android.content.res.ColorStateList.valueOf(Ui.MUTED));
              relation.setChipIconVisible(true);
              relation.setOnClickListener(v -> scoped.editLink(ref.key()));
              relation.setCloseIconContentDescription(
                  "Удалить связь части " + (index + 1) + ", " + (n + 1));
              relation.setOnCloseIconClickListener(
                  v -> {
                    owner.parts.removeReference(index, ref.key());
                    scoped.routesChanged();
                  });
              chips.addView(relation);
            }
            if (!WorkDaily.selected(form) && owner.parts.isRoot(index)) {
              Chip root = EditorScreen.chip(ui, "Корень", Ui.MUTED);
              root.setContentDescription("Корень части " + (index + 1));
              root.setOnClickListener(v -> scoped.related());
              root.setCloseIconContentDescription("Удалить корень части " + (index + 1));
              root.setOnCloseIconClickListener(v -> scoped.deleteRoot());
              chips.addView(root);
            }
            if (form.kind == Markdown.Kind.TASK && !form.taskAppend) {
              chips.addView(
                  TaskTextMode.button(
                      ui, () -> owner.parts.parts.get(index).form(), scoped::changed));
            }
            chips.setVisibility(
                chips.getChildCount() == 0 ? android.view.View.GONE : android.view.View.VISIBLE);
          }
          updateActive.run();
        };
    render[0] = refresh;
    ui.watch(
        input,
        value -> {
          owner.edit(value);
          owner.cursor = Math.max(0, input.getSelectionStart());
          actions.changed();
          String normalized = owner.editableText();
          if (owner.parts.error.isEmpty() && !value.equals(normalized)) {
            int caret = Math.min(owner.cursor, normalized.length());
            input.setText(normalized);
            input.setSelection(caret);
          }
          refresh.run();
        });
    ui.watchSelection(
        input,
        at -> {
          owner.cursor = at;
          updateActive.run();
        });
    input.setOnFocusChangeListener(
        (v, focus) -> owner.cursor = Math.max(0, input.getSelectionStart()));
    refresh.run();
    ui.body.addView(dateRow.view);
    LinearLayout tools = ui.row();
    Runnable selectCaret =
        () -> {
          owner.cursor = Math.max(0, input.getSelectionStart());
          int index = owner.parts.selectAt(owner.cursor);
          actions.part(index);
          var part = owner.parts.parts.get(index);
          part.form().cursor =
              Math.max(
                  0, Math.min(part.form().editableText().length(), owner.cursor - part.start()));
        };
    ui.weighted(
        tools,
        ui.button(
            "Разделы",
            () -> {
              selectCaret.run();
              actions.sections();
            }));
    ui.weighted(
        tools,
        ui.button(
            "На строку",
            () -> {
              selectCaret.run();
              actions.tags(true, false, owner.activePart().cursor);
            }));
    ui.action(
        tools,
        ru.obsnotes.R.drawable.ic_person,
        "Тег человека для блока или строки",
        () -> {
          selectCaret.run();
          new com.google.android.material.dialog.MaterialAlertDialogBuilder(ui.activity)
              .setItems(
                  new String[] {"Человек · весь блок", "Человек · текущая строка"},
                  (d, which) -> actions.tags(which == 1, true, owner.activePart().cursor))
              .show();
        });
    tools.addView(lock, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
    noteTools.add(tools.getChildAt(1));
    noteTools.add(tools.getChildAt(2));
    ui.body.addView(tools);
    LinearLayout relations = ui.row();
    ui.weighted(
        relations,
        ui.button(
            "Сделать корневым",
            () -> {
              selectCaret.run();
              actions.root();
            }));
    ui.weighted(
        relations,
        ui.button(
            "Связать",
            () -> {
              selectCaret.run();
              actions.link();
            }));
    ui.action(
        relations,
        ru.obsnotes.R.drawable.ic_link,
        "Показать связи",
        () -> {
          selectCaret.run();
          actions.related();
        });
    ui.body.addView(relations);
    noteTools.add(relations);
    updateActive.run();
    for (int i = 0; i < owner.fieldCount(); i++)
      if (owner.fieldName(i).equals("Погода") || owner.fieldName(i).equals("Температура")) {
        EditorScreen.weatherRow(ui, owner, weatherCity, actions);
        break;
      }
    ui.body.addView(
        ui.text(
            "Изменения сохраняются при выходе. Метки относятся к указанной части.", 12, Ui.MUTED));
    input.setSelection(Math.min(owner.cursor, input.length()));
    ui.focusInput(input);
  }

  private static void highlightParts(EditText input, EditorState owner) {
    var text = input.getText();
    for (var span : text.getSpans(0, text.length(), android.text.style.ForegroundColorSpan.class))
      text.removeSpan(span);
    if (owner.parts.error.isEmpty())
      for (var mark : LineMarks.of(owner.editableText(), owner.tags())) {
        int start = Math.min(text.length(), mark.start()),
            end = Math.min(text.length(), mark.end());
        if (start < end)
          text.setSpan(
              new android.text.style.ForegroundColorSpan(EditorScreen.lineColor(mark.colorIndex())),
              start,
              end,
              android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
      }
    // Apply secret colors last so a tagged line retains its color only outside the fragment.
    SecretInput.decorate(text, owner.parts);
  }

  private record PartActions(
      EditorScreen.Actions parent, Runnable select, Runnable refresh, boolean localRoutes)
      implements EditorScreen.Actions {
    public void part(int i) {
      parent.part(i);
    }

    public void back() {
      parent.back();
    }

    public void save() {
      parent.save();
    }

    public void changed() {
      select.run();
      parent.changed();
      refresh.run();
    }

    public void sections() {
      select.run();
      parent.sections();
    }

    public void routesChanged() {
      select.run();
      if (localRoutes) {
        parent.changed();
        refresh.run();
      } else parent.routesChanged();
    }

    public void replaceRoute(int i) {
      select.run();
      parent.replaceRoute(i);
    }

    public void valueTarget() {
      select.run();
      parent.valueTarget();
    }

    public void replaceTag(EditorState.TagChip tag) {
      select.run();
      parent.replaceTag(tag);
    }

    public void tagTextChanged() {
      select.run();
      parent.tagTextChanged();
    }

    public void dateChanged(EditorDateRow row) {
      parent.dateChanged(row);
    }

    public void destination() {
      parent.destination();
    }

    public void destination(int days) {
      parent.destination(days);
    }

    public void tags(boolean line, boolean person, int cursor) {
      select.run();
      parent.tags(line, person, cursor);
    }

    public void root() {
      select.run();
      parent.root();
    }

    public void link() {
      select.run();
      parent.link();
    }

    public void editLink(String key) {
      select.run();
      parent.editLink(key);
    }

    public void deleteRoot() {
      select.run();
      parent.deleteRoot();
    }

    public void secret(int start, int end) {
      select.run();
      parent.secret(start, end);
    }

    public void related() {
      select.run();
      parent.related();
    }

    public void weatherLocation() {
      parent.weatherLocation();
    }

    public void fetchWeather() {
      parent.fetchWeather();
    }
  }
}
