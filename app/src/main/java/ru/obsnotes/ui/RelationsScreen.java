package ru.obsnotes.ui;

import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import java.util.*;
import java.util.function.Consumer;
import ru.obsnotes.R;
import ru.obsnotes.RelationSearch;
import ru.obsnotes.RelationTree;
import ru.obsnotes.RelationTree.*;

public final class RelationsScreen {
  private enum Role {
    PARENT,
    FOCUS,
    CHILD
  }

  private record Row(Node node, Role role, int depth, boolean expanded) {}

  private final Ui ui;
  private final ListView list;
  private final TextView status;
  private final Consumer<RelationSearch.Related> edit;
  private final Graph graph = new Graph();
  private final Set<Key> expanded = new HashSet<>();
  private final Results adapter = new Results();
  private List<Row> rows = List.of();
  private Key focus;

  public RelationsScreen(Ui ui, Key focus, Runnable back, Consumer<RelationSearch.Related> edit) {
    this.ui = ui;
    this.focus = focus;
    this.edit = edit;
    ui.hideKeyboard();
    ui.page("Связи", back);
    ui.root.removeView(ui.scroll);
    ui.body = ui.column();
    ui.body.setPadding(ui.dp(20), 0, ui.dp(20), 0);
    ui.root.addView(ui.body);
    status = ui.text("Поиск связей…", 12, Ui.MUTED);
    ui.body.addView(status);

    list = new ListView(ui.activity);
    list.setContentDescription("Список связей");
    list.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(12));
    list.setClipToPadding(false);
    list.setDivider(null);
    list.setItemsCanFocus(true);
    list.setAdapter(adapter);
    ui.root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
  }

  public void update(RelationTree.Update update) {
    if (!update.nodes().isEmpty()) {
      for (var node : update.nodes()) graph.add(node);
      render();
    }
    String message =
        switch (update.phase()) {
          case PARENTS -> "Поиск корней…";
          case LISTING ->
              update.listed() == 0
                  ? "Сбор списка дневников…"
                  : "Сбор списка дневников… Найдено: " + update.listed();
          case READING ->
              update.checked() == 0
                  ? "Чтение дневников…"
                  : "Поиск связей… Проверено: " + update.checked();
          case COMPLETE -> "";
        };
    if (update.unreadable() > 0) {
      if (!message.isEmpty()) message += " · ";
      message += "Недоступно файлов: " + update.unreadable();
    }
    status.setText(message);
    status.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
  }

  public void failed(String message) {
    status.setVisibility(View.VISIBLE);
    status.setText("Поиск не завершён");
    ui.error(message);
  }

  private void focus(Node node) {
    if (node.key().equals(focus)) return;
    focus = node.key();
    expanded.clear();
    render();
    list.setSelection(0);
  }

  private void render() {
    Node node = graph.node(focus);
    if (node == null) return;
    List<Row> next = new ArrayList<>();
    for (Node parent : graph.parents(node)) next.add(new Row(parent, Role.PARENT, 0, false));
    next.add(new Row(node, Role.FOCUS, 0, false));
    appendChildren(next, node);
    if (next.equals(rows)) return;
    rows = next;
    adapter.notifyDataSetChanged();
  }

  private void appendChildren(List<Row> result, Node focusNode) {
    Deque<Row> pending = new ArrayDeque<>();
    Set<Key> shown = new HashSet<>();
    shown.add(focusNode.key());
    for (var parent : graph.parents(focusNode)) shown.add(parent.key());
    var direct = new HashSet<Key>();
    for (var child : graph.children(focusNode)) direct.add(child.key());
    pushChildren(pending, focusNode, 0);
    while (!pending.isEmpty()) {
      Row row = pending.pop();
      if (row.depth() > 0 && direct.contains(row.node().key()) || !shown.add(row.node().key()))
        continue;
      result.add(row);
      if (row.expanded()) pushChildren(pending, row.node(), row.depth() + 1);
    }
  }

  private void pushChildren(Deque<Row> pending, Node parent, int depth) {
    var children = graph.children(parent);
    for (int i = children.size() - 1; i >= 0; i--)
      pending.push(
          new Row(children.get(i), Role.CHILD, depth, expanded.contains(children.get(i).key())));
  }

  private final class Results extends BaseAdapter {
    public int getCount() {
      return rows.size();
    }

    public Row getItem(int position) {
      return rows.get(position);
    }

    public long getItemId(int position) {
      return position;
    }

    public View getView(int position, View recycled, ViewGroup parent) {
      var view = recycled == null ? new ResultView() : (ResultView) recycled;
      view.bind(getItem(position));
      return view;
    }
  }

  private final class ResultView extends LinearLayout {
    private final LinearLayout card;
    private final TextView location, preview;
    private final View toggle, pencil;
    private Row row;

    ResultView() {
      super(ui.activity);
      setOrientation(VERTICAL);
      card = ui.card(this);
      location = ui.bold("", 13, Ui.MUTED);
      preview = ui.text("", 16, Ui.INK);
      card.addView(location);
      card.addView(preview);
      card.setOnClickListener(v -> focus(row.node()));
      var controls = ui.row();
      card.addView(controls);
      pencil =
          ui.icon(
              R.drawable.ic_relation_edit,
              "Редактировать блок",
              () -> edit.accept(row.node().item()));
      toggle =
          ui.icon(
              R.drawable.ic_down,
              "Развернуть связи",
              () -> {
                if (!expanded.remove(row.node().key())) expanded.add(row.node().key());
                render();
              });
      controls.addView(pencil, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
      controls.addView(toggle, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
    }

    void bind(Row row) {
      this.row = row;
      var item = row.node().item();
      setPadding(ui.dp(12 * Math.min(row.depth(), 4)), 0, 0, 0);
      location.setText(item.location());
      boolean selected = row.role() == Role.FOCUS;
      if (card.isSelected() != selected) {
        card.setSelected(selected);
        var background = ui.background(Ui.CARD, 14);
        if (selected) background.setStroke(ui.dp(1), android.graphics.Color.WHITE);
        card.setBackground(background);
      }
      preview.setText(item.preview());
      String caption = item.preview().lines().findFirst().orElse("");
      pencil.setContentDescription("Редактировать блок: " + caption);
      boolean open = row.expanded();
      toggle.setVisibility(
          row.role() == Role.CHILD && row.node().anchor() != null ? View.VISIBLE : View.GONE);
      ((com.google.android.material.button.MaterialButton) toggle)
          .setIconResource(open ? R.drawable.ic_down : R.drawable.ic_right);
      toggle.setContentDescription((open ? "Свернуть связи: " : "Развернуть связи: ") + caption);
    }
  }
}
